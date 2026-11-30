package com.grabber.decoder

import com.grabber.kiwi.KiwiWebSocket
import com.grabber.kiwi.KiwiWebSocketConnector
import com.grabber.kiwi.KiwiWebSocketListener
import com.grabber.kiwi.ext.ExtensionClient
import com.grabber.model.AudioFrame
import com.grabber.model.digital.DecoderState
import com.grabber.model.digital.DigitalMode
import com.grabber.model.digital.DigitalModeParams
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Lo squelch RF ferma i decoder a caratteri (locali e CW del server), non gli altri. */
class DecoderSquelchTests {

    private class FakeConnector : KiwiWebSocketConnector {
        @Volatile var listener: KiwiWebSocketListener? = null

        override fun connect(uri: String, headers: Map<String, String>, listener: KiwiWebSocketListener): CompletableFuture<KiwiWebSocket> {
            this.listener = listener
            return CompletableFuture.completedFuture(object : KiwiWebSocket {
                override fun sendText(text: String) = CompletableFuture.completedFuture(Unit)
                override fun close(code: Int, reason: String) = CompletableFuture.completedFuture(Unit)
            })
        }

        fun receive(text: String) = requireNotNull(listener).onBinary(text.toByteArray())
    }

    private class CountingDecoder(override val mode: DigitalMode) : LocalDecoder {
        val processed = AtomicInteger()
        val resets = AtomicInteger()
        override fun process(samples: FloatArray, count: Int, sampleRate: Int, sink: DecoderSink) {
            processed.incrementAndGet()
        }
        override fun reset() {
            resets.incrementAndGet()
        }
        override fun updateParams(params: DigitalModeParams) = true
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(10)
    }

    private fun withScope(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    private fun frame(seq: Long) = AudioFrame(sequence = seq, rssi = -90.0, pcmBytes = ByteArray(512))

    private fun coordinator(
        scope: CoroutineScope,
        connector: KiwiWebSocketConnector,
        decoder: LocalDecoder?,
        squelchOpen: () -> Boolean
    ) = DigitalDecoderCoordinator(
        scope = scope,
        extensionClient = ExtensionClient(connector),
        isAuthenticated = MutableStateFlow(true),
        sessionToken = { 7L },
        carrierKhz = { 0.0 },
        localDecoders = LocalDecoderFactory { _, _ -> decoder },
        squelchOpen = squelchOpen
    )

    @Test
    fun localDecoderGetsNoAudioWhileSquelchIsClosedAndRestartsOnReopen() = withScope { scope ->
        val decoder = CountingDecoder(DigitalMode.RTTY)
        val open = AtomicBoolean(false)
        val coordinator = coordinator(scope, FakeConnector(), decoder) { open.get() }
        coordinator.start(DigitalMode.RTTY, DigitalModeParams(squelchEnabled = true), 14080.0)
        waitFor { coordinator.isLocalDecoderActive }

        coordinator.onAudio(frame(1))
        coordinator.onAudio(frame(2))
        delay(200)
        assertEquals(0, decoder.processed.get())

        open.set(true)
        coordinator.onAudio(frame(3))
        coordinator.onAudio(frame(4))
        waitFor { decoder.processed.get() == 2 }
        assertEquals(0, decoder.resets.get(), "primo frame dopo l'avvio: nessun salto da recuperare")

        open.set(false)
        coordinator.onAudio(frame(5))
        open.set(true)
        coordinator.onAudio(frame(6))
        waitFor { decoder.processed.get() == 3 }
        assertEquals(1, decoder.resets.get(), "alla riapertura il decoder riparte da zero")
    }

    @Test
    fun squelchOffKeepsDecodingNoise() = withScope { scope ->
        val decoder = CountingDecoder(DigitalMode.NAVTEX)
        val coordinator = coordinator(scope, FakeConnector(), decoder) { false }
        coordinator.start(DigitalMode.NAVTEX, DigitalModeParams(squelchEnabled = false), 518.0)
        waitFor { coordinator.isLocalDecoderActive }
        coordinator.onAudio(frame(1))
        waitFor { decoder.processed.get() == 1 }
    }

    @Test
    fun serverCwTextIsDroppedWhileSquelchIsClosed() = withScope { scope ->
        val connector = FakeConnector()
        val open = AtomicBoolean(false)
        val coordinator = coordinator(scope, connector, null) { open.get() }
        coordinator.start(DigitalMode.CW, DigitalModeParams(squelchEnabled = true), 7030.0)
        waitFor { connector.listener != null }
        connector.receive("EXT ready")
        waitFor { coordinator.state.value == DecoderState.Running(DigitalMode.CW) }

        connector.receive("EXT cw_chars=EEE")
        connector.receive("EXT cw_wpm=22")
        waitFor { coordinator.metrics.value.wpm == 22 }
        assertTrue(coordinator.items.value.isEmpty(), "testo del rumore scartato")

        open.set(true)
        connector.receive("EXT cw_chars=CQ")
        waitFor { coordinator.items.value.isNotEmpty() }
        assertFalse(coordinator.items.value.toString().contains("EEE"))
    }

    @Test
    fun onlyCharacterDecodersFollowTheSquelch() {
        val following = DigitalMode.entries.filter { it.supportsSquelch }.toSet()
        assertEquals(setOf(DigitalMode.CW, DigitalMode.RTTY, DigitalMode.NAVTEX, DigitalMode.DSC), following)
    }
}
