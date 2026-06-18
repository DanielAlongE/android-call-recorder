package com.danielalonge.callrecorder

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Captures the two sides of a phone call as raw PCM and encodes them to AAC/M4A.
 *
 * Two AudioRecord instances are opened concurrently:
 *  - AudioSource.VOICE_UPLINK  -> what the local mic is sending (our side of the call)
 *  - AudioSource.VOICE_DOWNLINK -> what's coming from the network (the caller / speaker)
 *
 * Both of these are gated by the signature permission CAPTURE_AUDIO_OUTPUT; see RootUtils
 * for how we attempt to obtain it on a rooted device. Availability of these specific audio
 * source IDs is also chipset/HAL-dependent — some Qualcomm/MediaTek audio policy configs
 * don't expose them at all even with the permission granted, in which case AudioRecord.init
 * will fail and [start] returns false so the caller can surface that to the user.
 *
 * Single mode: both streams are read in lockstep, averaged sample-by-sample into one
 * mono PCM stream, and fed to a single AacEncoder.
 * Split mode: each stream is fed to its own AacEncoder, producing two files.
 */
class AudioCaptureEngine(
    private val outputDir: String,
    private val mode: PrefsManager.RecordMode
) {
    companion object {
        private const val TAG = "AudioCaptureEngine"
        private const val SAMPLE_RATE_PRIMARY = 16000
        private const val SAMPLE_RATE_FALLBACK = 8000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    private var uplinkRecord: AudioRecord? = null
    private var downlinkRecord: AudioRecord? = null
    private var sampleRate = SAMPLE_RATE_PRIMARY

    private var encoderMixed: AacEncoder? = null
    private var encoderMic: AacEncoder? = null
    private var encoderRemote: AacEncoder? = null

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null

    var lastError: String? = null
        private set

    var lastOutputFiles: List<String> = emptyList()
        private set

    @SuppressLint("MissingPermission")
    private fun openRecord(source: Int, rate: Int): AudioRecord? {
        return try {
            val minBuf = AudioRecord.getMinBufferSize(rate, CHANNEL_CONFIG, AUDIO_FORMAT)
            if (minBuf <= 0) return null
            val record = AudioRecord(source, rate, CHANNEL_CONFIG, AUDIO_FORMAT, minBuf * 4)
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return null
            }
            record
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open AudioRecord for source=$source rate=$rate", e)
            null
        }
    }

    /** Attempts to open both VOICE_UPLINK and VOICE_DOWNLINK, trying 16kHz then falling back to 8kHz. */
    private fun openBothStreams(): Boolean {
        for (rate in intArrayOf(SAMPLE_RATE_PRIMARY, SAMPLE_RATE_FALLBACK)) {
            val up = openRecord(MediaRecorder.AudioSource.VOICE_UPLINK, rate)
            val down = openRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK, rate)
            if (up != null && down != null) {
                uplinkRecord = up
                downlinkRecord = down
                sampleRate = rate
                return true
            }
            up?.release()
            down?.release()
        }
        return false
    }

    /**
     * Starts capture. Returns false (and sets [lastError]) if the audio sources couldn't be
     * opened — most commonly because CAPTURE_AUDIO_OUTPUT isn't actually granted/enforced, or
     * because this chipset's audio HAL doesn't expose VOICE_UPLINK/VOICE_DOWNLINK at all.
     */
    fun start(): Boolean {
        if (running.get()) return true
        lastError = null

        if (!RootUtils.ensureDirectoryWritable(outputDir)) {
            lastError = "Could not create/write output directory: $outputDir"
            return false
        }

        if (!openBothStreams()) {
            lastError = "Could not open VOICE_UPLINK/VOICE_DOWNLINK AudioRecord sources. " +
                "Check that CAPTURE_AUDIO_OUTPUT is granted (see Root status on the main screen) " +
                "and that this device's audio HAL supports call-audio capture sources."
            return false
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outputs = mutableListOf<String>()

        when (mode) {
            PrefsManager.RecordMode.SINGLE_MIXED -> {
                val path = File(outputDir, "call_${timestamp}_mixed.m4a").absolutePath
                encoderMixed = AacEncoder(path, sampleRate).also { it.start() }
                outputs.add(path)
            }
            PrefsManager.RecordMode.SPLIT_TWO_FILES -> {
                val micPath = File(outputDir, "call_${timestamp}_mic.m4a").absolutePath
                val remotePath = File(outputDir, "call_${timestamp}_caller.m4a").absolutePath
                encoderMic = AacEncoder(micPath, sampleRate).also { it.start() }
                encoderRemote = AacEncoder(remotePath, sampleRate).also { it.start() }
                outputs.add(micPath)
                outputs.add(remotePath)
            }
        }
        lastOutputFiles = outputs

        uplinkRecord?.startRecording()
        downlinkRecord?.startRecording()
        running.set(true)

        captureThread = thread(name = "AudioCaptureEngine") { captureLoop() }
        Log.i(TAG, "Capture started, mode=$mode, sampleRate=$sampleRate, outputs=$outputs")
        return true
    }

    private fun captureLoop() {
        val frameSize = sampleRate / 50 // 20ms frames
        val micBuf = ShortArray(frameSize)
        val remoteBuf = ShortArray(frameSize)
        val mixedBuf = ShortArray(frameSize)

        while (running.get()) {
            val up = uplinkRecord ?: break
            val down = downlinkRecord ?: break

            val micRead = up.read(micBuf, 0, frameSize)
            val remoteRead = down.read(remoteBuf, 0, frameSize)
            val readCount = maxOf(0, minOf(micRead, remoteRead))
            if (readCount <= 0) continue

            when (mode) {
                PrefsManager.RecordMode.SPLIT_TWO_FILES -> {
                    encoderMic?.feedPcm(micBuf, readCount)
                    encoderRemote?.feedPcm(remoteBuf, readCount)
                }
                PrefsManager.RecordMode.SINGLE_MIXED -> {
                    for (i in 0 until readCount) {
                        val sum = micBuf[i].toInt() + remoteBuf[i].toInt()
                        mixedBuf[i] = sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                    encoderMixed?.feedPcm(mixedBuf, readCount)
                }
            }
        }
    }

    /** Stops capture, finalizes whichever encoder(s) were in use, and releases AudioRecord resources. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            captureThread?.join(2000)
        } catch (e: InterruptedException) {
            Log.w(TAG, "Interrupted waiting for capture thread to finish", e)
        }
        captureThread = null

        listOf(uplinkRecord, downlinkRecord).forEach {
            try {
                it?.stop()
            } catch (_: Exception) {
            }
            it?.release()
        }
        uplinkRecord = null
        downlinkRecord = null

        encoderMixed?.stop(); encoderMixed = null
        encoderMic?.stop(); encoderMic = null
        encoderRemote?.stop(); encoderRemote = null

        Log.i(TAG, "Capture stopped, files finalized: $lastOutputFiles")
    }

    fun isRunning(): Boolean = running.get()
}
