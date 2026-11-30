package com.grabber.model.digital

/**
 * Cicli di trasmissione UTC dei modi a slot: FT8 ogni 15 s, FT4 ogni 7,5 s, WSPR ogni 2 minuti
 * (inizio nei minuti pari). Tutti i periodi dividono esattamente il giorno, quindi il conteggio
 * dall'epoch Unix coincide con i confini dei cicli UTC.
 */
object DigitalSlotTiming {
    /** Durata del ciclo in millisecondi, null per i modi senza slot. */
    fun periodMillis(mode: DigitalMode): Long? = when (mode) {
        DigitalMode.FT8 -> 15_000L
        DigitalMode.FT4 -> 7_500L
        DigitalMode.WSPR -> 120_000L
        else -> null
    }

    /** Millisecondi mancanti all'inizio del prossimo ciclo (1..periodo), null per i modi senza slot. */
    fun millisToNextSlot(mode: DigitalMode, nowEpochMillis: Long): Long? {
        val period = periodMillis(mode) ?: return null
        // mod (non rem): risultato non negativo anche prima del 1970.
        return period - nowEpochMillis.mod(period)
    }

    /** Conto alla rovescia arrotondato per eccesso al secondo: "12 s" oppure "1:05" da un minuto in su. */
    fun formatCountdown(millis: Long): String {
        val seconds = (millis.coerceAtLeast(0L) + 999L) / 1000L
        if (seconds < 60) return "$seconds s"
        val minutes = seconds / 60
        val rest = seconds % 60
        return "$minutes:${if (rest < 10) "0" else ""}$rest"
    }
}
