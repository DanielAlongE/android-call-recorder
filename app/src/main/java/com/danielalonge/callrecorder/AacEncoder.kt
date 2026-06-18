package com.danielalonge.callrecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.nio.ByteBuffer

/**
 * Wraps a MediaCodec AAC encoder + MediaMuxer so callers can just push raw 16-bit PCM
 * and get a finished .m4a file out the other end. One instance == one output file.
 *
 * Used twice in split mode (one per direction) and once in single-mixed mode.
 */
class AacEncoder(
    private val outputPath: String,
    private val sampleRate: Int,
    private val channelCount: Int = 1,
    private val bitRate: Int = 64_000
) {
    private val TAG = "AacEncoder"

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex: Int = -1
    private var muxerStarted = false
    private var totalSamplesWritten: Long = 0L
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxerStarted = false
        trackIndex = -1
        totalSamplesWritten = 0L
        started = true
        Log.i(TAG, "Started encoder -> $outputPath ($sampleRate Hz, $channelCount ch)")
    }

    /**
     * Feed one chunk of 16-bit PCM samples. Safe to call repeatedly from a single capture thread.
     * Internally drains any ready output buffers after each input chunk so we don't build up
     * unbounded backlog on long calls.
     */
    @Synchronized
    fun feedPcm(pcm: ShortArray, sampleCount: Int) {
        val c = codec ?: return
        if (!started) return

        val byteBuffer = ByteBuffer.allocate(sampleCount * 2)
        for (i in 0 until sampleCount) {
            byteBuffer.putShort(pcm[i])
        }
        byteBuffer.flip()

        var remaining = byteBuffer.remaining()
        while (remaining > 0) {
            val inIndex = c.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                val inputBuffer = c.getInputBuffer(inIndex) ?: continue
                inputBuffer.clear()
                val toWrite = minOf(remaining, inputBuffer.capacity())
                val slice = byteBuffer.slice()
                slice.limit(slice.position() + toWrite)
                inputBuffer.put(slice)
                val presentationTimeUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                c.queueInputBuffer(inIndex, 0, toWrite, presentationTimeUs, 0)
                byteBuffer.position(byteBuffer.position() + toWrite)
                totalSamplesWritten += toWrite / 2 / channelCount
                remaining = byteBuffer.remaining()
            } else {
                break
            }
        }
        drainEncoder(false)
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return

        if (endOfStream) {
            val inIndex = c.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                c.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }

        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = c.dequeueOutputBuffer(bufferInfo, 10_000)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return else continue
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = m.addTrack(c.outputFormat)
                    m.start()
                    muxerStarted = true
                }
                outIndex >= 0 -> {
                    val outputBuffer = c.getOutputBuffer(outIndex)
                    if (outputBuffer != null && muxerStarted && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        outputBuffer.position(bufferInfo.offset)
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        m.writeSampleData(trackIndex, outputBuffer, bufferInfo)
                    }
                    c.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }

    /** Flushes remaining buffers, finalizes the muxer, and releases the codec. Call exactly once. */
    @Synchronized
    fun stop() {
        if (!started) return
        try {
            drainEncoder(true)
        } catch (e: Exception) {
            Log.w(TAG, "Error draining encoder on stop", e)
        }
        try {
            codec?.stop()
            codec?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing codec", e)
        }
        try {
            if (muxerStarted) muxer?.stop()
            muxer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing muxer", e)
        }
        codec = null
        muxer = null
        started = false
        Log.i(TAG, "Stopped encoder -> $outputPath")
    }
}
