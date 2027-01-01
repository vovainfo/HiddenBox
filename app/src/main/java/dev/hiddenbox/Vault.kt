package dev.hiddenbox

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.streamingaead.PredefinedStreamingAeadParameters
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

internal const val ROOT = ""
internal const val CHUNK = 64 * MIB
internal const val HEADER = "vault.hbx"
private const val MAGIC = "HBX10001"
private const val LIMIT = 32 * MIB
private val objectName = Regex("o-[0-9a-f]{32}")
private val snapshotName = Regex("s-[0-9]{16}-[0-9a-f]{32}")
internal fun newId() = UUID.randomUUID().toString().replace("-", "")
internal fun sha() = MessageDigest.getInstance("SHA-256")
internal fun checkBox(ok: Boolean) { if (!ok) throw InvalidBox() }
internal class ActionError(val reason: String) : IOException(reason)
internal fun demand(ok: Boolean, reason: String) { if (!ok) throw ActionError(reason) }

internal interface Bucket : PartStore {
    fun names(): Set<String>
    fun remove(name: String)
}

internal fun Bucket.bytes(name: String, max: Int = LIMIT): ByteArray = open(name).use { input ->
    checkBox(input.size() in 1..max.toLong())
    val b = ByteBuffer.allocate(input.size().toInt())
    while (b.hasRemaining()) checkBox(input.read(b) > 0)
    b.array()
}

internal fun Bucket.writeChecked(name: String, data: ByteArray) {
    checkBox(data.size in 1..LIMIT)
    create(name).use { it.write(data) }
    checkBox(data.contentEquals(bytes(name, data.size)))
}

internal fun binary(write: DataOutputStream.() -> Unit): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { it.write() }
    return buffer.toByteArray()
}
internal fun DataOutputStream.blob(data: ByteArray) { writeInt(data.size); write(data) }
internal fun DataInputStream.number(max: Int) = readInt().also { checkBox(it in 0..max) }
internal fun DataInputStream.blob(max: Int): ByteArray =
    ByteArray(number(minOf(max, available() - 4))).also { readFully(it) }

internal data class Entry(
    val id: String, val parent: String, val name: String, val mime: String,
    val size: Long = 0, val modified: Long = System.currentTimeMillis(),
    val digest: ByteArray = byteArrayOf(), val wrapped: ByteArray = byteArrayOf(),
    val parts: List<String> = emptyList(), val preview: String = ""
) {
    val folder get() = mime.isEmpty()
    val video get() = mime.startsWith("video/")
    val photo get() = mime.startsWith("image/")
    val text get() = mime.startsWith("text/") || mime in listOf("application/json", "application/xml")
    val objects get() = if (preview.isEmpty()) parts else parts + preview
    fun put(out: DataOutputStream) = with(out) {
        writeUTF(id); writeUTF(parent); writeUTF(name); writeUTF(mime)
        writeLong(size); writeLong(modified); blob(digest); blob(wrapped)
        writeInt(parts.size); parts.forEach { writeUTF(it) }; writeUTF(preview)
    }
    companion object {
        fun read(input: DataInputStream): Entry = with(input) {
            Entry(readUTF(), readUTF(), readUTF(), readUTF(), readLong(), readLong(),
                blob(32), blob(8192), List(number(100000)) { readUTF() }, readUTF())
        }
    }
}

internal fun validName(name: String) = name.isNotBlank() && name.length <= 255 &&
    name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun validateTree(entries: List<Entry>) {
    val byId = entries.associateBy { it.id }
    checkBox(entries.size <= 100000 && byId.size == entries.size)
    val names = hashSetOf<Pair<String, String>>()
    val objects = hashSetOf<String>()
    val idFormat = Regex("[0-9a-f]{32}")
    for (e in entries) {
        checkBox(idFormat.matches(e.id) && validName(e.name) && e.size >= 0)
        checkBox(names.add(e.parent to e.name.lowercase()))
        checkBox(e.mime.length <= 255)
        if (e.folder) {
            checkBox(e.size == 0L && e.wrapped.isEmpty() && e.digest.isEmpty() && e.objects.isEmpty())
        } else {
            checkBox(e.digest.size == 32 && e.wrapped.size in 1..8192)
            checkBox(e.parts.size.toLong() == (if (e.size == 0L) 0L else 1L + (e.size - 1L) / CHUNK))
            e.objects.forEach { checkBox(objectName.matches(it) && objects.add(it)) }
        }
        var next = e.parent
        var depth = 0
        while (next != ROOT) {
            val p = byId[next] ?: throw InvalidBox()
            checkBox(p.folder && p.id != e.id && ++depth <= 128)
            next = p.parent
        }
    }
}

internal class Vault private constructor(
    internal val disk: Bucket, val header: ByteArray, private val master: ByteArray, crypto: VideoBox
) : Closeable {
    private val tag = sha().digest(header)
    @Volatile private var secret: Aead? = crypto.aesKey(master.clone())
    internal val aead get() = secret ?: throw SessionClosed()
    fun checkOpen() { if (secret == null) throw SessionClosed() }
    fun localSecret(): ByteArray { checkOpen(); return master.clone() }
    fun confirmPassword(crypto: VideoBox, password: ByteArray) {
        checkOpen()
        val prefix = header.copyOf(24)
        val key = crypto.wrappingKey(password, prefix).decrypt(header.copyOfRange(24, header.size), prefix)
        try {
            checkOpen()
            checkBox(MessageDigest.isEqual(key, master))
        } finally { key.fill(0) }
    }
    override fun close() { secret = null; master.fill(0) }

    var entries: List<Entry> = emptyList()
        private set
    var backup = false
        private set
    var recovery = false
        private set
    private var head = ""
    private var revision = 0L
    internal fun context(purpose: String) = tag + purpose.toByteArray()
    internal fun aadFor(entry: Entry) = context("content/" + entry.id)
    internal fun newStream(id: String): ByteArray {
        val config = VideoBox.initTink
        val keys = KeysetHandle.generateNew(PredefinedStreamingAeadParameters.AES128_GCM_HKDF_1MB, config)
        return TinkProtoKeysetFormat.serializeEncryptedKeyset(keys, aead, context("key/$id"), config)
    }
    internal fun stream(entry: Entry): StreamingAead {
        val config = VideoBox.initTink
        return TinkProtoKeysetFormat.parseEncryptedKeyset(entry.wrapped, aead, context("key/" + entry.id), config)
            .getPrimitive(config, StreamingAead::class.java)
    }

    fun reader(entry: Entry): VideoSession {
        checkBox(!entry.folder)
        val source = object : PartStore {
            override fun open(name: String): SeekableByteChannel {
                checkOpen()
                val index = name.drop(1).toInt(16)
                return disk.open(entry.parts.getOrNull(index) ?: throw InvalidBox())
            }
            override fun create(name: String): OutputStream = throw UnsupportedOperationException()
        }
        return VideoSession(source, aadFor(entry), stream(entry), entry.size, CHUNK, entry.digest, ::checkOpen)
    }

    fun thumbnail(entry: Entry): ByteArray {
        checkBox(entry.preview.isNotEmpty())
        return aead.decrypt(disk.bytes(entry.preview, 2 * MIB), context("preview/" + entry.id))
    }

    private fun snapshot(name: String): Pair<Boolean, List<Entry>> {
        val plain = aead.decrypt(disk.bytes(name), context("index/$name"))
        try {
            return DataInputStream(plain.inputStream()).use { input ->
                val copy = input.readBoolean()
                val list = List(input.number(100000)) { Entry.read(input) }
                checkBox(input.available() == 0)
                validateTree(list)
                copy to list
            }
        } finally { plain.fill(0) }
    }

    private fun heads() = disk.names().filter { snapshotName.matches(it) }.sortedDescending()
    private fun load() {
        val all = heads()
        checkBox(all.isNotEmpty())
        for ((i, name) in all.take(2).withIndex()) {
            val record = try { snapshot(name) } catch (_: Exception) { continue }
            val seq = name.substring(2, 18)
            recovery = i != 0 || all.count { it.substring(2, 18) == seq } != 1
            backup = record.first
            entries = record.second
            head = name
            revision = seq.toLong()
            return
        }
        throw InvalidBox()
    }

    fun writable() {
        checkOpen()
        demand(!backup && !recovery, "Эта копия открыта только для чтения.")
    }

    internal fun unchanged() {
        checkOpen()
        checkBox(header.contentEquals(disk.bytes(HEADER, 512)))
        val all = heads()
        demand(all.firstOrNull().orEmpty() == head &&
            (all.size < 2 || all[0].take(18) != all[1].take(18)),
            "Хранилище изменилось. Откройте его заново.")
    }

    // Before removing a source, ensure the catalog can still be authenticated
    // from storage and points to the same verified data and file key.
    internal fun requirePublished(entry: Entry) {
        writable()
        unchanged()
        val (isBackup, saved) = snapshot(head)
        val record = saved.singleOrNull { it.id == entry.id } ?: throw InvalidBox()
        checkBox(!isBackup && !record.folder && record.same(entry.size to entry.digest) &&
            record.wrapped.contentEquals(entry.wrapped) && record.parts == entry.parts)
        val names = disk.names()
        checkBox(record.objects.all { it in names })
        checkOpen()
    }

    internal fun commit(list: List<Entry>, asBackup: Boolean = false) {
        writable()
        validateTree(list)
        unchanged()
        val next = "s-" + (revision + 1).toString().padStart(16, '0') + "-" + newId()
        val plain = binary { writeBoolean(asBackup); writeInt(list.size); list.forEach { it.put(this) } }
        val encoded = try { aead.encrypt(plain, context("index/$next")) } finally { plain.fill(0) }
        checkOpen()
        try {
            disk.writeChecked(next, encoded)
        } catch (e: Exception) {
            // Only this freshly generated document can be incomplete.
            runCatching { disk.remove(next) }
            throw e
        }
        val saved = snapshot(next)
        checkOpen()
        val previous = head
        head = next
        revision++
        backup = saved.first
        entries = saved.second
        unchanged()
        // Keep one previous authenticated snapshot. Never collect unfamiliar files.
        if (previous.isNotEmpty() && revision > 2) {
            val obsolete = "s-" + (revision - 2).toString().padStart(16, '0') + "-"
            for (old in heads().filter { it.startsWith(obsolete) }) runCatching {
                snapshot(old)
                checkOpen()
                disk.remove(old)
            }
        }
    }

    fun checkName(parent: String, name: String, except: String = ROOT) {
        demand(validName(name), "Введите имя без управляющих символов, / и \\ (до 255 символов).")
        demand(parent == ROOT || entries.any { it.id == parent && it.folder }, "Папка недоступна.")
        demand(entries.none { it.id != except && it.parent == parent && it.name.lowercase() == name.lowercase() },
            "Такое имя уже есть в папке.")
    }

    fun mkdir(parent: String, name: String) {
        checkName(parent, name)
        commit(entries + Entry(newId(), parent, name, ""))
    }

    fun descendants(id: String): Set<String> = descendants(setOf(id))

    private fun descendants(ids: Set<String>): Set<String> {
        val tree = entries.groupBy { it.parent }
        val result = mutableSetOf<String>()
        fun walk(key: String) {
            if (result.add(key)) tree[key]?.forEach { walk(it.id) }
        }
        ids.forEach { walk(it) }
        return result
    }

    fun edit(id: String, parent: String, name: String) {
        val entry = entries.first { it.id == id }
        checkName(parent, name, id)
        demand(parent !in descendants(id), "Нельзя переместить папку внутрь себя.")
        commit(entries.map { if (it.id == id) entry.copy(name = name, parent = parent) else it })
    }

    fun deletionTargets(ids: Set<String>): List<Entry> {
        writable()
        demand(ids.isNotEmpty() && ROOT !in ids && entries.count { it.id in ids } == ids.size,
            "Выбор изменился. Выберите файлы заново.")
        val all = descendants(ids)
        return entries.filter { it.id in all }
    }

    fun delete(ids: Set<String>, pendingFolder: String? = null): Boolean {
        val removed = deletionTargets(ids)
        val all = removed.mapTo(hashSetOf()) { it.id }
        demand(pendingFolder !in all, "Сначала завершите или отмените импорт в эту папку.")
        // Both the current and fallback catalogs must exclude the whole selection
        // before removing any encrypted content or thumbnails.
        commit(entries.filterNot { it.id in all })
        commit(entries)
        var complete = true
        for (entry in removed) for (name in entry.objects) {
            checkOpen()
            try { disk.remove(name) }
            catch (_: IOException) { complete = false }
            catch (_: SecurityException) { complete = false }
        }
        return complete
    }

    fun duplicate(destination: Bucket, crypto: VideoBox, asBackup: Boolean, check: () -> Unit,
                  progress: (Long, Long) -> Unit): Vault {
        checkOpen()
        if (!recovery) unchanged()
        checkBox(destination.names().isEmpty())
        val total = entries.sumOf { it.size }
        var done = 0L
        destination.writeChecked(HEADER, header)
        val out = Vault(destination, header, localSecret(), crypto)
        try {
            val buf = ByteBuffer.allocate(128 * 1024)
            for (e in entries.filterNot { it.folder }) {
                check()
                for (name in e.objects) {
                    disk.open(name).use { input ->
                        destination.create(name).use { output ->
                            while (true) {
                                check(); checkOpen(); buf.clear()
                                val n = input.read(buf)
                                if (n == -1) break
                                checkBox(n > 0)
                                output.write(buf.array(), 0, n)
                            }
                        }
                    }
                }
                if (e.preview.isNotEmpty()) out.thumbnail(e)
                out.reader(e).use { it.verify({ check(); checkOpen() }) { pos -> progress(done + pos, total) } }
                done += e.size
            }
            check(); checkOpen()
            if (!recovery) unchanged()
            out.commit(entries, asBackup)
            return out
        } catch (e: Throwable) { out.close(); throw e }
    }

    companion object {
        fun create(disk: Bucket, crypto: VideoBox, password: ByteArray): Vault {
            checkBox(disk.names().isEmpty() && password.isNotEmpty())
            val rng = SecureRandom()
            val prefix = MAGIC.toByteArray() + ByteArray(16).also(rng::nextBytes)
            val key = ByteArray(32).also(rng::nextBytes)
            val header = prefix + crypto.wrappingKey(password, prefix).encrypt(key, prefix)
            disk.writeChecked(HEADER, header)
            val vault = Vault(disk, header, key, crypto)
            try { vault.commit(emptyList()); return vault }
            catch (e: Throwable) { vault.close(); throw e }
        }

        fun unlock(disk: Bucket, crypto: VideoBox, password: ByteArray): Vault {
            val header = disk.bytes(HEADER, 512)
            checkBox(header.size > 24 && header.copyOf(8).contentEquals(MAGIC.toByteArray()))
            val prefix = header.copyOf(24)
            val key = crypto.wrappingKey(password, prefix).decrypt(header.copyOfRange(24, header.size), prefix)
            return openKey(disk, header, crypto, key)
        }

        fun openKey(disk: Bucket, expected: ByteArray, crypto: VideoBox, key: ByteArray): Vault {
            checkBox(expected.contentEquals(disk.bytes(HEADER, 512)) && key.size == 32)
            val vault = Vault(disk, expected, key, crypto)
            try { vault.load(); return vault }
            catch (e: Throwable) { vault.close(); throw e }
        }
    }
}
