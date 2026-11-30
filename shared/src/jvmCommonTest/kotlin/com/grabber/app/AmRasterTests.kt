package com.grabber.app

import com.grabber.model.ModulationMode
import com.grabber.model.Passband
import com.grabber.waterfall.WaterfallFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Aggancio della portante AM al raster dei canali. */
class AmRasterTests {

    @Test
    fun automaticRasterDependsOnTheBand() {
        assertEquals(listOf(9), AmRasterSnapper.stepsFor(AmRaster.AUTO, 198.0))
        assertEquals(listOf(9, 10), AmRasterSnapper.stepsFor(AmRaster.AUTO, 999.0))
        assertEquals(listOf(5), AmRasterSnapper.stepsFor(AmRaster.AUTO, 6070.0))
        assertEquals(listOf(5), AmRasterSnapper.stepsFor(AmRaster.AUTO, 15400.0))
        // Fuori dalle bande di radiodiffusione (radioamatori, utility) nessun aggancio.
        assertTrue(AmRasterSnapper.stepsFor(AmRaster.AUTO, 3705.0).isEmpty())
        assertTrue(AmRasterSnapper.stepsFor(AmRaster.AUTO, 8000.0).isEmpty())
        assertTrue(AmRasterSnapper.stepsFor(AmRaster.OFF, 999.0).isEmpty())
        assertEquals(listOf(10), AmRasterSnapper.stepsFor(AmRaster.KHZ_10, 3705.0))
    }

    @Test
    fun carrierNearAChannelIsSnapped() {
        val region1 = assertNotNull(AmRasterSnapper.snap(999_080.0, AmRaster.AUTO))
        assertEquals(999_000.0, region1.carrierHz)
        assertEquals(9, region1.stepKhz)
        val region2 = assertNotNull(AmRasterSnapper.snap(1_009_870.0, AmRaster.AUTO))
        assertEquals(1_010_000.0, region2.carrierHz)
        assertEquals(10, region2.stepKhz)
        assertEquals(6_070_000.0, AmRasterSnapper.snap(6_069_850.0, AmRaster.AUTO)?.carrierHz)
        assertEquals(7_351_000.0, AmRasterSnapper.snap(7_350_900.0, AmRaster.KHZ_1)?.carrierHz)
        assertEquals(162_000.0, AmRasterSnapper.snap(162_150.0, AmRaster.KHZ_9)?.carrierHz)
    }

    @Test
    fun carrierFarFromAChannelOrRasterOffIsNotSnapped() {
        assertNull(AmRasterSnapper.snap(6_071_200.0, AmRaster.AUTO))
        assertNull(AmRasterSnapper.snap(999_080.0, AmRaster.OFF))
        assertNull(AmRasterSnapper.snap(3_705_050.0, AmRaster.AUTO))
        assertNull(AmRasterSnapper.snap(1_004_500.0, AmRaster.AUTO))
    }

    @Test
    fun unknownStoredNameFallsBackToAutomatic() {
        assertEquals(AmRaster.AUTO, AmRaster.fromName(null))
        assertEquals(AmRaster.AUTO, AmRaster.fromName("PIPPO"))
        assertEquals(AmRaster.KHZ_9, AmRaster.fromName("KHZ_9"))
    }

    /** Frame W/F a zoom 12 (~7 Hz per bin) con una portante a [carrierKhz]. */
    private fun frame(centerKhz: Double, carrierKhz: Double): WaterfallFrame {
        val zoom = 12
        val span = 30000.0 / (1 shl zoom)
        val start = centerKhz - span / 2
        val bins = ByteArray(1024) { (255 - 120).toByte() }
        bins[((carrierKhz - start) / span * 1023).toInt()] = (255 - 60).toByte()
        return WaterfallFrame(1, bins, zoom, centerKhz, start, span, start + span)
    }

    private fun measure(tunedKhz: Double, carrierKhz: Double, raster: AmRaster): Pair<AutoCenterResult?, List<Double>> = runBlocking {
        var ctx = AfcContext(ModulationMode.AM, tunedKhz, Passband(-4000, 4000), null, 1000, 170)
        val corrections = mutableListOf<Double>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val wf = frame(tunedKhz, carrierKhz)
        val afc = AutoCenterCoordinator(
            scope = scope,
            isEnabled = { true },
            context = { ctx },
            latestWaterfall = { wf },
            applyCorrection = { corrections += it; ctx = ctx.copy(frequencyKhz = it) },
            amRaster = { raster },
            settleMs = 10,
            measureMs = 50
        )
        try {
            afc.onTuned(TuneSource.WATERFALL_CLICK)
            withTimeout(5_000) { while (afc.lastResult.value == null) delay(5) }
            afc.lastResult.value to corrections
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun afcTunesExactlyOnTheChannel() {
        // Clic a 998,600 kHz, portante misurata vicino a 999,000: si sintonizza 999,000 esatti.
        val (result, corrections) = measure(998.6, 999.03, AmRaster.AUTO)
        assertEquals(AutoCenterResult.Outcome.APPLIED, result?.outcome)
        assertEquals(9, result?.rasterKhz)
        assertEquals(999.0, corrections.single(), 1e-9)
    }

    @Test
    fun withoutRasterTheMeasuredCarrierIsUsed() {
        val (result, corrections) = measure(998.6, 999.03, AmRaster.OFF)
        assertEquals(AutoCenterResult.Outcome.APPLIED, result?.outcome)
        assertNull(result?.rasterKhz)
        assertTrue(abs(corrections.single() - 999.03) < 0.015, "correzione $corrections")
    }

    @Test
    fun carrierAlreadyOnTheChannelIsNotRetuned() {
        // Sintonia già sul canale: la piccola imprecisione della misura non sposta la frequenza.
        val (result, corrections) = measure(999.0, 999.05, AmRaster.AUTO)
        assertEquals(AutoCenterResult.Outcome.CENTERED, result?.outcome)
        assertTrue(corrections.isEmpty())
    }
}
