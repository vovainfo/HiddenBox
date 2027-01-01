package dev.hiddenbox

import java.io.*
import java.security.MessageDigest
import java.util.concurrent.CancellationException

internal typealias Tick = (String, Long, Long) -> Unit

internal data class Batch(
    val sources: List<String>, val folder: String, val move: Boolean, val partial: Entry? = null
) {
    fun reselect(uri: String): Batch {
        require(partial != null && sources.isNotEmpty())
        // A fresh URI can point at a different physical copy. Do not inherit deletion consent.
        return copy(sources = listOf(uri) + sources.drop(1), move = move && sources.first() == uri)
    }
}
internal interface Journal {
    fun read(): ByteArray?
    fun write(data: ByteArray?)
}

internal fun Vault.save(batch: Batch?, journal: Journal) {
    checkOpen()
    if (batch == null || batch.sources.isEmpty()) {
        journal.write(null)
        return
    }
    val clear = binary {
        writeInt(batch.sources.size)
        batch.sources.forEach { writeUTF(it) }
        writeUTF(batch.folder); writeBoolean(batch.move)
        writeBoolean(batch.partial != null)
        batch.partial?.put(this)
    }
    try { journal.write(aead.encrypt(clear, context("import/1"))) } finally { clear.fill(0) }
}

internal fun Vault.pending(journal: Journal): Batch? {
    val sealed = journal.read() ?: return null
    val plain = aead.decrypt(sealed, context("import/1"))
    try {
        return DataInputStream(plain.inputStream()).use { input ->
            val files = List(input.number(4096)) { input.readUTF() }
            val batch = Batch(files, input.readUTF(), input.readBoolean(),
                if (input.readBoolean()) Entry.read(input) else null)
            checkBox(files.isNotEmpty() && input.available() == 0)
            batch
        }
    } finally { plain.fill(0) }
}

internal fun Vault.discard(batch: Batch, journal: Journal) {
    writable(); unchanged()
    val used = entries.flatMap { it.objects }.toSet()
    batch.partial?.objects?.filterNot { it in used }?.forEach {
        checkOpen()
        if (it.matches(Regex("o-[a-f0-9]{32}"))) runCatching { disk.remove(it) }
    }
    save(null, journal)
}

internal fun fingerprint(input: InputStream, check: () -> Unit, onProgress: (Long) -> Unit): Pair<Long, ByteArray> {
    val hash = sha()
    val buf = ByteArray(128 * 1024)
    var done = 0L
    try {
        while (true) {
            check()
            val n = input.read(buf)
            if (n == -1) break
            checkBox(n > 0)
            hash.update(buf, 0, n)
            done += n
            onProgress(done)
        }
        return done to hash.digest()
    } finally { buf.fill(0) }
}

internal fun Entry.same(content: Pair<Long, ByteArray>) =
    size == content.first && MessageDigest.isEqual(digest, content.second)

internal fun Vault.receive(
    batch: Batch, journal: Journal, name: String, type: String,
    source: () -> InputStream, check: () -> Unit, tick: Tick,
    preview: (VideoSession, Entry) -> ByteArray? = { _, _ -> null }
): Entry {
    writable(); unchanged()
    val resume = batch.partial
    checkBox(resume == null || entries.none { it.id == resume.id })
    checkName(batch.folder, resume?.name ?: name)
    val guard = { check(); checkOpen() }
    val (size, digest) = source().use { fingerprint(it, guard) { pos -> tick("Проверка источника", pos, 0) } }
    val id = resume?.id ?: newId()
    var partial = resume ?: Entry(id, batch.folder, name, type.ifBlank { "application/octet-stream" },
        size = size, digest = digest, wrapped = newStream(id))
    demand(partial.same(size to digest), "Источник изменился. Отмените незавершённый импорт и выберите файл заново.")
    checkBox(partial.parent == batch.folder && partial.parts.size <= (size + CHUNK - 1) / CHUNK)
    save(batch.copy(partial = partial), journal)
    val streaming = stream(partial)
    val buf = ByteArray(128 * 1024)
    val aad = aadFor(partial)
    var done = 0L
    try {
        source().use { input ->
            var index = 0
            while (done < size) {
                guard()
                val length = minOf(CHUNK.toLong(), size - done)
                val expected = sha()
                val part = partial.parts.getOrNull(index)
                val obj = part ?: "o-" + newId()
                var kept = part != null
                try {
                    fun consume(out: OutputStream?) {
                        var count = 0L
                        while (count < length) {
                            guard()
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), length - count).toInt())
                            checkBox(n > 0)
                            expected.update(buf, 0, n)
                            out?.write(buf, 0, n)
                            count += n
                            tick(if (part == null) "Шифрование" else "Сверка сохранённых частей", done + count, size)
                        }
                    }
                    val ctx = VideoBox.context(aad, index.toLong())
                    if (part == null) {
                        disk.create(obj).use { raw -> streaming.newEncryptingStream(raw, ctx).use { consume(it) } }
                    } else consume(null)
                    val actual = disk.open(obj).use { raw ->
                        streaming.newDecryptingStream(java.nio.channels.Channels.newInputStream(raw), ctx)
                            .use { fingerprint(it, guard) { } }
                    }
                    checkBox(length == actual.first && MessageDigest.isEqual(expected.digest(), actual.second))
                    if (part == null) {
                        partial = partial.copy(parts = partial.parts + obj)
                        guard()
                        save(batch.copy(partial = partial), journal)
                        kept = true
                    }
                } finally {
                    if (!kept) runCatching { disk.remove(obj) }
                }
                done += length
                index++
            }
            checkBox(input.read() == -1)
        }
    } finally { buf.fill(0) }
    reader(partial).use { session ->
        session.verify(guard) { tick("Проверка копии", it, size) }
        if ((partial.photo || partial.video) && size > 0) {
            val image = try { preview(session, partial) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            guard()
            if (image != null) {
                val obj = "o-" + newId()
                disk.writeChecked(obj, aead.encrypt(image, context("preview/$id")))
                partial = partial.copy(preview = obj)
            }
        }
    }
    guard()
    commit(entries + partial)
    return partial
}

internal class DecryptedInput(private val session: VideoSession) : InputStream() {
    private val cursor = session.Cursor()
    private var offset = 0L
    private val one = ByteArray(1)
    override fun read() = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = cursor.read(offset, b, off, len)
        if (n > 0) offset += n
        return n
    }
    override fun skip(n: Long): Long {
        val jump = n.coerceIn(0L, session.size - offset)
        offset += jump
        return jump
    }
    override fun close() = cursor.close()
}

internal fun Vault.export(entry: Entry, out: OutputStream, check: () -> Unit, tick: Tick) {
    reader(entry).use { session ->
        DecryptedInput(session).use { stream ->
            val buf = ByteArray(128 * 1024)
            val hash = sha()
            var done = 0L
            try {
                while (true) {
                    check()
                    val n = stream.read(buf)
                    if (n < 0) break
                    check(); checkOpen()
                    hash.update(buf, 0, n)
                    out.write(buf, 0, n)
                    done += n
                    tick("Экспорт", done, entry.size)
                }
                checkBox(entry.same(done to hash.digest()))
            } finally { buf.fill(0) }
        }
    }
}
