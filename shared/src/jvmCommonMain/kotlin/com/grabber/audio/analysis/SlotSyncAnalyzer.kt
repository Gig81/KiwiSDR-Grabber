package com.grabber.audio.analysis

import com.grabber.model.digital.DigitalMode

/**
 * Sincronismo temporale dei modi a cicli UTC: FT8 trasmette da +0,5 s a +13,1 s di ogni ciclo
 * di 15 s, FT4 da +0,5 s a +5,0 s di ogni ciclo di 7,5 s, WSPR da +1 s a +111,6 s dei minuti pari.
 *
 * Per ogni blocco FFT si registra la "tonalità" (quota dell'energia nei bin molto sopra la mediana,
 * indipendente dal guadagno e quindi dall'AGC) con l'ora UTC del blocco. Ripiegando lo storico sul
 * ciclo del modo si confronta la tonalità media nella parte "in trasmissione" con quella nella pausa:
 * i segnali allineati ai cicli danno un rapporto alto, i segnali continui circa 1. Si prova una serie
 * di ritardi (latenza del flusso audio, orologi non perfetti) e si tiene il migliore.
 */
class SlotSyncAnalyzer(private val capacity: Int = 1600) {
    /**
     * Finestre di un modo, in secondi dall'inizio del periodo: [on] in trasmissione, [off] pause. Ogni
     * pausa deve essere quieta da sola (conta la più rumorosa), così un segnale FT8 non sembra FT4.
     */
    private class Slot(val periodS: Double, val on: List<ClosedFloatingPointRange<Double>>, val off: List<ClosedFloatingPointRange<Double>>)

    /** Esito: [ratio] tonalità in trasmissione / in pausa; [aligned] vero sopra la soglia, falso se contraddetto. */
    data class Alignment(val ratio: Double, val aligned: Boolean)

    private val times = LongArray(capacity)
    private val values = DoubleArray(capacity)
    private var size = 0
    private var head = 0

    fun reset() {
        size = 0
        head = 0
    }

    fun add(timeMs: Long, tonality: Double) {
        times[head] = timeMs
        values[head] = tonality
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    /** Allineamento per FT8, FT4 o WSPR; null se lo storico non copre ancora un ciclo con la sua pausa. */
    fun alignment(mode: DigitalMode): Alignment? {
        val slot = SLOTS[mode] ?: return null
        if (size < 20) return null
        val first = times[(head - size + capacity) % capacity]
        val last = times[(head - 1 + capacity) % capacity]
        if (last - first < (slot.periodS * 1000).toLong()) return null
        var best: Double? = null
        var delay = DELAY_MIN_S
        while (delay <= DELAY_MAX_S + 1e-9) {
            val r = ratio(slot, delay)
            if (r != null && (best == null || r > best)) best = r
            delay += DELAY_STEP_S
        }
        val r = best ?: return null
        return when {
            r >= ALIGNED_RATIO -> Alignment(r, true)
            r <= NOT_ALIGNED_RATIO -> Alignment(r, false)
            else -> null
        }
    }

    private fun ratio(slot: Slot, delayS: Double): Double? {
        val periodMs = (slot.periodS * 1000).toLong()
        val delayMs = (delayS * 1000).toLong()
        var onSum = 0.0
        var onCount = 0
        val offSum = DoubleArray(slot.off.size)
        val offCount = IntArray(slot.off.size)
        for (n in 0 until size) {
            val index = (head - size + n + capacity) % capacity
            val phase = Math.floorMod(times[index] - delayMs, periodMs) / 1000.0
            if (slot.on.any { phase in it }) {
                onSum += values[index]
                onCount++
                continue
            }
            val off = slot.off.indexOfFirst { phase in it }
            if (off >= 0) {
                offSum[off] += values[index]
                offCount[off]++
            }
        }
        if (onCount < MIN_ON_BLOCKS || offCount.any { it < MIN_OFF_BLOCKS }) return null
        val loudestOff = offSum.indices.maxOf { offSum[it] / offCount[it] }
        return (onSum / onCount) / maxOf(loudestOff, MIN_TONALITY)
    }

    companion object {
        private val SLOTS = mapOf(
            DigitalMode.FT8 to Slot(15.0, listOf(1.0..12.5), listOf(13.6..14.99)),
            // FT4 su due cicli da 7,5 s: entrambe le pause devono essere quiete.
            DigitalMode.FT4 to Slot(15.0, listOf(1.0..4.5, 8.5..12.0), listOf(5.4..7.4, 12.9..14.9)),
            DigitalMode.WSPR to Slot(120.0, listOf(5.0..105.0), listOf(112.5..119.99))
        )
        private const val DELAY_MIN_S = -1.0
        private const val DELAY_MAX_S = 2.5
        private const val DELAY_STEP_S = 0.25
        private const val MIN_ON_BLOCKS = 15
        private const val MIN_OFF_BLOCKS = 4
        private const val MIN_TONALITY = 0.005

        /** Rapporto oltre il quale il segnale è considerato allineato ai cicli. */
        const val ALIGNED_RATIO = 1.6

        /** Rapporto sotto il quale l'allineamento è escluso (segnale continuo). */
        const val NOT_ALIGNED_RATIO = 1.15

        /**
         * Tonalità di un blocco: quota dell'energia nei bin oltre 10 volte la mediana tra [first] e [last].
         * [scratch] è un array di lavoro riusato (almeno last − first + 1 elementi).
         */
        fun tonality(power: DoubleArray, first: Int, last: Int, scratch: DoubleArray): Double {
            val n = last - first + 1
            if (n < 8) return 0.0
            var total = 0.0
            for (k in 0 until n) {
                scratch[k] = power[first + k]
                total += scratch[k]
            }
            if (total <= 0.0) return 0.0
            java.util.Arrays.sort(scratch, 0, n)
            val threshold = scratch[n / 2] * 10
            var tonal = 0.0
            for (k in n - 1 downTo 0) {
                if (scratch[k] <= threshold) break
                tonal += scratch[k]
            }
            return tonal / total
        }
    }
}
