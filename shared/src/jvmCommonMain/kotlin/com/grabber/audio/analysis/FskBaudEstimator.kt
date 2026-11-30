package com.grabber.audio.analysis

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Velocità di simbolo stimata: [coherence] 0..1 è la regolarità delle transizioni a quella velocità. */
data class BaudEstimate(val baud: Double, val coherence: Double)

/**
 * Stima della velocità di simbolo FSK dalla differenza mark−space: i due toni vengono portati in
 * banda base, filtrati con una media mobile lunga 1/shift (che annulla l'altro tono) e confrontati.
 * Gli istanti delle transizioni (passaggi per zero con isteresi, interpolati) cadono solo su multipli
 * del periodo di bit: per ogni velocità candidata si misura la coerenza di fase delle transizioni
 * ripiegate sul periodo (prima e seconda armonica, per gli stop da 1,5 bit), cioè il picco
 * dell'autocorrelazione del segnale di transizione a quel ritardo.
 * Una velocità è valida se la coerenza è alta e quasi nessun intervallo tra transizioni è più corto
 * di 0,7 bit; tra le valide vince la più bassa (un segnale a 50 baud è coerente anche a 100).
 */
object FskBaudEstimator {
    val CANDIDATES = listOf(45.45, 50.0, 75.0, 100.0)

    private const val MIN_TRANSITIONS = 30
    private const val MIN_COHERENCE = 0.5
    private const val MAX_SHORT_FRACTION = 0.08
    private const val HYSTERESIS = 0.4

    fun estimate(samples: FloatArray, sampleRate: Int, centerHz: Double, shiftHz: Double): BaudEstimate? {
        val transitions = transitions(samples, sampleRate, centerHz, shiftHz)
        if (transitions.size < MIN_TRANSITIONS) return null
        val intervals = DoubleArray(transitions.size - 1) { transitions[it + 1] - transitions[it] }
        for (baud in CANDIDATES) {
            val period = sampleRate / baud
            val short = intervals.count { it < period * 0.7 }.toDouble() / intervals.size
            if (short > MAX_SHORT_FRACTION) continue
            val coherence = maxOf(coherence(transitions, period), coherence(transitions, period / 2))
            if (coherence >= MIN_COHERENCE) return BaudEstimate(baud, coherence)
        }
        return null
    }

    /** Ampiezza media del fasore delle transizioni ripiegate su [period] campioni. */
    private fun coherence(times: DoubleArray, period: Double): Double {
        var re = 0.0
        var im = 0.0
        for (t in times) {
            val phase = 2 * PI * t / period
            re += cos(phase)
            im += sin(phase)
        }
        return hypot(re, im) / times.size
    }

    /** Istanti (in campioni, frazionari) dei cambi di tono. */
    internal fun transitions(samples: FloatArray, sampleRate: Int, centerHz: Double, shiftHz: Double): DoubleArray {
        val length = (sampleRate / shiftHz).roundToInt().coerceAtLeast(4)
        val low = Mixer(centerHz - shiftHz / 2, sampleRate, length)
        val high = Mixer(centerHz + shiftHz / 2, sampleRate, length)
        val out = ArrayList<Double>()
        var state = 0
        var previous = 0.0
        var lastZero = -1.0
        for (n in samples.indices) {
            val pl = low.process(samples[n])
            val ph = high.process(samples[n])
            if (n < length) continue
            val d = (ph - pl) / (ph + pl + 1e-12)
            if ((previous < 0) != (d < 0)) {
                // Passaggio per zero interpolato tra il campione precedente e questo.
                lastZero = n - 1 + previous / (previous - d)
            }
            previous = d
            val now = when {
                d > HYSTERESIS -> 1
                d < -HYSTERESIS -> -1
                else -> state
            }
            if (now != state) {
                if (state != 0 && lastZero >= 0) out += lastZero
                state = now
            }
        }
        return out.toDoubleArray()
    }

    /** Conversione in banda base a [frequencyHz] con media mobile di [length] campioni; restituisce la potenza. */
    private class Mixer(frequencyHz: Double, sampleRate: Int, private val length: Int) {
        private val stepCos = cos(2 * PI * frequencyHz / sampleRate)
        private val stepSin = sin(2 * PI * frequencyHz / sampleRate)
        private var oscCos = 1.0
        private var oscSin = 0.0
        private val bufRe = DoubleArray(length)
        private val bufIm = DoubleArray(length)
        private var sumRe = 0.0
        private var sumIm = 0.0
        private var index = 0
        private var count = 0

        fun process(sample: Float): Double {
            val re = sample * oscCos
            val im = -sample * oscSin
            sumRe += re - bufRe[index]
            sumIm += im - bufIm[index]
            bufRe[index] = re
            bufIm[index] = im
            index = (index + 1) % length
            // Oscillatore a rotazione, rinormalizzato periodicamente.
            val c = oscCos * stepCos - oscSin * stepSin
            oscSin = oscSin * stepCos + oscCos * stepSin
            oscCos = c
            if (++count % 1024 == 0) {
                val norm = hypot(oscCos, oscSin)
                oscCos /= norm
                oscSin /= norm
                // Ricalcolo delle somme per non accumulare errori di arrotondamento.
                sumRe = bufRe.sum()
                sumIm = bufIm.sum()
            }
            return sumRe * sumRe + sumIm * sumIm
        }
    }
}
