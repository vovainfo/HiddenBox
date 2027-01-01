package dev.hiddenbox

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.Random
import java.util.concurrent.CancellationException

class VideoBoxTest {
    @get:Rule val temp = TemporaryFolder()
    private val requested = mutableListOf<String>()
    private fun file(name: String) = File(temp.root, name)
    private val store = object : PartStore {
        override fun open(name: String): SeekableByteChannel {
            requested += name
            return Files.newByteChannel(file(name).toPath())
        }
        override fun create(name: String) = file(name).also { check(it.createNewFile()) }.outputStream()
    }

    // The Android native Argon2 library is not loaded on the host.
    // Only the key injection point is substituted. Tink is the real implementation.
    private val box = VideoBox(PasswordKey { password, _ -> password.copyOf(32) })
    private val password = ByteArray(32).also { Random(42).nextBytes(it) }
    private val sample = ByteArray(1_101_017).also { Random(5).nextBytes(it) }

    private fun encrypt(bytes: ByteArray = sample) =
        box.importVideo(store, bytes.inputStream(), password, 16 * MIB)

    @Test fun seekAcrossTwoPartsWithoutReadingTheFirst() {
        val data = ByteArray(16 * MIB + 7311).also { Random(7).nextBytes(it) }
        encrypt(data).close()
        requested.clear()
        box.unlock(store, password).use { session ->
            assertEquals(data.size.toLong(), session.size)
            assertEquals(listOf(VideoBox.HEADER), requested)
            session.Cursor().use { reader ->
                val scratch = ByteArray(8200)
                assertEquals(80, reader.read(data.size - 80L, scratch, 5, 8192))
                assertEquals(listOf(VideoBox.HEADER, VideoBox.partName(1)), requested)
                assertArrayEquals(data.takeLast(80).toByteArray(), scratch.copyOfRange(5, 85))
                val pos = 16 * MIB - 4096
                var done = 0
                while (done < 8192) {
                    done += reader.read(pos.toLong() + done, scratch, done + 3, 8192 - done)
                }
                assertArrayEquals(data.copyOfRange(pos, pos + 8192), scratch.copyOfRange(3, 8195))
                for (offset in listOf(0, 1, MIB - 95, 16000000, MIB * 15, 33)) {
                    val n = reader.read(offset.toLong(), scratch, 0, 8000)
                    assertTrue(n > 0)
                    assertArrayEquals(data.copyOfRange(offset, offset + n), scratch.copyOf(n))
                }
            }
        }
    }

    @Test fun mediaRangeContractAndClose() {
        encrypt().use { session ->
            val r = PlainRange(session)
            val b = ByteArray(100)
            assertEquals(13L, r.start(session.size - 13, -1))
            assertEquals(0, r.read(b, 0, 0))
            assertEquals(13, r.read(b, 0, 100))
            assertEquals(-1, r.read(b, 0, 1))
            assertEquals(80L, r.start(session.size - 1, 80))
            assertEquals(1, r.read(b, 1, 90))
            assertEquals(-1, r.read(b, 0, 1))
            assertEquals(0L, r.start(session.size, -1))
            assertEquals(-1, r.read(b, 0, 1))
            assertThrows(PlainRange.OutOfRange::class.java) { r.start(session.size + 1, -1) }
            assertEquals(4L, r.start(25L, 4L))
            assertEquals(4, r.read(b, 0, 90))
            assertArrayEquals(sample.copyOfRange(25, 29), b.copyOf(4))
            r.close()
            r.close()
        }
    }

    @Test fun lockRevokesExistingAndNewCursors() {
        val session = encrypt()
        session.Cursor().use { cursor ->
            assertEquals(5, cursor.read(0, ByteArray(5), 0, 5))
            session.close()
            assertThrows(SessionClosed::class.java) { cursor.read(0, ByteArray(5), 0, 5) }
            assertThrows(SessionClosed::class.java) { PlainRange(session).start(0, -1) }
        }
    }

    @Test fun wrongPasswordAndDamagedHeaderAreRejected() {
        encrypt().close()
        assertThrows(GeneralSecurityException::class.java) { box.unlock(store, ByteArray(32)) }
        val header = file(VideoBox.HEADER)
        header.writeBytes(header.readBytes().also { it[it.lastIndex]++ })
        assertThrows(GeneralSecurityException::class.java) { box.unlock(store, password) }
    }

    @Test fun damagedOrTruncatedCiphertextIsNotPlaintext() {
        encrypt().close()
        val part = file(VideoBox.partName(0))
        val saved = part.readBytes()
        assertFalse(sample.contentEquals(saved.copyOf(sample.size)))
        box.unlock(store, password).use { session ->
            part.writeBytes(saved.clone().also { it[100]++ })
            assertThrows(IOException::class.java) { session.verify({}, {}) }
            part.writeBytes(saved.copyOf(saved.size - 1))
            assertThrows(IOException::class.java) { session.verify({}, {}) }
        }
    }

    @Test fun cancelledVerificationCannotPublish() {
        var stop = false
        assertThrows(CancellationException::class.java) {
            box.importVideo(store, sample.inputStream(), password, 16 * MIB,
                checkActive = { if (stop) throw CancellationException() },
                progress = { _, verifying -> stop = verifying })
        }
        assertFalse(file(VideoBox.HEADER).exists())
    }

    @Test fun emptyInputCannotPublish() {
        assertThrows(InvalidBox::class.java) { encrypt(ByteArray(0)) }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun exactPartBoundaryDoesNotAppendEmptyPart() {
        encrypt(ByteArray(16 * MIB)).use { opened ->
            assertEquals(16L * MIB, opened.size)
            assertFalse(file(VideoBox.partName(1)).exists())
        }
    }

    @Test fun twoReadersCanSeekIndependently() {
        encrypt().use { session ->
            PlainRange(session).use { left ->
                PlainRange(session).use { right ->
                    val bytes = ByteArray(512)
                    left.start(100, 1024)
                    right.start(1060000, -1)
                    for (pos in listOf(100, 1060000, 612, 1060512)) {
                        val reader = if (pos < MIB) left else right
                        assertEquals(bytes.size, reader.read(bytes, 0, bytes.size))
                        assertArrayEquals(sample.copyOfRange(pos, pos + bytes.size), bytes)
                    }
                }
            }
        }
    }

    @Test fun failureOnReadbackNeverPublishes() {
        val bad = object : PartStore by store {
            override fun open(name: String): SeekableByteChannel {
                if (name == VideoBox.partName(0)) throw IOException("Storage unavailable")
                return store.open(name)
            }
        }
        assertThrows(IOException::class.java) {
            box.importVideo(bad, sample.inputStream(), password, 16 * MIB)
        }
        assertFalse(file(VideoBox.HEADER).exists())
    }

    @Test fun allThreePartSizesSurviveFragmentedInputAndReverseSeeks() {
        // Bounded memory even for the 128 MiB setting. Deliberately short reads.
        for (mib in listOf(16, 64, 128)) {
            val step = mib * MIB
            val count = step + 30147
            val block = ByteArray(65537).also { Random(21).nextBytes(it) }
            val source = object : InputStream() {
                private var at = 0
                override fun read(): Int = error("Only bulk reads expected")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (at == count) return -1
                    val start = at % block.size
                    val n = minOf(len, count - at, block.size - start)
                    block.copyInto(b, off, start, start + n)
                    at += n
                    return n
                }
            }
            box.importVideo(store, source, password, step).close()
            box.unlock(store, password).use { session ->
                assertEquals(count.toLong(), session.size)
                assertEquals(step, session.partSize)
                session.Cursor().use { cursor ->
                    for (pos in listOf(count - 1024, step - 512, 1000, step, 0)) {
                        val bytes = ByteArray(512)
                        assertEquals(bytes.size, cursor.read(pos.toLong(), bytes, 0, bytes.size))
                        assertArrayEquals(ByteArray(bytes.size) { block[(pos + it) % block.size] }, bytes)
                    }
                }
            }
            for (name in listOf(VideoBox.HEADER, VideoBox.partName(0), VideoBox.partName(1))) {
                Files.delete(file(name).toPath())
            }
        }
    }

    @Test fun longOffsetOpensOnlyTheTargetPart() {
        // A sparse fixture with the true AAD and ciphertext of a final part above 4 GiB.
        encrypt().use { }
        val cipher = com.google.crypto.tink.KeysetHandle.generateNew(
            com.google.crypto.tink.streamingaead.PredefinedStreamingAeadParameters.AES128_GCM_HKDF_1MB,
            com.google.crypto.tink.RegistryConfiguration.get()
        ).getPrimitive(com.google.crypto.tink.RegistryConfiguration.get(), com.google.crypto.tink.StreamingAead::class.java)
        val prefix = ByteArray(24)
        val index = 541L
        val start = index * 16L * MIB
        store.create(VideoBox.partName(index)).use { out ->
            cipher.newEncryptingStream(out, VideoBox.context(prefix, index)).use { it.write(sample) }
        }
        requested.clear()
        VideoSession(store, prefix, cipher, start + sample.size, 16 * MIB, ByteArray(32)).use { s ->
            val buffer = ByteArray(1024)
            s.Cursor().use { assertEquals(1024, it.read(start + 151, buffer, 0, 1024)) }
            assertArrayEquals(sample.copyOfRange(151, 1175), buffer)
            assertEquals(listOf(VideoBox.partName(index)), requested)
        }
    }
}
