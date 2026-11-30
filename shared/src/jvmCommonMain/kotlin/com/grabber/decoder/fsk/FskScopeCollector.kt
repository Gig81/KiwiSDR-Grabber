package com.grabber.decoder.fsk

import com.grabber.decoder.DecoderSink
import com.grabber.model.digital.FskScope

/**
 * Raccoglie i dati dello scope mark/space ([FskScope]) di un decoder FSK: media del discriminatore su
 * un quarto di bit in un anello di [FskScope.MAX_POINTS] punti e picco della quota di potenza dei due
 * toni. Pubblica al massimo [FskScope.MAX_UPDATES_PER_SECOND] volte al secondo (di audio elaborato),
 * così la UI non viene ricomposta a ogni frame.
 */
internal class FskScopeCollector(samplesPerBit: Int, sampleRate: Int) {
    private val decimation = (samplesPerBit / FskScope.POINTS_PER_BIT).coerceAtLeast(1)
    private val intervalSamples = (sampleRate / FskScope.MAX_UPDATES_PER_SECOND).coerceAtLeast(1)
    private val ring = FloatArray(FskScope.MAX_POINTS)
    private var ringIndex = 0
    private var ringCount = 0
    private var accumulator = 0.0
    private var accumulated = 0
    private var markPeak = 0.0
    private var spacePeak = 0.0
    private var pendingSamples = 0

    /** Un campione: valore morbido del discriminatore (+ = mark) e quote di potenza dei due toni. */
    fun push(soft: Double, markLevel: Double, spaceLevel: Double) {
        accumulator += soft
        if (markLevel > markPeak) markPeak = markLevel
        if (spaceLevel > spacePeak) spacePeak = spaceLevel
        if (++accumulated < decimation) return
        ring[ringIndex] = (accumulator / accumulated).toFloat().coerceIn(-1f, 1f)
        ringIndex = (ringIndex + 1) % ring.size
        if (ringCount < ring.size) ringCount++
        accumulator = 0.0
        accumulated = 0
    }

    /**
     * Da chiamare dopo ogni blocco di [count] campioni: se è trascorso l'intervallo pubblica lo scope
     * nelle metriche e azzera i picchi dei toni.
     */
    fun publishIfDue(count: Int, sink: DecoderSink) {
        pendingSamples += count
        if (pendingSamples < intervalSamples) return
        pendingSamples = 0
        val snapshot = snapshot()
        sink.metrics { it.copy(scope = snapshot) }
    }

    fun snapshot(): FskScope {
        val start = if (ringCount < ring.size) 0 else ringIndex
        val trace = List(ringCount) { ring[(start + it) % ring.size] }
        val scope = FskScope(trace, markPeak.toFloat().coerceIn(0f, 1f), spacePeak.toFloat().coerceIn(0f, 1f))
        markPeak = 0.0
        spacePeak = 0.0
        return scope
    }

    fun reset() {
        ring.fill(0f)
        ringIndex = 0
        ringCount = 0
        accumulator = 0.0
        accumulated = 0
        markPeak = 0.0
        spacePeak = 0.0
        pendingSamples = 0
    }
}
