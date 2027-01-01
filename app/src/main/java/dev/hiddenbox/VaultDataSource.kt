package dev.hiddenbox

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.IOException

@UnstableApi
internal class VaultDataSource(session: VideoSession) : BaseDataSource(false) {
    private val range = PlainRange(session)
    private var uri: Uri? = null
    override fun getUri(): Uri? = uri

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri.toString() != VIDEO_URI || uri != null) throw IOException()
        transferInitializing(dataSpec)
        val result = try {
            range.start(dataSpec.position, dataSpec.length)
        } catch (_: PlainRange.OutOfRange) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        uri = dataSpec.uri
        transferStarted(dataSpec)
        return result
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (uri == null) throw IOException()
        val n = range.read(buffer, offset, length)
        if (n > 0) bytesTransferred(n)
        return if (n < 0) C.RESULT_END_OF_INPUT else n
    }

    override fun close() {
        try {
            range.close()
        } finally {
            if (uri != null) {
                uri = null
                transferEnded()
            }
        }
    }

    companion object {
        const val VIDEO_URI = "hiddenbox://local/video"
    }
}
