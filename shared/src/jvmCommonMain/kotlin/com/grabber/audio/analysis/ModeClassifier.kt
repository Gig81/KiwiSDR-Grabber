package com.grabber.audio.analysis

import com.grabber.decoder.LocalDecoderFactory
import com.grabber.model.ModulationMode
import com.grabber.model.digital.DigitalMode
import com.grabber.model.digital.DigitalModeCatalog
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * Modo suggerito dal riconoscimento automatico. [mode] è null per i segnali riconosciuti ma senza
 * decoder (es. PSK31): in quel caso c'è solo l'etichetta.
 */
data class ModeSuggestion(
    val mode: DigitalMode?,
    val label: String,
    val confidence: Double,
    /** Motivi e note (es. "frequenza FT8 · cicli di 15 s", "confermato dal decoder in prova"). */
    val detail: String = "",
    /** Shift FSK stimato, per impostare il decoder RTTY. */
    val fskShiftHz: Int? = null,
    /** Centro audio stimato del segnale. */
    val audioCenterHz: Double? = null,
    /** Vero se per riconoscere meglio serve una banda passante più larga (es. in CW). */
    val widenPassband: Boolean = false,
    /** Velocità FSK stimata (45,45, 50, 75 o 100 baud), null se non misurata. */
    val fskBaud: Double? = null,
    /** Inversione mark/space trovata dal decoder in prova (true = mark sul tono basso), null se ignota. */
    val fskInverted: Boolean? = null,
    /** Esito della prova con il decoder locale, null se non eseguita. */
    val trial: TrialVerdict? = null,
    /** Parametri stimati da mostrare accanto al modo (es. "450 Hz / 50 baud"). */
    val parameters: String = ""
) {
    val percent: Int get() = (confidence * 100).roundToInt()

    /** Modo e parametri, es. "RTTY 450 Hz / 50 baud". */
    val headline: String get() = if (parameters.isBlank()) label else "$label $parameters"
}

/**
 * Riconoscimento euristico del modo (vedi ARCHITECTURE.md §4.6.1), senza apprendimento automatico: spettro medio e
 * picchi, coppie di toni FSK con velocità di simbolo, prova con il decoder locale, inviluppo on/off di
 * un tono (CW), occupazione di banda (FAX, voce), intestazione VIS (SSTV), sincronismo con i cicli UTC
 * e larghezza dei segnali (FT8/FT4/WSPR) e contesto di frequenza dal catalogo. La fonia è esclusa da
 * queste regole strutturali, non dal VAD dello squelch ([com.grabber.audio.vad.HfSpectralVad]): sui segnali
 * sintetici il VAD segnava come voce il 78–100 % dei blocchi RTTY, NAVTEX e SSTV (l'autocorrelazione di un
 * tono stazionario sembra un passo vocale), quindi come filtro escluderebbe proprio i modi digitali.
 * Il risultato cambia solo se lo stesso candidato vince per due finestre consecutive (isteresi); la VIS,
 * che è un evento puntuale, vale subito.
 *
 * [clock] dà l'ora UTC in millisecondi dell'ultimo campione ricevuto (iniettabile nei test);
 * [trialFactory] abilita la conferma con il decoder in prova (null = nessuna prova).
 */
class ModeClassifier(
    private val windowSeconds: Double = 3.0,
    private val clock: () -> Long = System::currentTimeMillis,
    trialFactory: LocalDecoderFactory? = null
) {
    private val analyzer = AudioSpectrumAnalyzer(size = 4096, smoothing = 0.15)
    // Risoluzione di 1,46 Hz a 12 kHz, per la larghezza dei segnali FT8/FT4/WSPR.
    private val fineAnalyzer = AudioSpectrumAnalyzer(size = 8192, smoothing = 0.05)
    private val slotSync = SlotSyncAnalyzer()
    private val visDetector = SstvVisDetector()
    private val trial = trialFactory?.let { DecoderTrial(it) }
    private var sampleRate = 12000
    private var samplesInWindow = 0
    private var context = Context(ModulationMode.USB, 0.0, 300, 2700)

    // Inviluppo a blocchi di 10 ms del tono più forte (per il CW).
    private var envelopeFrequency = 0.0
    private val envelope = ArrayList<Double>()
    private var goertzelS1 = 0.0
    private var goertzelS2 = 0.0
    private var goertzelCount = 0

    // Ultimi secondi di audio, per la stima del baud e la prova del decoder.
    private var history = FloatArray(0)
    private var historyPos = 0
    private var historyFilled = 0

    // Ora del push corrente, per datare i blocchi FFT.
    private var pushClockMs = 0L
    private var pushCount = 0
    private var tonalityScratch = DoubleArray(0)

    // SSTV: suggerimento mantenuto per un po' dopo una VIS (l'immagine somiglia a un FAX).
    private var sstv: ModeSuggestion? = null
    private var sstvHoldSamples = 0L

    private var candidate: ModeSuggestion? = null
    private var candidateWins = 0
    private var misses = 0

    var suggestion: ModeSuggestion? = null
        private set

    /** Picchi dell'ultima finestra, per diagnostica e test. */
    internal var debugInfo: String = ""
        private set

    /** Sintonia corrente: modo, frequenza mostrata e banda passante (Hz audio). */
    data class Context(val modulation: ModulationMode, val frequencyKhz: Double, val lowHz: Int, val highHz: Int)

    init {
        analyzer.blockListener = ::onSpectrumBlock
        resetHistory()
    }

    fun setContext(newContext: Context) {
        if (newContext != context) {
            context = newContext
            reset()
        }
    }

    fun reset() {
        analyzer.reset()
        fineAnalyzer.reset()
        slotSync.reset()
        visDetector.reset()
        resetHistory()
        samplesInWindow = 0
        envelope.clear()
        sstv = null
        sstvHoldSamples = 0
        candidate = null
        candidateWins = 0
        misses = 0
        suggestion = null
    }

    private fun resetHistory() {
        val size = (HISTORY_SECONDS * sampleRate).toInt()
        if (history.size != size) history = FloatArray(size)
        historyPos = 0
        historyFilled = 0
    }

    /** Elabora campioni audio; restituisce true quando il suggerimento è cambiato (fine finestra o VIS). */
    fun process(samples: FloatArray, count: Int, rate: Int): Boolean {
        if (rate != sampleRate) {
            sampleRate = rate
            reset()
        }
        pushClockMs = clock()
        pushCount = count
        analyzer.push(samples, count, rate)
        fineAnalyzer.push(samples, count, rate)
        trackEnvelope(samples, count)
        appendHistory(samples, count)
        val visChanged = trackVis(samples, count)
        samplesInWindow += count
        if (samplesInWindow < windowSeconds * sampleRate) return visChanged
        samplesInWindow = 0
        val result = evaluate()
        envelope.clear()
        return applyHysteresis(result) || visChanged
    }

    private fun applyHysteresis(result: ModeSuggestion?): Boolean {
        val previous = suggestion
        if (result == null) {
            if (++misses >= 2) suggestion = null
            candidate = null
            candidateWins = 0
        } else {
            misses = 0
            if (candidate?.label == result.label) candidateWins++ else {
                candidate = result
                candidateWins = 1
            }
            if (candidateWins >= 2 || suggestion?.label == result.label) suggestion = result
        }
        return previous != suggestion
    }

    private fun appendHistory(samples: FloatArray, count: Int) {
        val size = history.size
        for (i in 0 until count) {
            history[historyPos] = samples[i]
            historyPos = (historyPos + 1) % size
        }
        historyFilled = minOf(size, historyFilled + count)
    }

    /** Ultimi [seconds] secondi di audio in ordine cronologico. */
    private fun recentAudio(seconds: Double): FloatArray {
        val n = minOf(historyFilled, (seconds * sampleRate).toInt())
        val out = FloatArray(n)
        val start = (historyPos - n + history.size) % history.size
        for (i in 0 until n) out[i] = history[(start + i) % history.size]
        return out
    }

    private fun trackVis(samples: FloatArray, count: Int): Boolean {
        if (sstvHoldSamples > 0) {
            sstvHoldSamples -= count
            if (sstvHoldSamples <= 0) sstv = null
        }
        val vis = visDetector.process(samples, count, sampleRate) ?: return false
        val name = vis.modeName
        val result = ModeSuggestion(
            mode = DigitalMode.SSTV,
            label = DigitalMode.SSTV.displayName,
            confidence = VIS_CONFIDENCE,
            detail = "intestazione VIS ${vis.code}",
            parameters = name ?: "VIS ${vis.code}"
        )
        sstv = result
        sstvHoldSamples = (SSTV_HOLD_SECONDS * sampleRate).toLong()
        val previous = suggestion
        suggestion = result
        candidate = result
        candidateWins = 2
        misses = 0
        return previous != suggestion
    }

    /** Blocco FFT appena calcolato: tonalità nella banda passante, datata con l'ora UTC. */
    private fun onSpectrumBlock(power: DoubleArray, endIndex: Int) {
        val (first, last) = bandBins(analyzer.binHz, power.size) ?: return
        if (tonalityScratch.size < power.size) tonalityScratch = DoubleArray(power.size)
        val tonality = SlotSyncAnalyzer.tonality(power, first, last, tonalityScratch)
        val time = pushClockMs - (pushCount - endIndex) * 1000L / sampleRate
        slotSync.add(time, tonality)
    }

    private fun bandBins(binHz: Double, bins: Int): Pair<Int, Int>? {
        val low = minOf(abs(context.lowHz), abs(context.highHz)).coerceAtLeast(50)
        val high = maxOf(abs(context.lowHz), abs(context.highHz)).coerceAtMost((sampleRate / 2) - 50)
        val first = (low / binHz).toInt().coerceAtLeast(1)
        val last = (high / binHz).toInt().coerceAtMost(bins - 2)
        return if (last - first < 8) null else first to last
    }

    private fun trackEnvelope(samples: FloatArray, count: Int) {
        if (envelopeFrequency <= 0.0) return
        val block = sampleRate / 100
        val coefficient = 2 * cos(2 * PI * envelopeFrequency / sampleRate)
        for (i in 0 until count) {
            val s0 = samples[i] + coefficient * goertzelS1 - goertzelS2
            goertzelS2 = goertzelS1
            goertzelS1 = s0
            if (++goertzelCount >= block) {
                envelope += goertzelS1 * goertzelS1 + goertzelS2 * goertzelS2 - coefficient * goertzelS1 * goertzelS2
                goertzelS1 = 0.0
                goertzelS2 = 0.0
                goertzelCount = 0
            }
        }
    }

    /** Valutazione di una finestra: restituisce il candidato migliore o null (rumore, voce, nulla di noto). */
    internal fun evaluate(): ModeSuggestion? {
        val power = analyzer.power()
        val binHz = analyzer.binHz
        val (first, last) = bandBins(binHz, power.size) ?: return null
        val band = power.copyOfRange(first, last + 1)
        // Rumore: 20° percentile (in bande strette il segnale occupa gran parte dei bin, la mediana lo sovrastima).
        val noise = band.sortedArray()[band.size / 5].coerceAtLeast(1e-20)
        val total = band.sum()
        val peaks = findPeaks(power, first, last, noise, binHz)
        val strongest = peaks.maxByOrNull { it.snrDb }
        debugInfo = peaks.joinToString { "${it.frequencyHz.roundToInt()}Hz/${it.snrDb.roundToInt()}dB/w${it.widthHz.roundToInt()}" }
        envelopeFrequency = strongest?.frequencyHz ?: 0.0

        // SSTV: dopo una VIS l'immagine (1500–2300 Hz) non va scambiata per un FAX.
        sstv?.let { return it }

        val frequencyHint = frequencyContext(context.frequencyKhz)

        // FT8/FT4/WSPR: frequenza, sincronismo UTC e larghezza dei segnali (prima delle coppie FSK).
        weakModeSuggestion(frequencyHint, peaks)?.let { return it }

        // NAVTEX / RTTY / DSC: due toni dominanti a uno shift noto.
        fskPair(peaks)?.let { (center, shift) ->
            val around = maxOf(30.0, shift * 0.25)
            val pairShare = (shareBetween(power, binHz, center - shift / 2 - around, center - shift / 2 + around) +
                shareBetween(power, binHz, center + shift / 2 - around, center + shift / 2 + around)) / total
            if (pairShare < MIN_FSK_SHARE) return@let
            return fskSuggestion(center, shift, 0.55 + pairShare.coerceIn(0.0, 0.5), frequencyHint)
        }

        // CW: un tono stretto dominante che si accende e si spegne.
        val toneShare = strongest?.let { shareBetween(power, binHz, it.frequencyHz - 50, it.frequencyHz + 50) / total } ?: 0.0
        if (strongest != null && strongest.snrDb > 12 && strongest.widthHz < 120 && toneShare > MIN_CW_SHARE) {
            val keying = keyingRate()
            if (keying != null && keying in 1.0..40.0) {
                val confidence = (0.6 + strongest.power / total * 0.6).coerceAtMost(0.95)
                return ModeSuggestion(DigitalMode.CW, "CW", confidence, "tono ${strongest.frequencyHz.roundToInt()} Hz", audioCenterHz = strongest.frequencyHz)
            }
        }

        // FAX: energia concentrata tra 1500 e 2300 Hz (in USB a frequenza pubblicata − 1,9 kHz).
        val faxShare = shareBetween(power, binHz, 1450.0, 2350.0) / total
        val voiceShare = shareBetween(power, binHz, 300.0, 1400.0) / total
        if (context.modulation == ModulationMode.USB && faxShare > 0.75 && voiceShare < 0.15 && 10 * log10(total / band.size / noise) > 3) {
            val confidence = (0.6 + (faxShare - 0.75) + if (frequencyHint == DigitalMode.FAX) 0.2 else 0.0).coerceAtMost(0.95)
            return ModeSuggestion(DigitalMode.FAX, "Fax meteo", confidence, "energia 1500–2300 Hz")
        }

        // Portante singola stabile e stretta: PSK31 se larga ~30–80 Hz, altrimenti nessun suggerimento.
        if (strongest != null && strongest.snrDb > 15 && strongest.widthHz in 25.0..90.0 && peaks.size <= 2) {
            val keying = keyingRate()
            if (keying == null || keying < 1.0) {
                return ModeSuggestion(null, "PSK31 (nessun decoder)", 0.5, "portante modulata ~${strongest.widthHz.roundToInt()} Hz")
            }
        }

        return null
    }

    /**
     * Coppia FSK: velocità di simbolo (che separa RTTY da NAVTEX/DSC a 100 baud), contesto di frequenza
     * e, se abilitata, prova con il decoder locale.
     */
    private fun fskSuggestion(center: Double, shift: Double, baseConfidence: Double, hint: DigitalMode?): ModeSuggestion? {
        var confidence = baseConfidence
        val notes = ArrayList<String>()
        val audio = recentAudio(DecoderTrial.SECONDS)
        val baud = if (audio.size >= sampleRate * MIN_BAUD_SECONDS) {
            FskBaudEstimator.estimate(audio, sampleRate, center, shift)?.baud
        } else null
        // A 100 baud i massimi dello spettro cadono ai bordi esterni dei toni: 170 Hz può sembrare 200.
        val sitorShift = abs(shift - DigitalModeCatalog.SITOR_SHIFT_HZ) < 20 || (abs(shift - 200) < 20 && baud == SITOR_BAUD)
        val sitorLike = sitorShift && (baud == null || baud == SITOR_BAUD)
        var mode = when {
            hint == DigitalMode.NAVTEX && sitorLike -> DigitalMode.NAVTEX.also { confidence += 0.15 }
            hint == DigitalMode.DSC && sitorLike -> DigitalMode.DSC.also { confidence += 0.15 }
            // 100 baud a 170 Hz senza frequenza nota: SITOR-B (NAVTEX) o DSC, da confermare con la prova.
            sitorShift && baud == SITOR_BAUD -> DigitalMode.NAVTEX
            else -> DigitalMode.RTTY
        }
        if ((hint == DigitalMode.NAVTEX || hint == DigitalMode.DSC) && mode == DigitalMode.RTTY && baud != null) {
            notes += "velocità diversa da ${hint.displayName}"
        }
        if (baud != null) confidence += 0.05

        var verdict: TrialVerdict? = null
        var inverted: Boolean? = null
        if (trial != null && audio.size >= sampleRate * MIN_TRIAL_SECONDS) {
            when (mode) {
                DigitalMode.RTTY -> if (baud != null) {
                    val result = trial.rtty(audio, sampleRate, center, shift.roundToInt(), baud)
                    verdict = result.verdict
                    inverted = result.inverted
                }
                // NAVTEX e DSC hanno il centro audio fisso a 500 Hz (modo CW).
                else -> if (abs(center - SITOR_CENTER_HZ) <= SITOR_CENTER_TOLERANCE_HZ) {
                    verdict = if (mode == DigitalMode.DSC) trial.dsc(audio, sampleRate).verdict else trial.navtex(audio, sampleRate).verdict
                    if (verdict != TrialVerdict.CONFIRMED && mode == DigitalMode.NAVTEX && hint != DigitalMode.NAVTEX &&
                        trial.dsc(audio, sampleRate).verdict == TrialVerdict.CONFIRMED
                    ) {
                        mode = DigitalMode.DSC
                        verdict = TrialVerdict.CONFIRMED
                    }
                } else {
                    notes += "centro audio lontano da $SITOR_CENTER_HZ Hz"
                }
            }
            when (verdict) {
                TrialVerdict.CONFIRMED -> confidence += TRIAL_BONUS
                TrialVerdict.REJECTED -> confidence -= TRIAL_PENALTY
                else -> Unit
            }
            verdict?.takeIf { it != TrialVerdict.INCONCLUSIVE }?.let { notes += it.label }
        }
        if (inverted == true) notes.add(0, "invertito")
        if (confidence < MIN_CONFIDENCE) return null
        val shiftHz = if (mode == DigitalMode.RTTY) shift.roundToInt() else DigitalModeCatalog.SITOR_SHIFT_HZ
        return ModeSuggestion(
            mode = mode,
            label = mode.displayName,
            confidence = confidence.coerceAtMost(0.98),
            detail = notes.joinToString(" · "),
            fskShiftHz = shiftHz,
            audioCenterHz = center,
            fskBaud = baud,
            fskInverted = inverted,
            trial = verdict,
            parameters = if (baud != null) "$shiftHz Hz / ${formatBaud(baud)} baud" else "shift $shiftHz Hz"
        )
    }

    /**
     * FT8/FT4/WSPR: punteggio da frequenza (allocazioni note), sincronismo con i cicli UTC e larghezza
     * dei segnali. La sola frequenza basta per un suggerimento al 60 %; il sincronismo lo porta oltre
     * l'85 % o lo fa decadere se i segnali sono continui. Senza frequenza nota servono sia il
     * sincronismo sia la larghezza tipica.
     */
    private fun weakModeSuggestion(hint: DigitalMode?, peaks: List<Peak>): ModeSuggestion? {
        val structure = toneStructure()
        val alignments = WEAK_MODES.associateWith { slotSync.alignment(it) }
        debugInfo += " sincronismo $alignments struttura $structure"
        var best: ModeSuggestion? = null
        for (mode in WEAK_MODES) {
            val notes = ArrayList<String>()
            val adjacent = mode != DigitalMode.WSPR && (hint == DigitalMode.FT8 || hint == DigitalMode.FT4)
            var score = when {
                hint == mode -> 0.6.also { notes += "frequenza ${mode.displayName}" }
                adjacent -> 0.45
                else -> 0.3
            }
            val alignment = alignments[mode]
            // Un segnale FT4 sembra allineato anche ai cicli FT8 (le pause FT8 sono pause anche per FT4), non il contrario.
            val aligned = alignment?.aligned == true && !(mode == DigitalMode.FT8 && alignments[DigitalMode.FT4]?.aligned == true)
            if (aligned) {
                score += 0.25
                notes += "cicli di ${SLOT_LABELS.getValue(mode)}"
            } else if (alignment?.aligned == false) {
                score -= 0.3
                notes += "nessun sincronismo con i cicli UTC"
            }
            val shaped = structure.matches(mode)
            if (shaped) {
                score += 0.1
                notes += SHAPE_LABELS.getValue(mode)
            }
            val eligible = when {
                hint == mode || adjacent -> peaks.size >= 2 || shaped || aligned
                else -> aligned && shaped
            }
            if (!eligible || score < MIN_CONFIDENCE) continue
            if (best == null || score > best.confidence) {
                best = ModeSuggestion(mode, mode.displayName, score.coerceAtMost(0.95), notes.joinToString(" · "))
            }
        }
        return best
    }

    /** Numero di segnali con la larghezza tipica di ciascun modo, nello spettro fine. */
    private data class ToneStructure(val ft8: Int, val ft4: Int, val wspr: Int) {
        fun matches(mode: DigitalMode) = when (mode) {
            DigitalMode.FT8 -> ft8 > 0
            DigitalMode.FT4 -> ft4 > 0
            DigitalMode.WSPR -> wspr > 0
            else -> false
        }
    }

    /**
     * Regioni contigue dello spettro fine (1,46 Hz) oltre 6 dB sul rumore: FT8 (8 toni a 6,25 Hz) occupa
     * un "altopiano" di ~50 Hz, FT4 (4 toni a 20,8 Hz) ~80 Hz, WSPR (4 toni a 1,46 Hz) ~6 Hz.
     */
    private fun toneStructure(): ToneStructure {
        if (fineAnalyzer.blocks < 4) return ToneStructure(0, 0, 0)
        val power = fineAnalyzer.power()
        val binHz = fineAnalyzer.binHz
        val (first, last) = bandBins(binHz, power.size) ?: return ToneStructure(0, 0, 0)
        val noise = power.copyOfRange(first, last + 1).sortedArray()[(last - first + 1) / 5].coerceAtLeast(1e-20)
        val threshold = noise * 4
        var ft8 = 0
        var ft4 = 0
        var wspr = 0
        var k = first
        while (k <= last) {
            if (power[k] <= threshold) { k++; continue }
            val start = k
            var end = k
            var gap = 0
            var sum = 0.0
            var max = 0.0
            while (k <= last && gap <= MAX_REGION_GAP_BINS) {
                if (power[k] > threshold) {
                    end = k
                    gap = 0
                } else gap++
                k++
            }
            for (j in start..end) {
                sum += power[j]
                max = maxOf(max, power[j])
            }
            val width = (end - start + 1) * binHz
            val flat = max <= 4 * sum / (end - start + 1)
            when {
                flat && width in 35.0..65.0 -> ft8++
                flat && width > 65.0 && width <= 110.0 -> ft4++
                width in 4.5..12.0 -> wspr++
            }
        }
        return ToneStructure(ft8, ft4, wspr)
    }

    internal data class Peak(val frequencyHz: Double, val snrDb: Double, val widthHz: Double, val power: Double)

    private fun findPeaks(power: DoubleArray, first: Int, last: Int, noise: Double, binHz: Double): List<Peak> {
        val peaks = ArrayList<Peak>()
        for (k in first..last) {
            val p = power[k]
            if (p <= power[k - 1] || p < power[k + 1]) continue
            val snr = 10 * log10(p / noise)
            if (snr < PEAK_MIN_SNR_DB) continue
            var left = k
            while (left > first && power[left] > p / 4) left--
            var right = k
            while (right < last && power[right] > p / 4) right++
            val width = (right - left) * binHz
            var energy = 0.0
            for (j in left..right) energy += power[j]
            peaks += Peak(k * binHz, snr, width, energy)
        }
        // Solo i picchi principali: un picco entro [CLUSTER_HZ] da uno più forte è un lobo dello stesso segnale.
        val kept = ArrayList<Peak>()
        for (peak in peaks.sortedByDescending { it.snrDb }) {
            if (kept.none { abs(it.frequencyHz - peak.frequencyHz) < CLUSTER_HZ }) kept += peak
            if (kept.size == 12) break
        }
        return kept
    }

    /** Coppia di toni con uno shift tipico e livelli simili: restituisce centro e shift. */
    private fun fskPair(peaks: List<Peak>): Pair<Double, Double>? {
        val strong = peaks.filter { it.snrDb > 12 }
        var best: Pair<Double, Double>? = null
        var bestScore = 0.0
        for (i in strong.indices) for (j in i + 1 until strong.size) {
            val a = strong[i]
            val b = strong[j]
            val shift = abs(a.frequencyHz - b.frequencyHz)
            val nominal = FSK_SHIFTS.filter { abs(it - shift) <= maxOf(12.0, it * 0.05) }.minByOrNull { abs(it - shift) } ?: continue
            if (abs(a.snrDb - b.snrDb) > 8) continue
            val score = minOf(a.snrDb, b.snrDb)
            if (score > bestScore) {
                bestScore = score
                best = (a.frequencyHz + b.frequencyHz) / 2 to nominal
            }
        }
        val (center, shift) = best ?: return null
        // La coppia deve dominare: nessun altro picco paragonabile fuori dallo spazio tra i due toni (esclude
        // armoniche della voce e bande affollate). I picchi tra i toni sono dello stesso segnale: a 100 baud lo
        // spettro di ciascun tono è largo e i massimi locali cadono anche ai bordi interni.
        val tones = listOf(center - shift / 2, center + shift / 2)
        val span = (center - shift / 2 - 25)..(center + shift / 2 + 25)
        val pairSnr = strong.filter { p -> tones.any { abs(p.frequencyHz - it) < 25 } }.minOfOrNull { it.snrDb } ?: return null
        val rivals = strong.count { p -> p.frequencyHz !in span && p.snrDb > pairSnr - 6 }
        return if (rivals == 0) best else null
    }

    /** Transizioni on/off al secondo dell'inviluppo del tono più forte, null se non c'è un inviluppo utile. */
    private fun keyingRate(): Double? {
        if (envelope.size < 50) return null
        val sorted = envelope.sorted()
        val lowLevel = sorted[sorted.size / 10]
        val highLevel = sorted[sorted.size * 9 / 10]
        if (highLevel < lowLevel * 8) return 0.0 // inviluppo costante: portante, non CW
        val threshold = kotlin.math.sqrt(lowLevel * highLevel)
        var transitions = 0
        var on = envelope[0] > threshold
        for (v in envelope) {
            val now = v > threshold
            if (now != on) {
                transitions++
                on = now
            }
        }
        return transitions / (envelope.size / 100.0)
    }

    private fun shareBetween(power: DoubleArray, binHz: Double, lowHz: Double, highHz: Double): Double {
        val a = (lowHz / binHz).toInt().coerceIn(0, power.size - 1)
        val b = (highHz / binHz).toInt().coerceIn(0, power.size - 1)
        var sum = 0.0
        for (k in a..b) sum += power[k]
        return sum
    }

    companion object {
        private const val PEAK_MIN_SNR_DB = 8.0
        private val FSK_SHIFTS = listOf(170.0, 200.0, 425.0, 450.0, 850.0)
        private const val MIN_FSK_SHARE = 0.35
        private const val MIN_CW_SHARE = 0.4
        private const val CLUSTER_HZ = 40.0
        private const val MIN_CONFIDENCE = 0.5

        private const val HISTORY_SECONDS = 8.0
        private const val MIN_BAUD_SECONDS = 3.0
        private const val MIN_TRIAL_SECONDS = 5.0
        private const val TRIAL_BONUS = 0.2
        private const val TRIAL_PENALTY = 0.35
        private const val SITOR_BAUD = DigitalModeCatalog.SITOR_BAUD
        private const val SITOR_CENTER_HZ = DigitalModeCatalog.SITOR_CENTER_HZ
        private const val SITOR_CENTER_TOLERANCE_HZ = 60

        private const val VIS_CONFIDENCE = 0.95
        private const val SSTV_HOLD_SECONDS = 120.0

        private const val MAX_REGION_GAP_BINS = 3

        private val WEAK_MODES = listOf(DigitalMode.FT8, DigitalMode.FT4, DigitalMode.WSPR)
        private val SLOT_LABELS = mapOf(DigitalMode.FT8 to "15 s", DigitalMode.FT4 to "7,5 s", DigitalMode.WSPR to "2 min")
        private val SHAPE_LABELS = mapOf(
            DigitalMode.FT8 to "segnali larghi ~50 Hz (8 toni)",
            DigitalMode.FT4 to "segnali larghi ~80 Hz (4 toni)",
            DigitalMode.WSPR to "segnali stretti ~6 Hz"
        )

        /** Velocità in formato italiano: 45,45 o 50. */
        fun formatBaud(baud: Double): String =
            if (baud == baud.toLong().toDouble()) baud.toLong().toString() else baud.toString().replace('.', ',')

        /** Modo suggerito dalla sola frequenza (allocazioni note), null se nessuna. */
        fun frequencyContext(frequencyKhz: Double): DigitalMode? {
            fun near(target: Double, tolerance: Double) = abs(frequencyKhz - target) <= tolerance
            return when {
                listOf(518.0, 490.0, 4209.5).any { near(it, 0.3) } -> DigitalMode.NAVTEX
                listOf(2187.5, 4207.5, 6312.0, 8414.5, 12577.0, 16804.5).any { near(it, 0.3) } -> DigitalMode.DSC
                listOf(1840.0, 3573.0, 5357.0, 7074.0, 10136.0, 14074.0, 18100.0, 21074.0, 24915.0, 28074.0).any { near(it, 3.0) } -> DigitalMode.FT8
                listOf(3575.5, 7047.5, 10140.0, 14080.0, 18104.0, 21140.0, 24919.0, 28180.0).any { near(it, 3.0) } -> DigitalMode.FT4
                listOf(474.2, 1836.6, 3568.6, 3592.6, 5287.2, 7038.6, 10138.7, 14095.6, 18104.6, 21094.6, 24924.6, 28124.6).any { near(it, 1.0) } -> DigitalMode.WSPR
                listOf(3855.0, 7880.0, 13882.5, 2618.5, 4610.0, 8040.0, 11086.5, 6340.5, 9110.0, 8105.0).any { near(it, 2.5) } -> DigitalMode.FAX
                else -> null
            }
        }
    }
}
