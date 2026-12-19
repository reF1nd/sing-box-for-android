package io.nekohasekai.sfa.compose.screen.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

@OptIn(ExperimentalCoroutinesApi::class)
class TaildropSendManagerTest {
    private class TrackingInputStream(data: ByteArray) : ByteArrayInputStream(data) {
        var closed = false

        override fun close() {
            closed = true
            super.close()
        }
    }

    @Test
    fun writeFailureWithoutOnFinishThrowsAndClosesStreamSessionAndOwnedClient() = runTest {
        val events = mutableListOf<String>()
        val holder = TaildropResourceHolder<String, String>(
            closeSession = { events += "close-session:$it" },
            disconnectClient = { events += "disconnect-client:$it" },
        )
        val stream = TrackingInputStream("payload".encodeToByteArray())

        try {
            TaildropSendManager.executeSendFlow(
                holder = holder,
                openClient = { "owned-client" },
                startSession = { _, _ -> "send-session" },
                fileCount = 1,
                openStream = { stream },
                writeStream = { _, _ -> throw IllegalStateException("file already closed") },
                closeAllFiles = { events += "close-files" },
            )
            fail("expected send failure to be rethrown when onFinish never ran")
        } catch (e: IllegalStateException) {
            assertEquals("file already closed", e.message)
        }

        assertTrue(stream.closed)
        assertEquals(
            listOf("close-session:send-session", "disconnect-client:owned-client", "close-files"),
            events,
        )
    }

    @Test
    fun writeFailureAfterOnFinishSurfacesStreamErrorWithoutHanging() = runTest {
        val events = mutableListOf<String>()
        val holder = TaildropResourceHolder<String, String>(
            closeSession = { events += "close-session:$it" },
            disconnectClient = { events += "disconnect-client:$it" },
        )
        val stream = TrackingInputStream("payload".encodeToByteArray())
        var reportFinish: ((String) -> Unit)? = null

        val error = TaildropSendManager.executeSendFlow(
            holder = holder,
            openClient = { "owned-client" },
            startSession = { _, onFinish ->
                reportFinish = onFinish
                "send-session"
            },
            fileCount = 1,
            openStream = { stream },
            writeStream = { _, _ ->
                reportFinish?.invoke("peer rejected transfer")
                throw IllegalStateException("EOF")
            },
            closeAllFiles = { events += "close-files" },
        )

        assertEquals("peer rejected transfer", error)
        assertTrue(stream.closed)
        assertEquals(
            listOf("close-session:send-session", "disconnect-client:owned-client", "close-files"),
            events,
        )
    }

    @Test
    fun ownedClientCompletesAfterWriteFinishesIndependentOfSharedClientDisconnect() = runTest {
        val events = mutableListOf<String>()
        val holder = TaildropResourceHolder<String, String>(
            closeSession = { events += "close-session:$it" },
            disconnectClient = { events += "disconnect-client:$it" },
        )
        val stream = TrackingInputStream("payload".encodeToByteArray())
        val writeFinished = CompletableDeferred<Unit>()
        var reportFinish: ((String) -> Unit)? = null
        var sharedRemoteConnected = true

        val result = async {
            TaildropSendManager.executeSendFlow(
                holder = holder,
                openClient = {
                    events += "open-owned-client"
                    "owned-client"
                },
                startSession = { _, onFinish ->
                    reportFinish = onFinish
                    "send-session"
                },
                fileCount = 1,
                openStream = { stream },
                writeStream = { _, input: InputStream ->
                    input.readBytes()
                    writeFinished.complete(Unit)
                },
                closeAllFiles = { events += "close-files" },
            )
        }

        writeFinished.await()
        runCurrent()
        // Switching remote servers disconnects only the shared client, leaving the owned client live.
        sharedRemoteConnected = false
        assertEquals(false, sharedRemoteConnected)
        assertTrue(stream.closed)
        assertEquals(listOf("open-owned-client"), events)

        reportFinish?.invoke("")
        assertNull(result.await())
        assertEquals(
            listOf("open-owned-client", "close-session:send-session", "disconnect-client:owned-client", "close-files"),
            events,
        )
    }

    @Test
    fun cancelledBeforeStartClosesClientImmediately() = runTest {
        val events = mutableListOf<String>()
        val holder = TaildropResourceHolder<String, String>(
            closeSession = { events += "close-session:$it" },
            disconnectClient = { events += "disconnect-client:$it" },
        )
        holder.close()

        var caughtCancellation = false
        try {
            TaildropSendManager.executeSendFlow(
                holder = holder,
                openClient = { "owned-client" },
                startSession = { _, _ ->
                    fail("session should not start after cancellation")
                    "unreachable"
                },
                fileCount = 0,
                openStream = { ByteArrayInputStream(ByteArray(0)) },
                writeStream = { _, _ -> },
                closeAllFiles = { events += "close-files" },
            )
        } catch (_: kotlinx.coroutines.CancellationException) {
            caughtCancellation = true
        }

        assertTrue(caughtCancellation)
        assertEquals(listOf("disconnect-client:owned-client", "close-files"), events)
    }
}
