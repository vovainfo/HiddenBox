package dev.hiddenbox

import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.*
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.concurrent.CancellationException

internal class TestDisk(val dir: File) : Bucket {
    override fun names() = dir.list()!!.toSet()
    override fun remove(name: String) { Files.deleteIfExists(dir.resolve(name).toPath()) }
    override fun open(name: String) = Files.newByteChannel(dir.resolve(name).toPath())
    override fun create(name: String) = dir.resolve(name).apply { check(createNewFile()) }.outputStream()
}
internal class TestJournal : Journal {
    var data: ByteArray? = null
    override fun read() = data
    override fun write(data: ByteArray?) { this.data = data }
}

class CollectionTest {
    @get:Rule val temp = TemporaryFolder()
    private val crypto = VideoBox(PasswordKey { p, s -> sha().digest(p + s) })
    private val password = "ю".toByteArray()
    private val disk by lazy { TestDisk(temp.newFolder()) }
    private val vault by lazy { Vault.create(disk, crypto, password) }
    private val journal = TestJournal()
    private val tick: Tick = { _, _, _ -> }
    private fun add(name: String, data: ByteArray, dir: String = ROOT) = vault.receive(
        Batch(listOf("uri"), dir, false), journal, name, "text/plain", { data.inputStream() }, {}, tick
    ).also { vault.save(null, journal) }

    @Test fun portableCatalogAndMoveWithoutRewritingContent() {
        vault.mkdir(ROOT, "Семья")
        val folder = vault.entries.single()
        val bytes = ByteArray(1500000).apply { java.util.Random(5).nextBytes(this) }
        val file = add("secret-note.txt", bytes)
        val before = disk.bytes(file.parts.single())
        vault.edit(file.id, folder.id, "second.txt")
        assertArrayEquals(before, disk.bytes(file.parts.single()))
        vault.close()
        assertThrows(GeneralSecurityException::class.java) { Vault.unlock(disk, crypto, "x".toByteArray()) }
        val reopened = Vault.unlock(disk, crypto, password)
        val e = reopened.entries.single { !it.folder }
        assertEquals("second.txt", e.name)
        assertEquals(folder.id, e.parent)
        assertFalse(disk.names().any { it.contains("second") || String(disk.bytes(it)).contains("second.txt") })
        val result = ByteArrayOutputStream()
        reopened.export(e, result, {}, tick)
        assertArrayEquals(bytes, result.toByteArray())
        reopened.reader(e).use { stream ->
            reopened.close()
            assertThrows(SessionClosed::class.java) { stream.Cursor().read(0, ByteArray(1),0,1) }
        }
    }

    @Test fun reselectingAnotherCopyDoesNotAuthorizeItsDeletion() {
        val file = add("note", byteArrayOf(1, 2, 3))
        val moving = Batch(listOf("old", "second"), ROOT, true, file)
        assertTrue(moving.reselect("old").move)
        val changed = moving.reselect("new")
        assertFalse(changed.move)
        assertEquals(listOf("new", "second"), changed.sources)
        assertSame(file, changed.partial)
        assertFalse(changed.reselect("new").move)
    }

    @Test fun thousandEntriesRoundTrip() {
        val dirs = List(10) { Entry(newId(), ROOT, "Папка $it", "") }
        val files = List(1000) {
            val id = newId()
            Entry(id, dirs[it % 10].id, "Заметка $it", "text/plain", digest = sha().digest(), wrapped = vault.newStream(id))
        }
        vault.commit(dirs + files)
        vault.close()
        Vault.unlock(disk, crypto, password).use { reopened ->
            assertEquals(1000, reopened.entries.count { !it.folder })
            assertEquals(101, reopened.descendants(dirs.last().id).size)
            reopened.reader(reopened.entries.last()).use { it.verify({}, {}) }
        }
    }

    @Test fun duplicateCycleDeleteAndEmptyFile() {
        vault.mkdir(ROOT,"A")
        val a = vault.entries.single()
        vault.mkdir(a.id, "B")
        val b = vault.entries.last()
        assertThrows(ActionError::class.java) { vault.edit(a.id, b.id, "A") }
        assertThrows(ActionError::class.java) { vault.mkdir(ROOT,"a") }
        val empty = add("empty", byteArrayOf(), a.id)
        vault.reader(empty).use { it.verify({}, {}) }
        val f = add("data", byteArrayOf(12,34), b.id)
        assertTrue(vault.delete(setOf(a.id)))
        assertTrue(Vault.unlock(disk, crypto, password).entries.isEmpty())
        assertFalse(f.parts.single() in disk.names())
    }

    @Test fun backupRestoreAndCorruption() {
        val file = add("archive", ByteArray(1333333) { 45 })
        val dest = TestDisk(temp.newFolder())
        vault.duplicate(dest,crypto,true,{}, { _, _ -> }).close()
        val copy = Vault.unlock(dest, crypto, password)
        assertTrue(copy.backup)
        assertThrows(ActionError::class.java) { copy.delete(setOf(file.id)) }
        val output = TestDisk(temp.newFolder())
        copy.duplicate(output, crypto, false, {}, { _, _ -> }).close()
        val restored = Vault.unlock(output,crypto,password)
        assertFalse(restored.backup)
        restored.reader(restored.entries.single()).use { it.verify({}, {}) }
        val part = dest.dir.resolve(file.parts.first())
        part.writeBytes(part.readBytes().apply { this[73]++ })
        val bad = TestDisk(temp.newFolder())
        assertThrows(IOException::class.java) { copy.duplicate(bad,crypto,false,{}, { _, _ -> }) }
        assertFalse(bad.names().any { it.startsWith("s-") })
        assertEquals("archive",vault.entries.single().name)
    }

    @Test fun deleteSelectionIncludesNestedContentAndPreviewOnlyOnce() {
        vault.mkdir(ROOT, "folder")
        val folder = vault.entries.single()
        vault.mkdir(folder.id, "child")
        val child = vault.entries.last()
        val photo = vault.receive(Batch(listOf("uri"), child.id, false), journal, "photo", "image/png",
            { byteArrayOf(1, 2).inputStream() }, {}, tick) { _, _ -> byteArrayOf(3) }
        val note = add("note", byteArrayOf(4))
        val keep = add("photo", byteArrayOf(5))
        val ids = setOf(folder.id, photo.id, note.id)
        val targets = vault.deletionTargets(ids)
        assertEquals(4, targets.size)
        assertEquals(3L, targets.sumOf { it.size })
        assertTrue(photo.preview.isNotEmpty())
        assertTrue(vault.delete(ids))
        assertTrue((photo.objects + note.objects).none { it in disk.names() })
        fun verifyRemaining(recovery: Boolean) {
            Vault.unlock(disk, crypto, password).use { reopened ->
                assertEquals(recovery, reopened.recovery)
                assertEquals(keep.id, reopened.entries.single().id)
                reopened.reader(reopened.entries.single()).use { it.verify({}, {}) }
            }
        }
        verifyRemaining(false)
        disk.dir.resolve(disk.names().filter { it.startsWith("s-") }.max()).writeBytes(byteArrayOf(0))
        verifyRemaining(true)
    }

    @Test fun invalidSelectionOrPendingImportLeavesEntireVaultIntact() {
        vault.mkdir(ROOT, "parent")
        val parent = vault.entries.single()
        vault.mkdir(parent.id, "pending")
        val child = vault.entries.last()
        val file = add("note", byteArrayOf(1))
        val before = disk.names()
        for (ids in listOf(emptySet(), setOf(ROOT), setOf(file.id, newId()))) {
            assertThrows(ActionError::class.java) { vault.delete(ids) }
        }
        assertThrows(ActionError::class.java) { vault.delete(setOf(parent.id, file.id), child.id) }
        assertEquals(before, disk.names())
        assertEquals(3, vault.entries.size)
    }

    @Test fun staleDeleteCannotRemoveNewChildren() {
        vault.mkdir(ROOT, "dir")
        val folder = vault.entries.single()
        val stale = Vault.unlock(disk, crypto, password)
        val child = add("later", byteArrayOf(2), folder.id)
        assertThrows(ActionError::class.java) { stale.delete(setOf(folder.id)) }
        vault.requirePublished(child)
    }

    @Test fun providerFailureReportsUnremovedDataAndContinuesCleanup() {
        val first = add("one", byteArrayOf(1))
        val second = add("two", byteArrayOf(2))
        val storage = object : Bucket by disk {
            override fun remove(name: String) {
                if (name in first.parts) throw SecurityException()
                disk.remove(name)
            }
        }
        Vault.unlock(storage, crypto, password).use {
            assertFalse(it.delete(setOf(first.id, second.id)))
        }
        assertTrue(first.parts.single() in disk.names())
        assertFalse(second.parts.single() in disk.names())
        Vault.unlock(disk, crypto, password).use { assertTrue(it.entries.isEmpty()) }
    }

    @Test fun brokenPublishedIndexOrMissingPartCannotAuthorizeSourceDeletion() {
        val file = add("important", byteArrayOf(1, 2, 3))
        vault.requirePublished(file)
        val head = disk.dir.resolve(disk.names().filter { it.startsWith("s-") }.max())
        val intact = head.readBytes()
        head.writeBytes(byteArrayOf(0))
        assertThrows(Exception::class.java) { vault.requirePublished(file) }
        head.writeBytes(intact)
        vault.requirePublished(file)
        disk.remove(file.parts.first())
        assertThrows(InvalidBox::class.java) { vault.requirePublished(file) }
    }

    @Test fun resumeAfterFullChunkAndSeekAcrossItsBoundary() {
        val size = CHUNK + 65537
        val source = {
            object : InputStream() {
                var pos = 0
                override fun read(): Int = if (pos >= size) -1 else if (pos++ < CHUNK) 7 else 9
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= size) return -1
                    val n = minOf(len, (if (pos < CHUNK) CHUNK else size) - pos)
                    b.fill(if (pos < CHUNK) 7 else 9, off, off + n)
                    pos += n
                    return n
                }
            }
        }
        val batch = Batch(listOf("test"), ROOT, false)
        assertThrows(CancellationException::class.java) {
            vault.receive(batch, journal, "large", "video/mp4", source, {}, { phase, done, _ ->
                if (phase == "Шифрование" && done > CHUNK) throw CancellationException()
            })
        }
        val resume = vault.pending(journal)!!
        val kept = resume.partial!!.parts.single()
        assertEquals(listOf(kept), disk.names().filter { it.startsWith("o-") })
        assertTrue(vault.entries.isEmpty())
        val e = vault.receive(resume, journal, "large", "video/mp4", source, {}, tick)
        assertEquals(2, e.parts.size)
        assertEquals(kept, e.parts.first())
        vault.reader(e).use { session ->
            session.Cursor().use { cursor ->
                val result = ByteArray(2)
                assertEquals(1, cursor.read(CHUNK.toLong() - 1, result, 0, 2))
                assertEquals(1, cursor.read(CHUNK.toLong(), result, 1, 1))
                assertArrayEquals(byteArrayOf(7, 9), result)
            }
        }
    }

    @Test fun incompleteCatalogIsReadOnly() {
        vault.mkdir(ROOT, "one")
        vault.mkdir(ROOT, "two")
        disk.dir.resolve(disk.names().filter { it.startsWith("s-") }.max()).writeBytes(byteArrayOf(1))
        val fallback = Vault.unlock(disk, crypto, password)
        assertTrue(fallback.recovery)
        assertEquals("one", fallback.entries.single().name)
        assertThrows(ActionError::class.java) { fallback.mkdir(ROOT,"bad") }
    }

    @Test fun noPublicationOnInterruptionOrConcurrentWriter() {
        vault.checkOpen()
        val stale = Vault.unlock(disk,crypto,password)
        vault.mkdir(ROOT,"new")
        assertThrows(ActionError::class.java) { stale.mkdir(ROOT,"stale") }
        val b = Batch(listOf("private-uri"),ROOT,false)
        val data = ByteArray(1024)
        assertThrows(CancellationException::class.java) {
            vault.receive(b,journal,"note","text/plain",{data.inputStream()}, {},
                { phase, _, _ -> if (phase == "Проверка копии") throw CancellationException() })
        }
        assertEquals(1,vault.entries.size)
        assertFalse(String(journal.read()!!).contains("private-uri"))
        val pending = vault.pending(journal)!!
        val part = pending.partial!!.parts.single()
        data[10]++
        assertThrows(ActionError::class.java) {
            vault.receive(pending,journal,"note","text/plain",{data.inputStream()}, {},tick)
        }
        data[10]--
        val resumed = Vault.unlock(disk,crypto,password)
        val entry = resumed.receive(resumed.pending(journal)!!,journal,"note","text/plain",{data.inputStream()}, {},tick)
        assertEquals(part,entry.parts.single())
        assertEquals(2,resumed.entries.size)
    }
}
