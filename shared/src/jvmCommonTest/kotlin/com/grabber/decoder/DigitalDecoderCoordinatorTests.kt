package com.grabber.decoder

import com.grabber.kiwi.ExtProtocol
import com.grabber.kiwi.KiwiWebSocket
import com.grabber.kiwi.KiwiWebSocketConnector
import com.grabber.kiwi.KiwiWebSocketListener
import com.grabber.kiwi.ext.ExtensionClient
import com.grabber.model.AudioFrame
import com.grabber.model.digital.DecoderState
import com.grabber.model.digital.DigitalMode
import com.grabber.model.digital.DigitalModeParams
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Cambio di modo nel coordinatore: un solo decoder alla volta, chiusura ordinata del precedente. */
class DigitalDecoderCoordinatorTests {

    private class FakeSocket : KiwiWebSocket {
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun sendText(text: String): CompletableFuture<Unit> {
            sent += text
            return CompletableFuture.completedFuture(Unit)
        }
        override fun close(code: Int, reason: String): CompletableFuture<Unit> {
            sent += "CLOSE"
            return CompletableFuture.completedFuture(Unit)
        }
    }

    private class FakeConnector : KiwiWebSocketConnector {
        val sockets: MutableList<FakeSocket> = Collections.synchronizedList(mutableListOf())
        @Volatile var listener: KiwiWebSocketListener? = null
        val socket: FakeSocket get() = sockets.last()

        override fun connect(uri: String, headers: Map<String, String>, listener: KiwiWebSocketListener): CompletableFuture<KiwiWebSocket> {
            this.listener = listener
            val socket = FakeSocket()
            sockets += socket
            return CompletableFuture.completedFuture(socket)
        }

        fun receive(text: String) = requireNotNull(listener).onBinary(text.toByteArray())
    }

    private class CountingDecoder(override val mode: DigitalMode) : LocalDecoder {
        val processed = AtomicInteger()
        override fun process(samples: FloatArray, count: Int, sampleRate: Int, sink: DecoderSink) {
            processed.incrementAndGet()
        }
        override fun reset() = Unit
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

    private fun frame(seq: Long) = AudioFrame(sequence = seq, rssi = -80.0, pcmBytes = ByteArray(256))

    @Test
    fun switchingFromServerToLocalClosesTheExtensionAndFeedsOnlyTheNewDecoder() = withScope { scope ->
        val connector = FakeConnector()
        val created: MutableList<CountingDecoder> = Collections.synchronizedList(mutableListOf())
        val coordinator = DigitalDecoderCoordinator(
            scope = scope,
            extensionClient = ExtensionClient(connector),
            isAuthenticated = MutableStateFlow(true),
            sessionToken = { 7L },
            carrierKhz = { 0.0 },
            localDecoders = LocalDecoderFactory { mode, _ -> CountingDecoder(mode).also { created += it } }
        )

        coordinator.start(DigitalMode.FT8, DigitalModeParams(), 14074.0)
        waitFor { connector.listener != null }
        connector.receive("EXT ready")
        waitFor { coordinator.state.value == DecoderState.Running(DigitalMode.FT8) }
        assertFalse(coordinator.isLocalDecoderActive)

        coordinator.start(DigitalMode.NAVTEX, DigitalModeParams(), 518.0)
        waitFor { coordinator.state.value == DecoderState.Running(DigitalMode.NAVTEX) }
        waitFor { ExtProtocol.Ft8.CLOSE in connector.socket.sent }
        assertEquals(DigitalMode.NAVTEX, coordinator.currentMode)
        assertTrue(coordinator.isLocalDecoderActive)

        coordinator.onAudio(frame(1))
        waitFor { created.single().processed.get() == 1 }
    }

    @Test
    fun switchingBetweenLocalModesReplacesTheDecoderAndStopClearsTheState() = withScope { scope ->
        val created: MutableList<CountingDecoder> = Collections.synchronizedList(mutableListOf())
        val coordinator = DigitalDecoderCoordinator(
            scope = scope,
            extensionClient = ExtensionClient(FakeConnector()),
            isAuthenticated = MutableStateFlow(true),
            sessionToken = { 7L },
            carrierKhz = { 0.0 },
            localDecoders = LocalDecoderFactory { mode, _ -> CountingDecoder(mode).also { created += it } }
        )

        coordinator.start(DigitalMode.RTTY, DigitalModeParams(), 14080.0)
        waitFor { coordinator.state.value == DecoderState.Running(DigitalMode.RTTY) }
        coordinator.start(DigitalMode.DSC, DigitalModeParams(), 2187.5)
        waitFor { coordinator.state.value == DecoderState.Running(DigitalMode.DSC) }
        assertEquals(listOf(DigitalMode.RTTY, DigitalMode.DSC), created.map { it.mode })

        coordinator.onAudio(frame(1))
        waitFor { created[1].processed.get() == 1 }
        assertEquals(0, created[0].processed.get(), "il decoder precedente non riceve più audio")

        coordinator.stop()
        waitFor { coordinator.state.value == DecoderState.Idle }
        assertNull(coordinator.currentMode)
        assertFalse(coordinator.isLocalDecoderActive)
    }

    @Test
    fun unavailableLocalDecoderIsReportedWithoutStartingAnything() = withScope { scope ->
        val coordinator = DigitalDecoderCoordinator(
            scope = scope,
            extensionClient = ExtensionClient(FakeConnector()),
            isAuthenticated = MutableStateFlow(true),
            sessionToken = { 7L },
            carrierKhz = { 0.0 },
            localDecoders = LocalDecoderFactory { _, _ -> null }
        )
        coordinator.start(DigitalMode.RTTY, DigitalModeParams(), 14080.0)
        waitFor { coordinator.state.value is DecoderState.Unavailable }
        assertFalse(coordinator.isLocalDecoderActive)
    }
}
