package com.grabber.decoder.fsk

import com.grabber.decoder.DecoderSink
import com.grabber.decoder.LocalDecoder
import com.grabber.model.digital.DecodedItem
import com.grabber.model.digital.DecoderMetrics
import com.grabber.model.digital.DigitalModeParams
import com.grabber.model.digital.FskParams
import com.grabber.model.digital.FskPreset
import com.grabber.model.digital.FskScope
import com.grabber.model.digital.Ita2Variant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scope mark/space dei decoder FSK (limiti e frequenza di aggiornamento) e tabelle ITA2. */
class FskScopeAndIta2Tests {
    private val rate = 12000

    private class ScopeSink : DecoderSink {
        val text = StringBuilder()
        var metrics = DecoderMetrics()
        val scopes = ArrayList<FskScope>()
        override fun add(item: DecodedItem) = Unit
        override fun appendText(text: String) { this.text.append(text) }
        override fun status(text: String) = Unit
        override fun skimmer(audioHz: Int, frequencyKhz: Double, wpm: Int, char: Char) = Unit
        override fun metrics(update: (DecoderMetrics) -> DecoderMetrics) {
            val previous = metrics.scope
            metrics = update(metrics)
            val current = metrics.scope
            if (current != null && current !== previous) scopes += current
        }
        override fun newImage(width: Int, title: String) = Unit
        override fun imageRow(pixels: IntArray) = Unit
        override fun imageCompleted() = Unit
    }

    private fun run(decoder: LocalDecoder, signal: FloatArray, frame: Int = 512): ScopeSink {
        val sink = ScopeSink()
        var i = 0
        while (i < signal.size) {
            val n = minOf(frame, signal.size - i)
            decoder.process(signal.copyOfRange(i, i + n), n, rate, sink)
            i += n
        }
        return sink
    }

    private fun hamSignal(): FloatArray {
        val params = FskParams.forPreset(FskPreset.HAM)
        val halves = FskSignalGenerator.ita2Bits("RYRYRYRY THE QUICK BROWN FOX ".repeat(3), params.framing.stopBits)
        return FskSignalGenerator(rate).modulate(halves, params.baud * 2, params.centerHz.toDouble(), params.shiftHz.toDouble(), leadInSeconds = 1.2)
    }

    private fun assertBounded(scopes: List<FskScope>) {
        for (s in scopes) {
            assertTrue(s.trace.size <= FskScope.MAX_POINTS, "punti ${s.trace.size}")
            assertTrue(s.trace.all { it in -1f..1f })
            assertTrue(s.markLevel in 0f..1f && s.spaceLevel in 0f..1f)
        }
    }

    @Test
    fun rttyScopeIsBoundedAndThrottled() {
        val signal = hamSignal()
        val seconds = signal.size / rate.toDouble()
        for (frame in listOf(64, 512, 4096)) {
            val sink = run(RttyDecoder(FskParams.forPreset(FskPreset.HAM)), signal, frame)
            val updates = sink.scopes.size
            assertTrue(updates <= seconds * FskScope.MAX_UPDATES_PER_SECOND + 1, "aggiornamenti $updates in $seconds s (frame $frame)")
            assertTrue(updates >= seconds * FskScope.MAX_UPDATES_PER_SECOND / 4, "troppo pochi aggiornamenti: $updates (frame $frame)")
            assertBounded(sink.scopes)
        }
    }

    @Test
    fun cleanSignalShowsBothTonesAndASquareTrace() {
        val sink = run(RttyDecoder(FskParams.forPreset(FskPreset.HAM)), hamSignal())
        val last = sink.scopes[sink.scopes.size / 2]
        assertEquals(FskScope.MAX_POINTS, last.trace.size)
        assertTrue(last.trace.any { it > 0.8f } && last.trace.any { it < -0.8f }, "traccia ${last.trace}")
        assertTrue(last.markLevel > 0.5f && last.spaceLevel > 0.5f, "livelli ${last.markLevel} ${last.spaceLevel}")
    }

    @Test
    fun noiseShowsLowToneLevels() {
        val random = Random(99)
        val noise = FloatArray(rate * 3) { ((random.nextDouble() - 0.5) * 0.6).toFloat() }
        val sink = run(RttyDecoder(FskParams.forPreset(FskPreset.HAM)), noise)
        assertBounded(sink.scopes)
        val last = sink.scopes.last()
        assertTrue(last.markLevel < 0.3f && last.spaceLevel < 0.3f, "livelli ${last.markLevel} ${last.spaceLevel}")
    }

    @Test
    fun navtexAndDscPublishTheScope() {
        val bits = FskSignalGenerator.sitorBits("ZCZC EA01 TEST NNNN")
        val signal = FskSignalGenerator(rate).modulate(bits, 100.0, 500.0, 170.0, leadInSeconds = 1.0)
        val seconds = signal.size / rate.toDouble()
        for (decoder in listOf(NavtexDecoder(DigitalModeParams()), DscDecoder(DigitalModeParams()))) {
            val sink = run(decoder, signal)
            assertTrue(sink.scopes.isNotEmpty())
            assertTrue(sink.scopes.size <= seconds * FskScope.MAX_UPDATES_PER_SECOND + 1)
            assertBounded(sink.scopes)
        }
    }

    @Test
    fun collectorKeepsTheMostRecentPoints() {
        val collector = FskScopeCollector(samplesPerBit = 4, sampleRate = rate)
        // Un punto per campione: 0..199 in valore crescente, normalizzato in -1..1.
        repeat(200) { collector.push(it / 200.0, 0.2, 0.4) }
        val scope = collector.snapshot()
        assertEquals(FskScope.MAX_POINTS, scope.trace.size)
        assertEquals((199 / 200.0).toFloat(), scope.trace.last())
        assertEquals((104 / 200.0).toFloat(), scope.trace.first())
        assertEquals(0.2f, scope.markLevel)
        assertEquals(0.4f, scope.spaceLevel)
        // I picchi dei toni ripartono a ogni pubblicazione.
        assertEquals(0f, collector.snapshot().markLevel)
        collector.reset()
        assertTrue(collector.snapshot().trace.isEmpty())
    }

    // ── Tabelle ITA2 ──

    private fun figures(variant: Ita2Variant, code: Int): Char? {
        val decoder = Ita2Decoder(variant, unshiftOnSpace = false)
        decoder.decode(Ita2Decoder.FIGS)
        return decoder.decode(code)
    }

    @Test
    fun usTtyFiguresTable() {
        val v = Ita2Variant.US_TTY
        assertEquals('\u0007', figures(v, 0x05)) // S
        assertEquals('$', figures(v, 0x09)) // D
        assertEquals('!', figures(v, 0x0D)) // F
        assertEquals('\'', figures(v, 0x0B)) // J
        assertEquals('"', figures(v, 0x11)) // Z
        assertEquals('#', figures(v, 0x14)) // H
        assertEquals('&', figures(v, 0x1A)) // G
        assertEquals(';', figures(v, 0x1E)) // V
    }

    @Test
    fun internationalFiguresTable() {
        val v = Ita2Variant.INTERNATIONAL
        assertEquals('\'', figures(v, 0x05)) // S
        assertNull(figures(v, 0x09)) // D = WRU (chi è?)
        assertNull(figures(v, 0x0D)) // F, segno nazionale
        assertEquals('\u0007', figures(v, 0x0B)) // J = campanello
        assertEquals('+', figures(v, 0x11)) // Z
        assertNull(figures(v, 0x14)) // H, segno nazionale
        assertNull(figures(v, 0x1A)) // G, segno nazionale
        assertEquals('=', figures(v, 0x1E)) // V
    }

    @Test
    fun lettersDigitsAndCommonSignsAreTheSameInBothVariants() {
        for (code in 0..31) {
            if (code == Ita2Decoder.LTRS || code == Ita2Decoder.FIGS) continue
            val us = Ita2Decoder(Ita2Variant.US_TTY).also { it.decode(Ita2Decoder.LTRS) }.decode(code)
            val intl = Ita2Decoder(Ita2Variant.INTERNATIONAL).also { it.decode(Ita2Decoder.LTRS) }.decode(code)
            assertEquals(us, intl, "lettere, codice $code")
        }
        val shared = mapOf(0x01 to '3', 0x03 to '-', 0x06 to '8', 0x07 to '7', 0x0A to '4', 0x0C to ',', 0x0E to ':',
            0x0F to '(', 0x10 to '5', 0x12 to ')', 0x13 to '2', 0x15 to '6', 0x16 to '0', 0x17 to '1', 0x18 to '9',
            0x19 to '?', 0x1C to '.', 0x1D to '/')
        for ((code, char) in shared) {
            assertEquals(char, figures(Ita2Variant.US_TTY, code))
            assertEquals(char, figures(Ita2Variant.INTERNATIONAL, code))
        }
    }

    @Test
    fun presetsChooseTheAlphabet() {
        assertEquals(Ita2Variant.US_TTY, FskParams.forPreset(FskPreset.HAM).alphabet)
        assertEquals(Ita2Variant.INTERNATIONAL, FskParams.forPreset(FskPreset.DWD).alphabet)
        assertEquals(Ita2Variant.US_TTY, FskParams().alphabet)
    }

    /** Mezzi bit di una sequenza di codici ITA2 asincroni (start, 5 dati, stop 1,5). */
    private fun halves(codes: List<Int>): List<Int> {
        val out = ArrayList<Int>()
        for (code in codes) {
            repeat(2) { out += 0 }
            for (b in 0 until 5) repeat(2) { out += (code shr b) and 1 }
            repeat(3) { out += 1 }
        }
        return out
    }

    @Test
    fun rttyDecoderUsesTheSelectedAlphabet() {
        // "TEST 1+1=" in ITA2 internazionale: FIGS Q Z Q V.
        val letters = listOf(0x10, 0x01, 0x05, 0x10)
        val body = listOf(Ita2Decoder.LTRS, Ita2Decoder.LTRS) + letters + listOf(Ita2Decoder.SPACE, Ita2Decoder.FIGS, 0x17, 0x11, 0x17, 0x1E, Ita2Decoder.LTRS)
        val codes = (1..4).flatMap { body }
        val base = FskParams.forPreset(FskPreset.HAM)
        val signal = FskSignalGenerator(rate).modulate(halves(codes), base.baud * 2, base.centerHz.toDouble(), base.shiftHz.toDouble(), leadInSeconds = 1.2)

        val intl = run(RttyDecoder(base.copy(alphabet = Ita2Variant.INTERNATIONAL)), signal).text.toString()
        assertTrue("TEST 1+1=" in intl, "uscita: $intl")
        val us = run(RttyDecoder(base), signal).text.toString()
        assertTrue("TEST 1\"1;" in us, "uscita: $us")

        // Il cambio di tabella con il decoder attivo non lo ricrea e vale subito.
        val decoder = RttyDecoder(base)
        assertTrue(decoder.updateParams(DigitalModeParams(rtty = base.copy(alphabet = Ita2Variant.INTERNATIONAL))))
        val switched = run(decoder, signal).text.toString()
        assertTrue("TEST 1+1=" in switched, "uscita: $switched")
    }
}
