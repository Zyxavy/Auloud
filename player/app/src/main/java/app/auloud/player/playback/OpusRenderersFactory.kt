package app.auloud.player.playback

import android.content.Context
import android.media.MediaFormat
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import java.nio.ByteBuffer
import java.nio.ByteOrder

@UnstableApi
internal open class OpusRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory {
        val delegate = super.getCodecAdapterFactory()
        return MediaCodecAdapter.Factory { config ->
            configureOpusSeek(config.format, config.mediaFormat)
            delegate.createAdapter(config)
        }
    }
}

@UnstableApi
internal fun configureOpusSeek(format: Format, mediaFormat: MediaFormat) {
    if (format.sampleMimeType != MimeTypes.AUDIO_OPUS || format.channelCount != 1 || format.sampleRate != 48_000) return
    // Media3 1.5.1's Ogg reader leaves containerMimeType unset.
    if (format.containerMimeType != null && format.containerMimeType != MimeTypes.AUDIO_OGG) return
    val header = format.initializationData.firstOrNull() ?: return
    if (header.size < 19 || header.decodeToString(0, 8) != "OpusHead") return
    val preroll = format.initializationData.getOrNull(2) ?: return
    if (preroll.size != Long.SIZE_BYTES || ByteBuffer.wrap(preroll).order(ByteOrder.nativeOrder()).long != 80_000_000L) return

    // Ogg seeks already start at the target packet. Dropping another 80 ms
    // clips the sentence. Keep the stream-start pre-skip in csd-1.
    mediaFormat.setByteBuffer("csd-2", ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.nativeOrder()))
}
