package com.grabber.audio.analysis

import com.grabber.decoder.fsk.FskDecoders
import com.grabber.decoder.fsk.FskSignalGenerator
import com.grabber.model.ModulationMode
import com.grabber.model.digital.DigitalMode
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Caratteristiche aggiunte al riconoscimento: velocità FSK, prova con il decoder locale,
 * intestazione VIS, sincronismo con i cicli UTC e larghezza dei segnali FT8/FT4/WSPR, voce e rumore.
 * Tutti i segnali sono sintetici; l'orologio è iniettato e segue i campioni.
 */
class ModeRecognitionFeatureTests {
    private val rate = 12000

    /** Inizio di un minuto pari UTC (multiplo di 120 s, quindi anche di 15 e 7,5 s). */
    private val evenMinute = 1_700_000_040_000L

    private var lastDebug = ""

    private fun classify(
        signal: FloatArray,
        context: ModeClassifier.Context,
        startMs: Long = evenMinute,
        withTrial: Boolean = false
    ): ModeSuggestion? {
        var now = startMs
        val classifier = ModeClassifier(clock = { now }, trialFactory = if (withTrial) FskDecoders else null)
        classifier.setContext(context)
        var i = 0
        while (i < signal.size) {
            val n = minOf(1024, signal.size - i)
            now = startMs + (i + n) * 1000L / rate
            classifier.process(signal.copyOfRange(i, i + n), n, rate)
            i += n
        }
        lastDebug = classifier.debugInfo
        return classifier.suggestion
    }

    private fun noise(seconds: Double, rms: Double, seed: Int = 3): FloatArray {
        val random = Random(seed)
        return FloatArray((seconds * rate).toInt()) { ((random.nextDouble() - 0.5) * 2 * rms * 1.7).toFloat() }
    }

    private fun mix(a: FloatArray, b: FloatArray) = FloatArray(minOf(a.size, b.size)) { a[it] + b[it] }

    private fun randomBits(count: Int, seed: Int = 9) = Random(seed).let { r -> List(count) { r.nextInt(2) } }

    private val usb = ModeClassifier.Context(ModulationMode.USB, 9500.0, 300, 2700)

    // ── Velocità di simbolo FSK ──

    @Test
    fun baudRateIsEstimatedAtEachStandardRate() {
        for ((baud, shift) in listOf(45.45 to 170.0, 50.0 to 450.0, 75.0 to 850.0, 100.0 to 170.0)) {
            val bits = randomBits((baud * 8).toInt(), seed = baud.toInt())
            val signal = mix(FskSignalGenerator(rate).modulate(bits, baud, 1500.0, shift, leadInSeconds = 0.0), noise(8.0, 0.05))
            val estimate = FskBaudEstimator.estimate(signal, rate, 1500.0, shift)
            assertEquals(baud, estimate?.baud, "baud $baud shift $shift: stima $estimate")
        }
    }

    @Test
    fun asyncRttyWithOneAndAHalfStopBitsKeepsItsRate() {
        val text = "CQ CQ DE IK7ABC IK7ABC PSE K RYRYRY THE QUICK BROWN FOX 0123456789\n".repeat(3)
        for (baud in listOf(45.45, 50.0)) {
            val halves = FskSignalGenerator.ita2Bits(text, 1.5)
            val signal = FskSignalGenerator(rate).modulate(halves, baud * 2, 1000.0, 170.0, leadInSeconds = 0.0)
            val estimate = FskBaudEstimator.estimate(signal.copyOf(minOf(signal.size, 8 * rate)), rate, 1000.0, 170.0)
            assertEquals(baud, estimate?.baud, "ITA2 5N1,5 a $baud baud: stima $estimate")
        }
    }

    @Test
    fun noiseHasNoBaudRate() {
        assertNull(FskBaudEstimator.estimate(noise(8.0, 0.3), rate, 1500.0, 170.0))
    }

    @Test
    fun suggestionShowsShiftAndBaud() {
        val fsk = FskSignalGenerator(rate).modulate(randomBits(600), 50.0, 1000.0, 450.0, leadInSeconds = 0.0)
        val result = classify(mix(fsk, noise(12.0, 0.05)), ModeClassifier.Context(ModulationMode.USB, 10099.8, 300, 2700))
        assertEquals(DigitalMode.RTTY, result?.mode, "risultato $result picchi $lastDebug")
        assertEquals(50.0, result?.fskBaud)
        assertEquals("450 Hz / 50 baud", result?.parameters)
        assertEquals("${DigitalMode.RTTY.displayName} 450 Hz / 50 baud", result?.headline)
    }

    @Test
    fun hundredBaudWithoutFrequencyContextIsSitor() {
        val fsk = FskSignalGenerator(rate).modulate(randomBits(1200), 100.0, 500.0, 170.0, leadInSeconds = 0.0)
        val result = classify(mix(fsk, noise(12.0, 0.05)), ModeClassifier.Context(ModulationMode.CW, 9500.0, 300, 700))
        assertEquals(DigitalMode.NAVTEX, result?.mode, "risultato $result picchi $lastDebug")
        assertEquals(100.0, result?.fskBaud)
    }

    @Test
    fun slowFskOnNavtexFrequencyIsRtty() {
        val fsk = FskSignalGenerator(rate).modulate(randomBits(600), 45.45, 500.0, 170.0, leadInSeconds = 0.0)
        val result = classify(mix(fsk, noise(12.0, 0.05)), ModeClassifier.Context(ModulationMode.CW, 518.0, 300, 700))
        assertEquals(DigitalMode.RTTY, result?.mode, "risultato $result picchi $lastDebug")
        assertEquals(45.45, result?.fskBaud)
    }

    // ── Conferma con il decoder in prova ──

    private val rttyText = "CQ CQ DE DDK9 DDK9 WEATHER REPORT 0600 UTC WIND NW 5 SEA 3 VIS GOOD QSL\n"

    @Test
    fun trialDecoderConfirmsRealRttyAndFindsInversion() {
        val halves = FskSignalGenerator.ita2Bits(rttyText.repeat(4), 1.5)
        // DWD: mark sul tono basso.
        val fsk = FskSignalGenerator(rate).modulate(halves, 100.0, 1000.0, 450.0, markHigh = false, leadInSeconds = 0.3)
        val signal = mix(fsk, noise(fsk.size / rate.toDouble(), 0.05))
        val result = classify(signal.copyOf(14 * rate), ModeClassifier.Context(ModulationMode.USB, 10099.8, 300, 2700), withTrial = true)
        assertEquals(DigitalMode.RTTY, result?.mode, "risultato $result picchi $lastDebug")
        assertEquals(TrialVerdict.CONFIRMED, result?.trial, "risultato $result")
        assertEquals(true, result?.fskInverted)
        assertEquals(450, result?.fskShiftHz)
        assertTrue(result!!.confidence >= 0.9, "confidenza ${result.percent}%")
        assertTrue("confermato" in result.detail)
    }

    @Test
    fun trialDecoderRejectsFskWithoutValidCharacters() {
        // Bit casuali: niente start/stop coerenti, il decoder in prova trova solo errori di framing.
        val fsk = FskSignalGenerator(rate).modulate(randomBits(600), 50.0, 1000.0, 450.0, leadInSeconds = 0.0)
        val signal = mix(fsk, noise(12.0, 0.05))
        val context = ModeClassifier.Context(ModulationMode.USB, 10099.8, 300, 2700)
        val withoutTrial = classify(signal, context)!!
        val result = classify(signal, context, withTrial = true)
        assertEquals(TrialVerdict.REJECTED, result?.trial, "risultato $result")
        assertTrue(result!!.confidence < 0.9 && result.confidence < withoutTrial.confidence, "con prova ${result.percent}%, senza ${withoutTrial.percent}%")
    }

    @Test
    fun trialDecoderConfirmsNavtex() {
        val message = "ZCZC GA43\nNAVAREA I 247/26\nENGLAND, EAST COAST.\nCHART GB 1408.\nNNNN\n".repeat(2)
        val bits = FskSignalGenerator.sitorBits(message)
        val fsk = FskSignalGenerator(rate).modulate(bits, 100.0, 500.0, 170.0, markHigh = true, leadInSeconds = 0.3)
        val signal = mix(fsk, noise(fsk.size / rate.toDouble(), 0.05)).copyOf(12 * rate)
        val result = classify(signal, ModeClassifier.Context(ModulationMode.CW, 518.0, 365, 635), withTrial = true)
        assertEquals(DigitalMode.NAVTEX, result?.mode, "risultato $result picchi $lastDebug")
        assertEquals(TrialVerdict.CONFIRMED, result?.trial, "risultato $result")
        assertTrue(result!!.confidence >= 0.95)
    }

    // ── SSTV: intestazione VIS ──

    private class ToneWriter(private val rate: Int) {
        val out = ArrayList<Float>()
        private var phase = 0.0
        fun tone(hz: Double, ms: Double, amplitude: Double = 0.3) {
            repeat((ms * rate / 1000).toInt()) {
                phase += 2 * PI * hz / rate
                out += (amplitude * sin(phase)).toFloat()
            }
        }
        fun silence(samples: Int) = repeat(samples) { out += 0f }
    }

    private fun visSignal(code: Int, padSamples: Int): FloatArray {
        val w = ToneWriter(rate)
        w.silence(padSamples)
        w.tone(1900.0, 300.0)
        w.tone(1200.0, 10.0)
        w.tone(1900.0, 300.0)
        w.tone(1200.0, 30.0)
        var ones = 0
        for (b in 0 until 7) {
            val bit = (code shr b) and 1
            ones += bit
            w.tone(if (bit == 1) 1100.0 else 1300.0, 30.0)
        }
        w.tone(if (ones % 2 == 1) 1100.0 else 1300.0, 30.0)
        w.tone(1200.0, 30.0)
        // Immagine: luminanza variabile tra 1500 e 2300 Hz, con impulsi di sincronismo a 1200 Hz.
        val random = Random(4)
        repeat(60) {
            w.tone(1200.0, 5.0)
            repeat(20) { w.tone(1500.0 + random.nextDouble() * 800, 7.0) }
        }
        val signal = w.out.toFloatArray()
        return mix(signal, noise(signal.size / rate.toDouble() + 1, 0.03))
    }

    @Test
    fun visHeaderGivesSstvWithItsMode() {
        for (pad in listOf(6000, 6037, 6091)) {
            val result = classify(visSignal(44, pad), usb)
            assertEquals(DigitalMode.SSTV, result?.mode, "pad $pad: risultato $result")
            assertEquals("SSTV Martin 1", result?.headline)
            assertTrue(result!!.confidence >= 0.9)
        }
        assertEquals("SSTV Scottie 1", classify(visSignal(60, 6000), usb)?.headline)
    }

    @Test
    fun visDetectorIgnoresNoiseAndTones() {
        val detector = SstvVisDetector()
        val signal = noise(20.0, 0.3)
        assertNull(detector.process(signal, signal.size, rate))
        val w = ToneWriter(rate)
        w.tone(1900.0, 2000.0)
        w.tone(1200.0, 500.0)
        w.tone(1100.0, 500.0)
        val tones = w.out.toFloatArray()
        assertNull(SstvVisDetector().process(tones, tones.size, rate))
    }

    // ── FT8 / FT4 / WSPR: sincronismo UTC e larghezza dei segnali ──

    /**
     * Segnali M-FSK a fase continua: [tones] toni distanti [spacingHz], simboli di [symbolSeconds],
     * trasmessi tra [txStart] e [txEnd] secondi di ogni ciclo di [periodS] (o sempre, se [periodS] è null).
     */
    private fun mfsk(
        seconds: Double,
        baseHz: List<Double>,
        tones: Int,
        spacingHz: Double,
        symbolSeconds: Double,
        periodS: Double?,
        txStart: Double,
        txEnd: Double,
        amplitude: Double = 0.08,
        seed: Int = 7
    ): FloatArray {
        val random = Random(seed)
        val total = (seconds * rate).toInt()
        val out = FloatArray(total)
        val symbolSamples = (symbolSeconds * rate).toInt()
        for (base in baseHz) {
            var phase = 0.0
            var tone = 0
            for (i in 0 until total) {
                val t = i / rate.toDouble()
                val inSlot = periodS == null || (t % periodS).let { it >= txStart && it < txEnd }
                if (i % symbolSamples == 0) tone = random.nextInt(tones)
                if (!inSlot) continue
                phase += 2 * PI * (base + tone * spacingHz) / rate
                out[i] += (amplitude * sin(phase)).toFloat()
            }
        }
        return mix(out, noise(seconds, 0.05, seed = seed + 1))
    }

    private val ft8Bases = listOf(700.0, 1200.0, 1850.0)

    @Test
    fun ft8BurstsAlignedToUtcCyclesAreFt8() {
        val signal = mfsk(33.0, ft8Bases, 8, 6.25, 0.16, 15.0, 0.5, 13.14)
        val result = classify(signal, ModeClassifier.Context(ModulationMode.USB, 14074.0, 300, 2700))
        assertEquals(DigitalMode.FT8, result?.mode, "risultato $result picchi $lastDebug")
        assertTrue(result!!.confidence >= 0.85, "confidenza ${result.percent}% ${result.detail}")
        assertTrue("cicli di 15 s" in result.detail, result.detail)
    }

    @Test
    fun ft8IsRecognizedWithoutFrequencyContextFromTimingAndShape() {
        val signal = mfsk(33.0, ft8Bases, 8, 6.25, 0.16, 15.0, 0.5, 13.14)
        val result = classify(signal, usb)
        assertEquals(DigitalMode.FT8, result?.mode, "risultato $result picchi $lastDebug")
        assertTrue("segnali larghi ~50 Hz" in result!!.detail, result.detail)
    }

    @Test
    fun ft8LikeSignalsOffTheUtcCyclesAreNotFt8() {
        // Stesso segnale ma sfasato di 6 s: le pause cadono a metà ciclo.
        val signal = mfsk(33.0, ft8Bases, 8, 6.25, 0.16, 15.0, 0.5, 13.14)
        val result = classify(signal, ModeClassifier.Context(ModulationMode.USB, 14074.0, 300, 2700), startMs = evenMinute + 6000)
        assertNotEquals(DigitalMode.FT8, result?.mode, "risultato $result")
        // Continuo: nessuna pausa.
        val continuous = mfsk(33.0, ft8Bases, 8, 6.25, 0.16, null, 0.0, 0.0)
        val second = classify(continuous, ModeClassifier.Context(ModulationMode.USB, 14074.0, 300, 2700))
        assertNotEquals(DigitalMode.FT8, second?.mode, "risultato $second")
    }

    @Test
    fun ft4CyclesWinOverTheAdjacentFt8Allocation() {
        val signal = mfsk(33.0, listOf(800.0, 1500.0), 4, 20.833, 0.048, 7.5, 0.5, 4.98)
        val result = classify(signal, ModeClassifier.Context(ModulationMode.USB, 14074.0, 300, 2700))
        assertEquals(DigitalMode.FT4, result?.mode, "risultato $result picchi $lastDebug")
        assertTrue("cicli di 7,5 s" in result!!.detail, result.detail)
    }

    @Test
    fun wsprTransmissionInTheEvenMinuteIsWspr() {
        val signal = mfsk(123.0, listOf(1450.0, 1530.0), 4, 1.4648, 0.6827, 120.0, 1.0, 111.6, amplitude = 0.1)
        val result = classify(signal, ModeClassifier.Context(ModulationMode.USB, 14095.6, 300, 2700))
        assertEquals(DigitalMode.WSPR, result?.mode, "risultato $result picchi $lastDebug")
        assertTrue("cicli di 2 min" in result!!.detail, result.detail)
        assertTrue(result.confidence >= 0.85)
    }

    // ── Voce e rumore ──

    private fun voice(seconds: Double): FloatArray {
        var phase = 0.0
        return FloatArray((seconds * rate).toInt()) { i ->
            val f0 = 140 + 40 * sin(2 * PI * i / (rate * 0.7))
            phase += 2 * PI * f0 / rate
            val syllable = 0.5 + 0.5 * sin(2 * PI * i / (rate * 0.25))
            var v = 0.0
            for (h in 1..15) v += sin(h * phase) / h
            (0.1 * syllable * v).toFloat()
        }
    }

    @Test
    fun voiceOnAnFt8FrequencyIsNotFt8WithoutUtcCycles() {
        val result = classify(mix(voice(33.0), noise(33.0, 0.02)), ModeClassifier.Context(ModulationMode.USB, 14074.0, 300, 2700))
        assertNull(result, "risultato $result picchi $lastDebug")
    }

    @Test
    fun noiseGivesNoSuggestionEvenWithTimingAndTrial() {
        assertNull(classify(noise(33.0, 0.3), ModeClassifier.Context(ModulationMode.USB, 14074.0, 300, 2700), withTrial = true))
        assertNull(classify(noise(33.0, 0.3), usb, withTrial = true))
    }
}
