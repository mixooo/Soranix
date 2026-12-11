package io.github.mixooo.soranix.lyrics

import android.content.ContentResolver
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** The sound of a music video, copied out as it is (no re-encoding). */
internal object AudioOnly {

    private const val TAG = "SoranixAudioOnly"
    private const val MIN_BUFFER = 256 * 1024

    /**
     * Copies the video's AAC sound into a temporary .m4a and returns it, or null when the sound isn't
     * AAC or the file can't be read (then the whole video can be sent instead). Delete the file when done.
     */
    fun extract(resolver: ContentResolver, video: Uri): File? {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var out: File? = null
        try {
            // The extractor keeps its own copy of the descriptor, so it can be closed right away.
            resolver.openFileDescriptor(video, "r")?.use { extractor.setDataSource(it.fileDescriptor) } ?: return null
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
            } ?: return null
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)

            val file = File.createTempFile("soranix-sound", ".m4a").also { out = it }
            val m = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            val index = m.addTrack(format)
            m.start()
            val size = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val buffer = ByteBuffer.allocate(maxOf(size, MIN_BUFFER))
            val info = MediaCodec.BufferInfo()
            var samples = 0
            while (true) {
                val read = extractor.readSampleData(buffer, 0)
                if (read < 0) break
                val keyFrame = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, read, extractor.sampleTime, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(index, buffer, info)
                samples++
                extractor.advance()
            }
            m.stop()
            if (samples == 0) return null
            out = null // keep it: it's the result
            return file
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't copy the sound out of $video", e)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Couldn't copy the sound out of $video", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Couldn't copy the sound out of $video", e)
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
            out?.delete()
        }
        return null
    }
}
