package dev.hiddenbox

import java.io.IOException

internal class PlainRange(private val session: VideoSession) : AutoCloseable {
    private val cursor = session.Cursor()
    private var position = 0L
    private var remaining = 0L

    fun start(offset: Long, requested: Long): Long {
        session.ensureOpen()
        if (offset < 0 || offset > session.size) throw OutOfRange()
        require(requested == -1L || requested >= 0)
        position = offset
        val available = session.size - offset
        remaining = if (requested == -1L) available else minOf(requested, available)
        return if (requested == -1L) available else requested
    }

    fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        session.ensureOpen()
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val count = cursor.read(position, bytes, offset, minOf(remaining, length.toLong()).toInt())
        if (count < 1) throw InvalidBox()
        position += count
        remaining -= count
        return count
    }

    override fun close() = cursor.close()
    class OutOfRange : IOException()
}
