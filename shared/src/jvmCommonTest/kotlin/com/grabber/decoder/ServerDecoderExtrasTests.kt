package com.grabber.decoder

import com.grabber.decoder.server.AleSession
import com.grabber.decoder.server.FaxSession
import com.grabber.decoder.server.HfdlSession
import com.grabber.decoder.server.SstvSession
import com.grabber.decoder.server.serverSessionFor
import com.grabber.kiwi.ExtProtocol
import com.grabber.kiwi.ext.ExtTextMessage
import com.grabber.model.digital.DecodedSort
import com.grabber.model.digital.DecodedSortKey
import com.grabber.model.digital.DecodedTextLine
import com.grabber.model.digital.DigitalMode
import com.grabber.model.digital.DigitalModeParams
import com.grabber.model.digital.DigitalSlotTiming
import com.grabber.model.digital.Ft8Message
import com.grabber.model.digital.HfdlDirection
import com.grabber.model.digital.HfdlMessage
import com.grabber.model.digital.HfdlParser
import com.grabber.model.digital.WsprSpot
import com.grabber.model.digital.sortedForTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Slot FT8/FT4/WSPR, ordinamento tabelle, HFDL, ALE `active`, allineamento FAX e reset SSTV. */
class ServerDecoderExtrasTests {
    private fun ext(vararg params: Pair<String, String?>) = ExtTextMessage("EXT", params.toList())

    // ── Slot ──

    @Test
    fun slotTimingFollowsUtcCycles() {
        // 2026-11-30 12:00:00 UTC = inizio di un ciclo per tutti i modi.
        val base = 1_796_040_000_000L
        assertEquals(0L, base % 120_000L)
        assertEquals(15_000L, DigitalSlotTiming.millisToNextSlot(DigitalMode.FT8, base))
        assertEquals(1_000L, DigitalSlotTiming.millisToNextSlot(DigitalMode.FT8, base + 14_000L))
        assertEquals(7_500L, DigitalSlotTiming.millisToNextSlot(DigitalMode.FT4, base + 7_500L))
        assertEquals(500L, DigitalSlotTiming.millisToNextSlot(DigitalMode.FT4, base + 7_000L))
        // WSPR: dal minuto dispari mancano meno di 60 s al minuto pari.
        assertEquals(30_000L, DigitalSlotTiming.millisToNextSlot(DigitalMode.WSPR, base + 90_000L))
        assertEquals(120_000L, DigitalSlotTiming.millisToNextSlot(DigitalMode.WSPR, base + 120_000L))
        assertNull(DigitalSlotTiming.millisToNextSlot(DigitalMode.CW, base))
        // Prima del 1970 il modulo resta non negativo.
        assertEquals(1_000L, DigitalSlotTiming.millisToNextSlot(DigitalMode.FT8, -1_000L))
    }

    @Test
    fun countdownIsRoundedUpAndUsesMinutes() {
        assertEquals("15 s", DigitalSlotTiming.formatCountdown(15_000L))
        assertEquals("1 s", DigitalSlotTiming.formatCountdown(1L))
        assertEquals("8 s", DigitalSlotTiming.formatCountdown(7_500L))
        assertEquals("1:05", DigitalSlotTiming.formatCountdown(64_200L))
        assertEquals("2:00", DigitalSlotTiming.formatCountdown(120_000L))
        assertEquals("0 s", DigitalSlotTiming.formatCountdown(-5L))
    }

    // ── Ordinamento ──

    private fun ft8(at: Long, snr: Double, hz: Int, msg: String) = Ft8Message(at, "12:00:00", snr, 0.1, hz, msg)

    @Test
    fun tableSortKeepsOnlyRowsAndIsStable() {
        val items = listOf(
            ft8(1, -10.0, 1500, "CQ A"),
            DecodedTextLine(2, "intestazione", isStatus = true),
            ft8(3, 5.0, 800, "CQ B"),
            ft8(4, -10.0, 2200, "CQ C")
        )
        val byFreq = items.sortedForTable(DecodedSort(DecodedSortKey.FREQUENCY))
        assertEquals(listOf(800, 1500, 2200), byFreq.map { (it as Ft8Message).audioHz })
        val bySnrDesc = items.sortedForTable(DecodedSort(DecodedSortKey.SNR, descending = true))
        assertEquals(listOf("CQ B", "CQ A", "CQ C"), bySnrDesc.map { (it as Ft8Message).message })
        // Parità di SNR: resta l'ordine di arrivo.
        val bySnr = items.sortedForTable(DecodedSort(DecodedSortKey.SNR))
        assertEquals(listOf("CQ A", "CQ C", "CQ B"), bySnr.map { (it as Ft8Message).message })
    }

    @Test
    fun wsprSortByFrequencyAndHeaderCycle() {
        fun spot(at: Long, mhz: Double, call: String) = WsprSpot(at, "1200", -20, 0.5, mhz, 0, call, "JN45", 37, null)
        val items = listOf(spot(1, 14.097120, "B"), spot(2, 14.097020, "A"), spot(3, 14.097180, "C"))
        assertEquals(listOf("A", "B", "C"), items.sortedForTable(DecodedSort(DecodedSortKey.FREQUENCY)).map { (it as WsprSpot).callsign })
        val sort = DecodedSort(DecodedSortKey.FREQUENCY)
        assertEquals(DecodedSort(DecodedSortKey.FREQUENCY, descending = true), sort.next(DecodedSortKey.FREQUENCY))
        assertNull(sort.next(DecodedSortKey.FREQUENCY)!!.next(DecodedSortKey.FREQUENCY))
        assertEquals(DecodedSort(DecodedSortKey.SNR), sort.next(DecodedSortKey.SNR))
    }

    // ── HFDL (fixture sintetiche dal formato documentato di dumphfdl: nessun traffico reale registrato) ──

    private val downlink = """
        [2026-11-30 12:00:01.123 UTC] [8927.0 kHz] [12.5 Hz] [-40.1/-60.3 dBFS] [20.2 dB] [1800 bps] [S]
        Downlink LPDU:
         Src AC: 37
         Dst GS: Shannon, Ireland
         Type: Unnumbered data
          HFNPDU:
           Type: Performance data
           Flight ID: EIN105
           Lat: 52.8961
           Lon: -9.9432
    """.trimIndent()

    private val uplinkSquitter = """
        [2026-11-30 12:00:05 UTC] [11384.0 kHz] [24.7 Hz] [300 bps] [S]
        Uplink SPDU:
         Src GS: Canarias, Spain
         Squitter: ver: 0 rls: 0 iso: 0
          Change note: None
          ID: Canarias, Spain
           UTC sync: 1
           Frequencies in use: 11348.0, 6529.0
    """.trimIndent()

    @Test
    fun hfdlDownlinkIsGroupedWithPosition() {
        val messages = HfdlParser.parse(downlink, 42L)
        assertEquals(1, messages.size)
        val m = messages.single()
        assertEquals(HfdlDirection.DOWNLINK, m.direction)
        assertEquals("LPDU", m.frameType)
        assertEquals(8927.0, m.frequencyKhz)
        assertEquals(20.2, m.snrDb)
        assertEquals("Shannon, Ireland", m.groundStation)
        assertEquals("37", m.aircraft)
        assertEquals("EIN105", m.flightId)
        assertEquals(52.8961, m.latitude)
        assertEquals(-9.9432, m.longitude)
        assertEquals("Unnumbered data", m.messageType)
        assertEquals("52,8961° N 9,9432° O", m.positionText)
        assertEquals(10, m.lines.size)
        assertTrue("EIN105" in m.plainText && '\n' !in m.plainText)
    }

    @Test
    fun hfdlSplitsConcatenatedMessagesAndHandlesSquitter() {
        val messages = HfdlParser.parse("$uplinkSquitter\n$downlink\n", 1L)
        assertEquals(2, messages.size)
        val up = messages[0]
        assertEquals(HfdlDirection.UPLINK, up.direction)
        assertEquals("Squitter", up.messageType)
        assertEquals("Canarias, Spain", up.groundStation)
        assertNull(up.snrDb)
        assertNull(up.positionText)
        assertEquals(HfdlDirection.DOWNLINK, messages[1].direction)
    }

    @Test
    fun hfdlInvalidPositionAndHeaderlessTextAreTolerated() {
        val noPos = HfdlParser.parse(downlink.replace("52.8961", "180.0").replace("-9.9432", "180.0"), 1L).single()
        assertNull(noPos.latitude)
        assertNull(noPos.longitude)
        val raw = HfdlParser.parse("testo senza intestazione\n seconda riga", 1L).single()
        assertNull(raw.direction)
        assertEquals(2, raw.lines.size)
        assertTrue(HfdlParser.parse("  \n\n", 1L).isEmpty())
    }

    @Test
    fun hfdlLowResLatLon() {
        assertEquals(45.0 to 9.0, HfdlParser.parseLowResLatLon("[45,9]"))
        assertEquals(-33.0 to -70.0, HfdlParser.parseLowResLatLon("[ -33 , -70 ]"))
        assertNull(HfdlParser.parseLowResLatLon("45,9"))
        assertNull(HfdlParser.parseLowResLatLon("[95,9]"))
        assertEquals("45° N 9° E", HfdlParser.formatPosition(45.0, 9.0, decimals = 0))
    }

    @Test
    fun hfdlSessionAddsMessagesAndReceiverPosition() {
        val session = serverSessionFor(DigitalMode.HFDL, DigitalModeParams(), 8927.0) { 8927.0 } as HfdlSession
        assertTrue(ExtProtocol.Hfdl.SEND_LOWRES_LATLON in session.startCommands())
        val buffer = DecoderOutputBuffer(clock = { 1_000L })
        session.onText(ext("chars" to downlink), buffer.sink) { 1_000L }
        session.onText(ext("lowres_latlon" to "[45,9]"), buffer.sink) { 1_000L }
        assertEquals("EIN105", (buffer.items.single() as HfdlMessage).flightId)
        assertEquals("Posizione del ricevitore (approssimata): 45° N 9° E", buffer.metrics.status)
        assertEquals(1, buffer.drainCompleted().size)
    }

    // ── ALE ──

    @Test
    fun aleActiveState() {
        val session = AleSession()
        val buffer = DecoderOutputBuffer(clock = { 1L })
        session.onText(ext("active" to "7102.00"), buffer.sink) { 1L }
        assertEquals("Attività ALE su 7102,00 kHz", buffer.metrics.status)
        session.onText(ext("active" to "0"), buffer.sink) { 1L }
        assertEquals(AleSession.STATUS_QUIET, buffer.metrics.status)
        // Valore non numerico: stato invariato.
        session.onText(ext("active" to "x"), buffer.sink) { 1L }
        assertEquals(AleSession.STATUS_QUIET, buffer.metrics.status)
        session.onText(ext("event" to null), buffer.sink) { 1L }
        assertEquals(AleSession.STATUS_QUIET, buffer.metrics.status)
    }

    // ── FAX e SSTV ──

    @Test
    fun faxShiftCommandAndImageRotation() {
        assertEquals("SET fax_shift=0.250000", ExtProtocol.Fax.shift(0.25))
        assertEquals("SET fax_shift=0.750000", ExtProtocol.Fax.shift(-0.25))
        val session = FaxSession(DigitalModeParams())
        assertEquals(listOf("SET fax_shift=0.500000"), session.alignCommands(0.5))
        assertTrue(session.alignCommands(0.0).isEmpty())
        assertTrue(session.alignCommands(1.0).isEmpty())

        val buffer = DecoderOutputBuffer(clock = { 1L })
        buffer.sink.newImage(4, "Fax")
        buffer.sink.imageRow(intArrayOf(1, 2, 3, 4))
        buffer.sink.imageRow(intArrayOf(5, 6, 7, 8))
        val version = buffer.image!!.version
        buffer.rotateImageLeft(0.5)
        assertEquals(listOf(3, 4, 1, 2), buffer.image!!.rows[0].toList())
        assertEquals(listOf(7, 8, 5, 6), buffer.image!!.rows[1].toList())
        assertTrue(buffer.image!!.version > version)
    }

    @Test
    fun sstvResetAndReadOnlyModeAndFskId() {
        val session = SstvSession(DigitalModeParams())
        val buffer = DecoderOutputBuffer(clock = { 1L })
        session.onText(ext("mode_name" to "Martin 1"), buffer.sink) { 1L }
        session.onText(ext("fsk_id" to "IZ0ABC"), buffer.sink) { 1L }
        assertEquals("Modo: Martin 1 · ID FSK: IZ0ABC", buffer.metrics.status)
        session.onText(ext("status" to "auto adj"), buffer.sink) { 1L }
        assertEquals("Modo: Martin 1 · auto adj · ID FSK: IZ0ABC", buffer.metrics.status)
        assertEquals(listOf(ExtProtocol.Sstv.RESET), session.resetCommands(buffer.sink))
        assertEquals("In attesa di una nuova intestazione VIS", buffer.metrics.status)
    }
}
