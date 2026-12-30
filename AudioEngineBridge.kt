package com.gravitus.teststudio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Native Android AudioRecord + radix-2 FFT bridge.
 * Fixes Samsung One UI WebView "mic unavailable" bugs even after OS permission is granted.
 */
class AudioEngineBridge(
    private val context: Context,
    private val onBands: (bass: Double, low: Double, mid: Double, high: Double, rms: Double, peak: Double) -> Unit,
    private val onStatus: (ok: Boolean, message: String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var worker: Thread? = null
    private var audioRecord: AudioRecord? = null

    private val fftSize = 1024
    private val hann = DoubleArray(fftSize) { i ->
        0.5 * (1.0 - cos(2.0 * PI * i / (fftSize - 1)))
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return

        // Ensure device audio mode isn't locked in call/voip routing
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Throwable) {}

        val sources = listOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
            MediaRecorder.AudioSource.DEFAULT to "DEFAULT"
        )
        val rates = listOf(48000, 44100, 16000)

        var chosen: AudioRecord? = null
        var chosenRate = 44100
        var chosenSrcName = "MIC"

        for ((src, name) in sources) {
            for (rate in rates) {
                try {
                    val minBuf = AudioRecord.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minBuf <= 0) continue
                    val bufSize = maxOf(minBuf * 2, fftSize * 4)
                    val rec = AudioRecord(
                        src,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        chosen = rec
                        chosenRate = rate
                        chosenSrcName = name
                        break
                    } else {
                        rec.release()
                    }
                } catch (_: Throwable) {
                    // try next combination
                }
            }
            if (chosen != null) break
        }

        if (chosen == null) {
            mainHandler.post { onStatus(false, "Hardware mic busy or blocked by another app.") }
            return
        }

        audioRecord = chosen
        try {
            chosen.startRecording()
        } catch (e: Throwable) {
            chosen.release()
            audioRecord = null
            mainHandler.post { onStatus(false, "Could not start recording: ${e.message}") }
            return
        }

        running = true
        mainHandler.post { onStatus(true, "Live Mic active (${chosenRate / 1000}kHz $chosenSrcName)") }

        worker = Thread({
            val pcm = ShortArray(fftSize)
            val real = DoubleArray(fftSize)
            val imag = DoubleArray(fftSize)
            var lastPushMs = 0L

            while (running) {
                val read = try {
                    chosen.read(pcm, 0, fftSize)
                } catch (_: Throwable) {
                    -1
                }
                if (read <= 0) {
                    Thread.sleep(10)
                    continue
                }

                // DC-centered PCM -> Hann window + RMS
                var sumSq = 0.0
                var maxAbs = 0.0
                val n = minOf(read, fftSize)
                for (i in 0 until fftSize) {
                    val sample = if (i < n) pcm[i] / 32768.0 else 0.0
                    real[i] = sample * hann[i]
                    imag[i] = 0.0
                    val a = kotlin.math.abs(sample)
                    sumSq += sample * sample
                    if (a > maxAbs) maxAbs = a
                }
                val rms = (sqrt(sumSq / n) * 4.2).coerceIn(0.0, 1.0)

                fft(real, imag)

                val binHz = chosenRate.toDouble() / fftSize.toDouble()
                fun bandEnergy(f1: Double, f2: Double): Double {
                    val i1 = (f1 / binHz).toInt().coerceIn(1, fftSize / 2 - 1)
                    val i2 = (f2 / binHz).toInt().coerceIn(i1, fftSize / 2 - 1)
                    var sum = 0.0
                    var count = 0
                    for (i in i1..i2) {
                        val mag = sqrt(real[i] * real[i] + imag[i] * imag[i]) / (fftSize * 0.25)
                        sum += mag
                        count++
                    }
                    return if (count > 0) (sum / count * 3.8).coerceIn(0.0, 1.0) else 0.0
                }

                val now = System.currentTimeMillis()
                if (now - lastPushMs >= 16L) { // ~60 fps cap
                    lastPushMs = now
                    val bass = bandEnergy(25.0, 130.0)
                    val low  = bandEnergy(130.0, 420.0)
                    val mid  = bandEnergy(420.0, 2400.0)
                    val high = bandEnergy(2400.0, 10000.0)
                    val peak = maxOf(bass, low, mid, high, maxAbs.coerceIn(0.0, 1.0))
                    mainHandler.post {
                        if (running) onBands(bass, low, mid, high, rms, peak)
                    }
                }
            }
        }, "TestStudioMicThread")
        worker?.start()
    }

    fun stop() {
        running = false
        try {
            worker?.join(200)
        } catch (_: InterruptedException) {}
        worker = null
        try {
            audioRecord?.stop()
        } catch (_: Throwable) {}
        try {
            audioRecord?.release()
        } catch (_: Throwable) {}
        audioRecord = null
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenR = cos(ang)
            val wlenI = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + len / 2] * wr - im[i + k + len / 2] * wi
                    val vi = re[i + k + len / 2] * wi + im[i + k + len / 2] * wr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val nwr = wr * wlenR - wi * wlenI
                    wi = wr * wlenI + wi * wlenR
                    wr = nwr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
