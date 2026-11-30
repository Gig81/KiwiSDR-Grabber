package com.grabber.model.digital

/** Colonne ordinabili delle tabelle FT8/FT4 e WSPR. */
enum class DecodedSortKey {
    /** Ora di ricezione nell'app (coerente anche a cavallo della mezzanotte UTC). */
    TIME,
    SNR,
    DT,
    /** Frequenza audio (FT8/FT4) o assoluta (WSPR). */
    FREQUENCY,
    DRIFT,
    MESSAGE,
    CALLSIGN,
    LOCATOR
}

/** Ordinamento scelto dall'utente; null nella vista = ordine di arrivo. */
data class DecodedSort(val key: DecodedSortKey, val descending: Boolean = false) {
    /** Clic sull'intestazione: crescente → decrescente → ordine di arrivo (null). */
    fun next(clicked: DecodedSortKey): DecodedSort? = when {
        clicked != key -> DecodedSort(clicked)
        !descending -> copy(descending = true)
        else -> null
    }
}

/**
 * Ordinamento delle tabelle, solo per la vista: tiene le sole righe [Ft8Message] e [WsprSpot]
 * (le righe di stato hanno senso solo nell'ordine di arrivo). L'ordinamento è stabile: a parità di
 * chiave resta l'ordine di arrivo. Le chiavi non applicabili al tipo di riga lo lasciano invariato.
 */
fun List<DecodedItem>.sortedForTable(sort: DecodedSort): List<DecodedItem> {
    val rows = filter { it is Ft8Message || it is WsprSpot }
    val comparator: Comparator<DecodedItem> = when (sort.key) {
        DecodedSortKey.TIME -> compareBy { it.receivedAtMillis }
        DecodedSortKey.SNR -> compareBy {
            when (it) {
                is Ft8Message -> it.snrDb
                is WsprSpot -> it.snrDb.toDouble()
                else -> null
            }
        }
        DecodedSortKey.DT -> compareBy {
            when (it) {
                is Ft8Message -> it.dtSeconds
                is WsprSpot -> it.dtSeconds
                else -> null
            }
        }
        DecodedSortKey.FREQUENCY -> compareBy {
            when (it) {
                is Ft8Message -> it.audioHz.toDouble()
                is WsprSpot -> it.frequencyMhz
                else -> null
            }
        }
        DecodedSortKey.DRIFT -> compareBy { (it as? WsprSpot)?.drift }
        DecodedSortKey.MESSAGE -> compareBy { (it as? Ft8Message)?.message ?: (it as? WsprSpot)?.callsign }
        DecodedSortKey.CALLSIGN -> compareBy { (it as? WsprSpot)?.callsign ?: (it as? Ft8Message)?.callsign }
        DecodedSortKey.LOCATOR -> compareBy { (it as? WsprSpot)?.locator ?: (it as? Ft8Message)?.locator }
    }
    return rows.sortedWith(if (sort.descending) comparator.reversed() else comparator)
}
