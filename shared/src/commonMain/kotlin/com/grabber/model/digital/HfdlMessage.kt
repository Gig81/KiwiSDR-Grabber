package com.grabber.model.digital

import com.grabber.kiwi.KiwiProtocol.formatDecimal

/** Verso del messaggio HFDL: da stazione di terra ad aereo (uplink) o viceversa (downlink). */
enum class HfdlDirection(val label: String) {
    UPLINK("Uplink"),
    DOWNLINK("Downlink")
}

/**
 * Messaggio HFDL completo, come lo stampa dumphfdl sul server: riga d'intestazione tra parentesi
 * quadre (`[data ora] [frequenza kHz] [offset Hz] [livelli dBFS] [SNR dB] [bps] [S/D]`), riga
 * `Uplink …:`/`Downlink …:` e campi indentati `Nome: valore`.
 */
data class HfdlMessage(
    override val receivedAtMillis: Long,
    val direction: HfdlDirection?,
    /** Tipo di trama dopo il verso (es. "SPDU", "LPDU"). */
    val frameType: String?,
    val frequencyKhz: Double?,
    val snrDb: Double?,
    /** Stazione di terra (sorgente negli uplink, destinazione nei downlink). */
    val groundStation: String?,
    /** Aereo (sorgente nei downlink, destinazione negli uplink), come identificativo di collegamento. */
    val aircraft: String?,
    val flightId: String?,
    /** Posizione dell'aereo in gradi decimali, se presente e valida. */
    val latitude: Double?,
    val longitude: Double?,
    /** Primo campo `Type:` (es. "Unnumbered data"); "Squitter" per gli squitter delle stazioni. */
    val messageType: String?,
    /** Righe del messaggio senza spazi finali, inclusa l'intestazione. */
    val lines: List<String>
) : DecodedItem {
    val hasPosition: Boolean get() = latitude != null && longitude != null

    /** Riepilogo su una riga per l'elenco: verso, tipo, volo, posizione, stazione, SNR. */
    val summary: String
        get() = listOfNotNull(
            listOfNotNull(direction?.label, frameType).joinToString(" ").ifBlank { null },
            messageType,
            flightId?.let { "Volo $it" },
            positionText,
            groundStation?.let { "GS $it" },
            frequencyKhz?.let { "${formatDecimal(it, 1)} kHz" },
            snrDb?.let { "SNR ${formatDecimal(it, 1)} dB" }
        ).joinToString(" · ")

    /** Posizione come testo, es. "52,8961° N 9,9432° O" (null se assente). */
    val positionText: String?
        get() {
            val lat = latitude ?: return null
            val lon = longitude ?: return null
            return HfdlParser.formatPosition(lat, lon, decimals = 4)
        }

    override val plainText: String get() = lines.joinToString(" | ") { it.trim() }
}

/** Interpretazione difensiva del testo dumphfdl inoltrato dall'estensione HFDL (`EXT chars=`). */
object HfdlParser {
    // Data e ora facoltative: basta una riga che inizia con "[" e contiene "[… kHz]".
    private val header = Regex("""^\s*\[(?:[^\]]*]\s*\[)?\s*([0-9]+(?:\.[0-9]+)?)\s*kHz\s*]""")
    private val snr = Regex("""\[\s*([+-]?[0-9]+(?:\.[0-9]+)?)\s*dB\s*]""")
    private val direction = Regex("""^\s*(Uplink|Downlink)\b\s*([^:]*):?\s*$""")
    private val field = Regex("""^\s*([A-Za-z][A-Za-z0-9 /'()-]*?)\s*:\s*(.*?)\s*$""")
    private val latLon = Regex("""^\s*\[\s*([+-]?[0-9]+(?:\.[0-9]+)?)\s*,\s*([+-]?[0-9]+(?:\.[0-9]+)?)\s*]\s*$""")

    /**
     * Divide [text] in messaggi: ogni riga d'intestazione `[…] [… kHz]` ne apre uno nuovo (di norma
     * il server invia un messaggio per `chars=`). Il testo senza intestazione forma un messaggio unico.
     */
    fun parse(text: String, receivedAtMillis: Long): List<HfdlMessage> {
        val lines = text.replace("\r", "").split('\n').map { it.trimEnd() }
        val groups = ArrayList<MutableList<String>>()
        for (line in lines) {
            if (line.isBlank()) continue
            if (groups.isEmpty() || header.containsMatchIn(line)) groups += mutableListOf(line) else groups.last() += line
        }
        return groups.map { parseMessage(it, receivedAtMillis) }
    }

    private fun parseMessage(lines: List<String>, receivedAtMillis: Long): HfdlMessage {
        val first = lines.first()
        val headerMatch = header.find(first)
        val frequency = headerMatch?.groupValues?.get(1)?.toDoubleOrNull()
        val snrDb = if (headerMatch != null) snr.findAll(first).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull() else null

        var dir: HfdlDirection? = null
        var frameType: String? = null
        var groundStation: String? = null
        var aircraft: String? = null
        var flightId: String? = null
        var lat: Double? = null
        var lon: Double? = null
        var type: String? = null
        for (line in lines) {
            if (dir == null) {
                direction.matchEntire(line)?.let { m ->
                    dir = if (m.groupValues[1] == "Uplink") HfdlDirection.UPLINK else HfdlDirection.DOWNLINK
                    frameType = m.groupValues[2].trim().ifBlank { null }
                }
                if (dir != null) continue
            }
            if (line.trimStart().startsWith("Squitter")) {
                if (type == null) type = "Squitter"
                continue
            }
            val m = field.matchEntire(line) ?: continue
            val name = m.groupValues[1]
            val value = m.groupValues[2].ifBlank { null } ?: continue
            when (name) {
                "Src GS", "Dst GS" -> if (groundStation == null) groundStation = value
                "Src AC", "Dst AC" -> if (aircraft == null) aircraft = value
                "Flight ID" -> if (flightId == null) flightId = value
                "Lat" -> if (lat == null) lat = value.toDoubleOrNull()
                "Lon" -> if (lon == null) lon = value.toDoubleOrNull()
                "Type" -> if (type == null) type = value
            }
        }
        // dumphfdl usa 180/180 per "posizione non disponibile"; i valori fuori intervallo sono scartati.
        val validPosition = lat != null && lon != null &&
            lat!! in -90.0..90.0 && lon!! in -180.0..180.0 && !(lat == 180.0 && lon == 180.0)
        return HfdlMessage(
            receivedAtMillis = receivedAtMillis,
            direction = dir,
            frameType = frameType,
            frequencyKhz = frequency,
            snrDb = snrDb,
            groundStation = groundStation,
            aircraft = aircraft,
            flightId = flightId,
            latitude = if (validPosition) lat else null,
            longitude = if (validPosition) lon else null,
            messageType = type,
            lines = lines
        )
    }

    /** `lowres_latlon` (posizione approssimata del ricevitore, es. "[45,9]") in gradi; null se non valida. */
    fun parseLowResLatLon(value: String): Pair<Double, Double>? {
        val m = latLon.matchEntire(value) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }

    /** Posizione in testo italiano: "45° N 9° E", "33,9° S 18,4° O". */
    fun formatPosition(lat: Double, lon: Double, decimals: Int): String {
        val latText = formatDecimal(kotlin.math.abs(lat), decimals).replace('.', ',')
        val lonText = formatDecimal(kotlin.math.abs(lon), decimals).replace('.', ',')
        return "$latText° ${if (lat < 0) "S" else "N"} $lonText° ${if (lon < 0) "O" else "E"}"
    }
}
