package com.grabber.audio.analysis

import com.grabber.decoder.DecoderSink
import com.grabber.decoder.LocalDecoderFactory
import com.grabber.model.digital.DecodedItem
import com.grabber.model.digital.DecoderMetrics
import com.grabber.model.digital.DigitalMode
import com.grabber.model.digital.DigitalModeParams
import com.grabber.model.digital.FskFraming
import com.grabber.model.digital.FskParams
import com.grabber.model.digital.FskPreset

/** Esito della prova con il decoder locale. */
enum class TrialVerdict(val label: String) {
    CONFIRMED("confermato dal decoder in prova"),
    REJECTED("il decoder in prova non trova testo valido"),
    INCONCLUSIVE("prova del decoder non conclusiva")
}

/**
 * "Conferma con il decoder in prova": un decoder locale nuovo, separato da quello reale
 * (nessuno slot occupato, nessuna uscita mostrata), elabora gli ultimi secondi di audio dell'analisi.
 * Caratteri con pochi errori di formato confermano il modo, caratteri casuali lo smentiscono.
 *
 * - RTTY: errori di framing (start/stop) riportati dal decoder; si provano le due polarità e si tiene
 *   la migliore, che dà anche l'inversione mark/space.
 * - NAVTEX: aggancio del sincronismo SITOR-B e percentuale di caratteri errati.
 * - DSC: chiamate complete decodificate (sono raffiche brevi: senza chiamata la prova resta incerta).
 */
class DecoderTrial(private val factory: LocalDecoderFactory) {
    data class Result(val verdict: TrialVerdict, val inverted: Boolean? = null, val errorPercent: Int? = null, val chars: Int = 0)

    fun rtty(samples: FloatArray, sampleRate: Int, centerHz: Double, shiftHz: Int, baud: Double): Result {
        val base = FskParams(FskPreset.CUSTOM, shiftHz, baud, false, FskFraming.STOP_1_5, centerHz.toInt())
        val runs = listOf(false, true).map { inverted ->
            val sink = run(DigitalMode.RTTY, DigitalModeParams(rtty = base.copy(inverted = inverted)), samples, sampleRate)
            inverted to sink
        }
        val (inverted, best) = runs.minBy { (_, sink) -> sink.medianError() ?: 101 }
        val error = best.medianError()
        val chars = best.text.count { !it.isWhitespace() }
        val verdict = when {
            chars < MIN_CHARS || error == null -> TrialVerdict.INCONCLUSIVE
            error <= RTTY_CONFIRM_ERRORS -> TrialVerdict.CONFIRMED
            error >= RTTY_REJECT_ERRORS -> TrialVerdict.REJECTED
            else -> TrialVerdict.INCONCLUSIVE
        }
        return Result(verdict, inverted.takeIf { verdict == TrialVerdict.CONFIRMED }, error, chars)
    }

    fun navtex(samples: FloatArray, sampleRate: Int): Result {
        val sink = run(DigitalMode.NAVTEX, DigitalModeParams(), samples, sampleRate)
        val reports = sink.reports
        val synced = reports.count { it.synchronized == true }
        val error = reports.lastOrNull { it.errorPercent != null }?.errorPercent
        val verdict = when {
            sink.items.isNotEmpty() -> TrialVerdict.CONFIRMED
            synced >= 2 && (error == null || error <= NAVTEX_CONFIRM_ERRORS) -> TrialVerdict.CONFIRMED
            reports.size >= MIN_REPORTS && synced == 0 -> TrialVerdict.REJECTED
            else -> TrialVerdict.INCONCLUSIVE
        }
        return Result(verdict, errorPercent = error)
    }

    fun dsc(samples: FloatArray, sampleRate: Int): Result {
        val sink = run(DigitalMode.DSC, DigitalModeParams(), samples, sampleRate)
        return Result(if (sink.items.isNotEmpty()) TrialVerdict.CONFIRMED else TrialVerdict.INCONCLUSIVE)
    }

    private fun run(mode: DigitalMode, params: DigitalModeParams, samples: FloatArray, sampleRate: Int): TrialSink {
        val sink = TrialSink()
        val decoder = factory.create(mode, params) ?: return sink
        val chunk = FloatArray(CHUNK)
        var i = 0
        while (i < samples.size) {
            val n = minOf(CHUNK, samples.size - i)
            samples.copyInto(chunk, 0, i, i + n)
            decoder.process(chunk, n, sampleRate, sink)
            i += n
        }
        return sink
    }

    /** Raccoglie le uscite della prova senza mostrarle. */
    private class TrialSink : DecoderSink {
        val text = StringBuilder()
        val items = ArrayList<DecodedItem>()
        val reports = ArrayList<DecoderMetrics>()
        private var metrics = DecoderMetrics()

        fun medianError(): Int? {
            val errors = reports.mapNotNull { it.errorPercent }.sorted()
            return if (errors.isEmpty()) null else errors[errors.size / 2]
        }

        override fun add(item: DecodedItem) { items += item }
        override fun appendText(text: String) { if (this.text.length < MAX_TEXT) this.text.append(text) }
        override fun status(text: String) = Unit
        override fun skimmer(audioHz: Int, frequencyKhz: Double, wpm: Int, char: Char) = Unit
        override fun metrics(update: (DecoderMetrics) -> DecoderMetrics) {
            metrics = update(metrics)
            reports += metrics
        }
        override fun newImage(width: Int, title: String) = Unit
        override fun imageRow(pixels: IntArray) = Unit
        override fun imageCompleted() = Unit
    }

    companion object {
        /** Secondi di audio provati. */
        const val SECONDS = 8.0
        private const val CHUNK = 1024
        private const val MAX_TEXT = 4096
        private const val MIN_CHARS = 12
        private const val MIN_REPORTS = 8
        private const val RTTY_CONFIRM_ERRORS = 20
        private const val RTTY_REJECT_ERRORS = 40
        private const val NAVTEX_CONFIRM_ERRORS = 30
    }
}
