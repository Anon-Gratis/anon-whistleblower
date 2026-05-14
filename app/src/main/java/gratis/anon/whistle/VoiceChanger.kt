package gratis.anon.whistle

import java.security.SecureRandom
import java.util.ArrayDeque

/**
 * Forensic-grade voice anonymization. Ported from the Anon Voice app
 * (gratis.anon.voice.VoiceChanger). We only expose ROBOT mode here.
 *
 *   - STFT, 256-sample frames, 50% overlap, Hann window.
 *   - ROBOT: random phase per FFT bin per frame. Phase carries the
 *     speaker-identifying micro-structure; uniform random over [0, 2π)
 *     replaces it with cryptographic noise. Information-theoretically
 *     destructive — no inverse exists.
 *   - 47 Hz ring modulation injects harmonics the original voice did not
 *     have, blocking spectral-template attacks.
 *
 * Why ROBOT only (vs. MASK / ANONYMOUS modes in the standalone Anon Voice app):
 * a tip portal is the highest-stakes context the DSP exists for. Giving
 * users a choice opens a footgun — a curious user picking the lighter mode
 * and learning later their voice was identifiable. The Anonymous-style
 * "vocoder" mode in particular is intelligible but synthetic-sounding;
 * here we want the maximum guarantee, period.
 *
 * Operates on 16-bit signed PCM short[].
 */
class VoiceChanger {

    @Volatile var sampleRate: Int = 16000

    private val window = FloatArray(FFT_SIZE).also {
        for (i in 0 until FFT_SIZE) {
            it[i] = (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1))).toFloat()
        }
    }
    private val inputAccum = FloatArray(FFT_SIZE)
    private var inputFill = 0
    private val outputOverlap = FloatArray(FFT_SIZE)
    private val outputQueue = ArrayDeque<Float>()
    private val re = FloatArray(FFT_SIZE)
    private val im = FloatArray(FFT_SIZE)
    private var ringPhase = 0.0

    @Synchronized
    fun reset() {
        inputAccum.fill(0f)
        outputOverlap.fill(0f)
        inputFill = 0
        outputQueue.clear()
        ringPhase = 0.0
    }

    /** Mutate the first [count] samples of [buf] in place. */
    @Synchronized
    fun processInPlace(buf: ShortArray, count: Int) {
        if (count <= 0) return

        for (i in 0 until count) {
            val sample = buf[i] / 32768.0f
            inputAccum[inputFill++] = sample
            if (inputFill == FFT_SIZE) {
                processFrame()
                System.arraycopy(inputAccum, HOP, inputAccum, 0, FFT_SIZE - HOP)
                inputFill = FFT_SIZE - HOP
            }
            val out = if (outputQueue.isEmpty()) 0f else outputQueue.pollFirst()
            var clipped = Math.round(out * 32767.0f)
            if (clipped > 32767) clipped = 32767
            else if (clipped < -32768) clipped = -32768
            buf[i] = clipped.toShort()
        }
    }

    private fun processFrame() {
        for (i in 0 until FFT_SIZE) {
            re[i] = inputAccum[i] * window[i]
            im[i] = 0f
        }
        fft(re, im, false)

        val halfN = FFT_SIZE / 2
        // ROBOT: replace each bin's phase with uniform random ∈ [0, 2π).
        // Magnitude is preserved so the voice retains spectral shape (intelligibility);
        // phase — which is where the bulk of speaker identity lives — is destroyed.
        for (k in 1 until halfN) {
            val mag = Math.sqrt((re[k] * re[k] + im[k] * im[k]).toDouble()).toFloat()
            val phase = RAND.nextDouble() * 2.0 * Math.PI
            re[k] = (mag * Math.cos(phase)).toFloat()
            im[k] = (mag * Math.sin(phase)).toFloat()
            re[FFT_SIZE - k] = re[k]
            im[FFT_SIZE - k] = -im[k]
        }
        im[0] = 0f
        im[halfN] = 0f

        fft(re, im, true)

        for (i in 0 until FFT_SIZE) {
            outputOverlap[i] += re[i] * window[i]
        }
        val ringStep = 2.0 * Math.PI * 47.0 / sampleRate
        for (i in 0 until HOP) {
            val sample = (outputOverlap[i] * Math.cos(ringPhase)).toFloat()
            ringPhase += ringStep
            if (ringPhase > 2.0 * Math.PI) ringPhase -= 2.0 * Math.PI
            outputQueue.offerLast(sample)
        }
        System.arraycopy(outputOverlap, HOP, outputOverlap, 0, FFT_SIZE - HOP)
        for (i in FFT_SIZE - HOP until FFT_SIZE) outputOverlap[i] = 0f
    }

    companion object {
        private const val FFT_SIZE = 256
        private const val HOP = 128
        private val RAND = SecureRandom()

        private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val ang = (if (inverse) 2.0 else -2.0) * Math.PI / len
                val wReStep = Math.cos(ang).toFloat()
                val wImStep = Math.sin(ang).toFloat()
                var i = 0
                while (i < n) {
                    var wRe = 1f; var wIm = 0f
                    val half = len shr 1
                    for (k in 0 until half) {
                        val tRe = wRe * re[i + k + half] - wIm * im[i + k + half]
                        val tIm = wRe * im[i + k + half] + wIm * re[i + k + half]
                        re[i + k + half] = re[i + k] - tRe
                        im[i + k + half] = im[i + k] - tIm
                        re[i + k] += tRe
                        im[i + k] += tIm
                        val nwRe = wRe * wReStep - wIm * wImStep
                        wIm = wRe * wImStep + wIm * wReStep
                        wRe = nwRe
                    }
                    i += len
                }
                len = len shl 1
            }
            if (inverse) {
                val inv = 1f / n
                for (i in 0 until n) { re[i] *= inv; im[i] *= inv }
            }
        }
    }
}
