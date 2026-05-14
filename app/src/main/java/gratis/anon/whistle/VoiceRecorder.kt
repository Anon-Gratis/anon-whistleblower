package gratis.anon.whistle

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records 16 kHz mono PCM from the device mic, runs every frame through
 * [VoiceChanger] (ROBOT mode — irreversible phase scramble), and emits a
 * WAV to the app's cache. Callers start/stop on the main thread; the
 * actual capture loop runs on its own worker thread so reads don't block UI.
 *
 * The DSP is applied *before* the data hits disk. We never write the raw
 * mic samples anywhere — there's no temporary file, no "save-as-original"
 * toggle. The on-disk WAV is the distorted version.
 *
 * The voice memo lives in cacheDir/voicememos/, the same place EXIF-stripped
 * attachments do, so [AttachmentStore.wipe] (called by PANIC and after a
 * successful submission) takes them out alongside.
 */
class VoiceRecorder(private val cacheDir: File) {

    interface Listener {
        fun onTick(seconds: Int)
        fun onFinished(file: File)
        fun onFailed(reason: String)
    }

    @Volatile private var running = false
    private var worker: Thread? = null
    private var startedAt = 0L

    val isRunning: Boolean get() = running

    fun start(listener: Listener) {
        if (running) return

        val outDir = File(cacheDir, "voicememos").apply { mkdirs() }
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outFile = File(outDir, "anon-voice-$ts.wav")

        running = true
        startedAt = System.currentTimeMillis()
        worker = Thread { runLoop(outFile, listener) }.also { it.start() }
    }

    fun stop() {
        running = false
        worker?.join(1500)
        worker = null
    }

    /** Seconds since start(), or 0 if not running. */
    fun elapsedSeconds(): Int =
        if (running) ((System.currentTimeMillis() - startedAt) / 1000).toInt() else 0

    private fun runLoop(outFile: File, listener: Listener) {
        val sampleRate = SAMPLE_RATE
        val channelIn = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
        if (minBuf <= 0) {
            running = false
            listener.onFailed("Mic format not supported (16 kHz mono PCM unavailable).")
            return
        }

        val voiceChanger = VoiceChanger().apply { this.sampleRate = sampleRate }

        val rec = try {
            // AudioSource.MIC and not VOICE_COMMUNICATION: the latter applies
            // device-side echo cancellation and AGC, which would partially
            // *re-introduce* the speaker's clean voice profile on top of our
            // distortion. MIC is the rawest path on most Android devices.
            AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelIn, encoding, minBuf * 2)
        } catch (t: Throwable) {
            Log.e(AnonWhistleApp.TAG, "AudioRecord init failed", t)
            running = false
            listener.onFailed("Microphone is in use by another app, or permission was revoked.")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            running = false
            listener.onFailed("Microphone init failed.")
            return
        }

        try {
            rec.startRecording()
        } catch (t: Throwable) {
            rec.release()
            running = false
            listener.onFailed("Couldn't start the microphone: ${t.message}")
            return
        }

        var lastTick = -1
        try {
            WavWriter(outFile, sampleRate).use { wav ->
                val frame = ShortArray(sampleRate / 10) // 100 ms chunks
                while (running) {
                    val n = rec.read(frame, 0, frame.size)
                    if (n > 0) {
                        voiceChanger.processInPlace(frame, n)
                        wav.writeShorts(frame, n)
                    }
                    val secs = ((System.currentTimeMillis() - startedAt) / 1000).toInt()
                    if (secs != lastTick) {
                        lastTick = secs
                        listener.onTick(secs)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(AnonWhistleApp.TAG, "recording loop failed", t)
            running = false
            try { rec.stop() } catch (_: Throwable) {}
            rec.release()
            listener.onFailed("Recording failed: ${t.message}")
            return
        }

        try { rec.stop() } catch (_: Throwable) {}
        rec.release()
        listener.onFinished(outFile)
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
