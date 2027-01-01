package dev.hiddenbox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.IOException

internal fun decodePhoto(session: VideoSession, limit: Int = 2048): Bitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    DecryptedInput(session).use { BitmapFactory.decodeStream(it, null, options) }
    checkBox(options.outWidth > 0 && options.outHeight > 0)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > limit) {
        options.inSampleSize *= 2
    }
    return DecryptedInput(session).use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException()
}

internal fun makePreview(session: VideoSession, file: Entry): ByteArray? {
    val bitmap = if (file.photo) decodePhoto(session, 360) else {
        val reader = object : MediaDataSource() {
            val cursor = session.Cursor()
            @Synchronized override fun readAt(position: Long, bytes: ByteArray, offset: Int, size: Int): Int {
                if (position < 0 || position >= session.size) return -1
                return try { cursor.read(position, bytes, offset, size) } catch (_: Exception) { -1 }
            }
            override fun getSize() = session.size
            @Synchronized override fun close() = cursor.close()
        }
        val grabber = MediaMetadataRetriever()
        try {
            grabber.setDataSource(reader)
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                grabber.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 352, 352)
            } else {
                val raw = grabber.getFrameAtTime(0) ?: return null
                val ratio = 352f / maxOf(raw.width, raw.height)
                Bitmap.createScaledBitmap(raw, (raw.width * ratio).toInt().coerceAtLeast(1),
                    (raw.height * ratio).toInt().coerceAtLeast(1), true)
            }
        } finally { grabber.release(); reader.close() }
    } ?: return null
    return ByteArrayOutputStream().use {
        if (bitmap.compress(Bitmap.CompressFormat.JPEG, 76, it)) it.toByteArray() else null
    }
}

internal const val PAGE_BYTES = 16 * 1024L
internal fun readPage(session: VideoSession, page: Long): String {
    val start = page * PAGE_BYTES
    val n = minOf(PAGE_BYTES + 3, session.size - start).toInt()
    val bytes = ByteArray(n)
    session.Cursor().use { cursor ->
        var offset = 0
        while (offset < n) {
            val count = cursor.read(start + offset, bytes, offset, n - offset)
            if (count < 1) throw IOException()
            offset += count
        }
    }
    // Continue a split UTF-8 scalar on its starting page only.
    fun continuation(i: Int) = i < n && bytes[i].toInt() and 0xc0 == 0x80
    var from = 0
    if (page != 0L) while (from < 3 && continuation(from)) from++
    var end = minOf(n, PAGE_BYTES.toInt())
    while (continuation(end)) end++
    return bytes.decodeToString(from, end, throwOnInvalidSequence = true)
}
