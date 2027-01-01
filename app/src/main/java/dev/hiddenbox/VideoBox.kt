package dev.hiddenbox

import com.google.crypto.tink.Aead
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.AesGcmKey
import com.google.crypto.tink.aead.PredefinedAeadParameters
import com.google.crypto.tink.streamingaead.PredefinedStreamingAeadParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import com.google.crypto.tink.util.SecretBytes
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.security.SecureRandom

internal const val MIB = 1024 * 1024

internal interface PartStore {
    fun open(name: String): SeekableByteChannel
    fun create(name: String): OutputStream
}

internal fun interface PasswordKey {
    fun derive(password: ByteArray, salt: ByteArray): ByteArray
}

internal class InvalidBox : IOException()
internal class SessionClosed : IOException()

// Experimental one-video format. The final manifest is the only publication point.
// All offsets in this interface refer to plaintext, never Tink's wire format.
internal class VideoBox(private val kdf: PasswordKey) {
    companion object {
        const val HEADER = "video.hbp"
        private val magic = "HBPLAY01".toByteArray()
        private const val PREFIX = 8 + 16
        private const val MAX_HEADER = 8192
        internal val initTink by lazy {
            AeadConfig.register()
            StreamingAeadConfig.register()
            RegistryConfiguration.get()
        }

        fun partName(index: Long) = "p" + index.toString(16).padStart(8, '0')
        fun context(prefix: ByteArray, index: Long): ByteArray =
            ByteBuffer.allocate(prefix.size + 8).put(prefix).putLong(index).array()
    }

    internal fun wrappingKey(password: ByteArray, prefix: ByteArray): Aead {
        val raw = kdf.derive(password, prefix.copyOfRange(8, PREFIX))
        return aesKey(raw)
    }

    internal fun aesKey(raw: ByteArray): Aead {
        try {
            val key = AesGcmKey.builder()
                .setParameters(PredefinedAeadParameters.AES256_GCM)
                .setKeyBytes(SecretBytes.copyFrom(raw, InsecureSecretKeyAccess.get()))
                .setIdRequirement(1)
                .build()
            return KeysetHandle.newBuilder()
                .addEntry(KeysetHandle.importKey(key).withFixedId(1).makePrimary())
                .build().getPrimitive(initTink, Aead::class.java)
        } finally {
            raw.fill(0)
        }
    }

    fun unlock(store: PartStore, password: ByteArray): VideoSession {
        val header = store.open(HEADER).use { ch ->
            val size = ch.size()
            if (size !in (PREFIX + 1).toLong()..MAX_HEADER.toLong()) throw InvalidBox()
            val bytes = ByteBuffer.allocate(size.toInt())
            while (bytes.hasRemaining()) if (ch.read(bytes) <= 0) throw InvalidBox()
            bytes.array()
        }
        val prefix = header.copyOf(PREFIX)
        if (!prefix.copyOf(8).contentEquals(magic)) throw InvalidBox()
        return decode(store, header, prefix, wrappingKey(password, prefix))
    }

    private fun decode(store: PartStore, header: ByteArray, prefix: ByteArray, key: Aead): VideoSession {
        val data = ByteBuffer.wrap(key.decrypt(header.copyOfRange(PREFIX, header.size), prefix))
        if (data.remaining() <= 44) throw InvalidBox()
        val total = data.long
        val step = data.int
        if (total <= 0 || step !in listOf(16 * MIB, 64 * MIB, 128 * MIB)) throw InvalidBox()
        val hash = ByteArray(32).also { data.get(it) }
        val wrapped = ByteArray(data.remaining()).also { data.get(it) }
        val keys = TinkProtoKeysetFormat.parseEncryptedKeyset(wrapped, key, context(prefix, -1), initTink)
        return VideoSession(store, prefix, keys.getPrimitive(initTink, StreamingAead::class.java), total, step, hash)
    }

    fun importVideo(
        store: PartStore,
        source: InputStream,
        password: ByteArray,
        partSize: Int,
        checkActive: () -> Unit = {},
        progress: (written: Long, verifying: Boolean) -> Unit = { _, _ -> }
    ): VideoSession {
        require(partSize in listOf(16 * MIB, 64 * MIB, 128 * MIB))
        val prefix = magic + ByteArray(16).also { SecureRandom().nextBytes(it) }
        val key = wrappingKey(password, prefix)
        val keys = KeysetHandle.generateNew(PredefinedStreamingAeadParameters.AES128_GCM_HKDF_1MB, initTink)
        val cipher = keys.getPrimitive(initTink, StreamingAead::class.java)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var size = 0L
        try {
            while (true) {
                checkActive()
                var count = source.read(buffer)
                if (count == -1) break
                if (count == 0) throw IOException()
                val index = size / partSize
                store.create(partName(index)).use { out ->
                    cipher.newEncryptingStream(out, context(prefix, index)).use { encrypted ->
                        var remaining = partSize
                        while (count > 0) {
                            checkActive()
                            encrypted.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            size = Math.addExact(size, count.toLong())
                            remaining -= count
                            progress(size, false)
                            if (remaining == 0) break
                            count = source.read(buffer, 0, minOf(buffer.size, remaining))
                            if (count == 0) throw IOException()
                        }
                    }
                }
                if (count < 0) break
            }
        } finally {
            buffer.fill(0)
        }
        if (size == 0L) throw InvalidBox()
        val hash = digest.digest()
        VideoSession(store, prefix, cipher, size, partSize, hash).use { session ->
            session.verify(checkActive) { progress(it, true) }
        }
        checkActive()
        val wrapped = TinkProtoKeysetFormat.serializeEncryptedKeyset(keys, key, context(prefix, -1), initTink)
        val metadata = ByteBuffer.allocate(44 + wrapped.size)
            .putLong(size).putInt(partSize).put(hash).put(wrapped).array()
        val header = prefix + key.encrypt(metadata, prefix)
        store.create(HEADER).use { it.write(header) }
        store.open(HEADER).use { ch ->
            val reread = ByteBuffer.allocate(header.size)
            if (ch.size() != header.size.toLong()) throw InvalidBox()
            while (reread.hasRemaining()) if (ch.read(reread) <= 0) throw InvalidBox()
            if (!header.contentEquals(reread.array())) throw InvalidBox()
        }
        checkActive()
        return decode(store, header, prefix, key)
    }
}

internal class VideoSession(
    private val store: PartStore,
    private val prefix: ByteArray,
    cipher: StreamingAead,
    val size: Long,
    val partSize: Int,
    private val hash: ByteArray,
    private val checkSession: () -> Unit = {}
) : Closeable {
    @Volatile private var active: StreamingAead? = cipher

    fun ensureOpen() {
        checkSession()
        if (active == null) throw SessionClosed()
    }
    override fun close() { active = null }

    // One cursor per Media3 DataSource. A seek never borrows another loader's channel.
    inner class Cursor : Closeable {
        private var current = -1L
        private var input: SeekableByteChannel? = null

        fun read(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
            ensureOpen()
            require(position in 0..size && length >= 0 && offset >= 0 && offset <= bytes.size - length)
            if (length == 0) return 0
            if (position == size) return -1
            val index = position / partSize
            val within = position % partSize
            val expected = minOf(partSize.toLong(), size - index * partSize)
            if (current != index) {
                close()
                val raw = store.open(VideoBox.partName(index))
                try {
                    val stream = (active ?: throw SessionClosed()).newSeekableDecryptingChannel(
                        raw, VideoBox.context(prefix, index)
                    )
                    input = stream
                    current = index
                } catch (e: Exception) {
                    raw.close()
                    throw IOException("Cannot open encrypted part", e)
                }
            }
            val stream = input ?: throw IOException()
            if (stream.position() != within) stream.position(within)
            val wanted = minOf(length.toLong(), expected - within).toInt()
            try {
                val count = stream.read(ByteBuffer.wrap(bytes, offset, wanted))
                // Tink resolves the matching key on the first authenticated read.
                // Its wrapped channel does not expose size() before that point.
                if (count <= 0 || stream.size() != expected) throw InvalidBox()
                ensureOpen()
                return count
            } catch (e: Exception) {
                bytes.fill(0, offset, offset + wanted)
                if (e is IOException) throw e
                throw IOException("Encrypted read failed", e)
            }
        }

        override fun close() {
            val old = input
            current = -1
            input = null
            old?.close()
        }
    }

    fun verify(checkActive: () -> Unit, progress: (Long) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        try {
            Cursor().use { cursor ->
                var pos = 0L
                while (pos < size) {
                    checkActive()
                    val n = cursor.read(pos, buffer, 0, buffer.size)
                    digest.update(buffer, 0, n)
                    pos += n
                    progress(pos)
                }
            }
            if (!MessageDigest.isEqual(hash, digest.digest())) throw InvalidBox()
        } finally {
            buffer.fill(0)
        }
    }
}
