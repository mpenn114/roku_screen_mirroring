package com.rokumirror.app

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import com.rokumirror.hls.Adts

/**
 * Captures the phone's internal audio (AudioPlaybackCapture) and encodes AAC-LC.
 * Apps may opt out of capture (and DRM-protected playback is excluded); those apps are simply silent.
 *
 * If nothing is playing and AudioRecord returns no data, silence is fed so the AAC track keeps
 * running at real-time rate: the transport stream declares an audio stream and players stall if it
 * goes quiet for long.
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val sink: Sink,
    private val nowUs: () -> Long,
) {
    fun interface Sink {
        fun onAdts(frame: ByteArray, ptsUs: Long)
    }

    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    /** Builds the recorder and encoder. Returns false when audio can't be captured (video-only then). */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by the caller
    fun prepare(): Boolean = try {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuffer, CHUNK_BYTES * 4))
            .setAudioPlaybackCaptureConfig(config)
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            false
        } else {
            record = rec
            val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aac.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 2)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            codec = aac
            true
        }
    } catch (e: Exception) {
        release()
        false
    }

    fun start() {
        val rec = record ?: return
        val aac = codec ?: return
        aac.start()
        rec.startRecording()
        running = true
        thread = Thread({ loop(rec, aac) }, "audio-capture").also { it.start() }
    }

    private fun loop(rec: AudioRecord, aac: MediaCodec) {
        val pcm = ByteArray(CHUNK_BYTES)
        val silence = ByteArray(CHUNK_BYTES)
        val info = MediaCodec.BufferInfo()
        val startUs = nowUs()
        var framesFed = 0L
        try {
            while (running) {
                val n = rec.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                val dueFrames = (nowUs() - startUs) * SAMPLE_RATE / 1_000_000
                when {
                    n > 0 -> framesFed += feed(aac, pcm, n, startUs + framesFed * 1_000_000 / SAMPLE_RATE)
                    n == 0 && dueFrames - framesFed >= CHUNK_BYTES / FRAME_BYTES ->
                        framesFed += feed(aac, silence, CHUNK_BYTES, startUs + framesFed * 1_000_000 / SAMPLE_RATE)
                    n < 0 -> return
                    else -> Thread.sleep(4)
                }
                drain(aac, info)
            }
        } catch (e: Exception) {
            // Audio is best effort: the loop ends, the video stream continues.
        }
    }

    /** Returns the number of PCM frames queued. */
    private fun feed(aac: MediaCodec, data: ByteArray, length: Int, ptsUs: Long): Int {
        val index = aac.dequeueInputBuffer(10_000)
        if (index < 0) return 0
        val buffer = aac.getInputBuffer(index) ?: return 0
        val n = minOf(length, buffer.capacity())
        buffer.clear()
        buffer.put(data, 0, n)
        aac.queueInputBuffer(index, 0, n, ptsUs, 0)
        return n / FRAME_BYTES
    }

    private fun drain(aac: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = aac.dequeueOutputBuffer(info, 0)
            if (index < 0) return
            val buffer = aac.getOutputBuffer(index)
            if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val raw = ByteArray(info.size)
                buffer.get(raw)
                sink.onAdts(Adts.wrap(raw, SAMPLE_RATE, CHANNELS), info.presentationTimeUs)
            }
            aac.releaseOutputBuffer(index, false)
        }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        release()
    }

    private fun release() {
        runCatching { record?.stop() }
        runCatching { record?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        record = null
        codec = null
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        private const val BITRATE = 128_000
        private const val FRAME_BYTES = CHANNELS * 2
        private const val CHUNK_BYTES = 1024 * FRAME_BYTES
    }
}
