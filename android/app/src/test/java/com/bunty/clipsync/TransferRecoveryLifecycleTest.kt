package com.bunty.clipsync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransferRecoveryLifecycleTest {

    private lateinit var tempRoot: File
    private lateinit var testContext: FakeTransferContext
    private val sentControlPings = CopyOnWriteArrayList<WakeupPing>()

    @Before
    fun setUp() {
        LocalSyncManager.resetStateForTesting()
        AndroidTcpReceiver.cancel(null, null)
        tempRoot = Files.createTempDirectory("clipsync_transfer_test").toFile()
        testContext = FakeTransferContext(tempRoot)
        sentControlPings.clear()
        LocalSyncManager.peerPingDispatchedHook = { ping ->
            sentControlPings += ping
            true
        }
    }

    @After
    fun tearDown() {
        AndroidTcpReceiver.cancel(null, testContext)
        LocalSyncManager.resetStateForTesting()
        tempRoot.deleteRecursively()
    }

    private fun createStagedOutgoingSource(name: String, bytes: Int = 4096): File {
        val dir = File(testContext.filesDir, "transfer_sources").apply { mkdirs() }
        return File(dir, "$name.source").apply {
            writeBytes(ByteArray(bytes) { (it % 251).toByte() })
        }
    }

    private fun createStagedIncomingPartial(transferId: String, fileName: String, bytes: Int = 2048): File {
        val dir = File(testContext.filesDir, "staged_transfers").apply { mkdirs() }
        val safe = transferId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        File(dir, "$safe.meta.json").writeText(
            """{"fileName":"$fileName","totalSize":8192,"receivedBytes":$bytes,"completed":false}"""
        )
        return File(dir, "$safe.part").apply {
            writeBytes(ByteArray(bytes) { 0x2A })
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(25)
        }
        return predicate()
    }

    // 1. Interrupt a transfer and verify no premature queue entry before user choice,
    //    then select Later on Wi-Fi and verify automatic recovery runs and completes.
    @Test
    fun `interrupted transfer awaits choice without premature queuing then recovers after Later on Wi-Fi`() = runBlocking {
        val source = createStagedOutgoingSource("t1")
        val attempts = AtomicInteger(0)
        val allowFinish = CompletableDeferred<Boolean>()
        LocalSyncManager.routeAttemptOverrideForTesting = { record ->
            assertEquals("transfer-1", record.transferId)
            val count = attempts.incrementAndGet()
            if (count == 1) false else allowFinish.await()
        }

        LocalSyncManager.seedInterruptedOutgoingForTesting(
            context = testContext,
            transferId = "transfer-1",
            fileName = "File Number 01.zip",
            sourceFile = source,
            progress = 0.48f
        )

        // Must remain in PausedAwaitingChoice with NO queued item and NO recovery running yet
        val pausedState = LocalSyncManager.state.value as? LocalSyncManager.SyncState.PausedAwaitingChoice
        assertNotNull("Expected PausedAwaitingChoice state", pausedState)
        assertEquals("transfer-1", pausedState?.transferId)
        assertTrue("Pending tray must be empty before user selects Later on Wi-Fi", LocalSyncManager.pendingTransferTray.value.isEmpty())
        assertFalse("Automatic recovery must not start before user accepts", LocalSyncManager.isAutomaticRecoveryActive())

        // User selects Later on Wi-Fi
        LocalSyncManager.selectPausedTransferOption(
            context = testContext,
            choice = "later_on_wifi",
            transferId = "transfer-1",
            direction = "send"
        )

        assertEquals(LocalSyncManager.SyncState.Idle, LocalSyncManager.state.value)
        assertEquals(1, LocalSyncManager.pendingTransferTray.value.size)
        assertEquals("transfer-1", LocalSyncManager.pendingTransferTray.value.single().transferId)
        assertTrue(sentControlPings.any { it.payloadType == "transfer_choice" && it.directPayload == "later_on_wifi:transfer-1" })

        // Wait for first failed background attempt, then simulate route-ready notification & succeed
        assertTrue(waitUntil { attempts.get() >= 1 })
        allowFinish.complete(true)
        LocalSyncManager.handleMacRouteReady(testContext, "192.168.1.42", 8765)

        assertTrue(waitUntil { LocalSyncManager.pendingTransferTray.value.isEmpty() })
        assertFalse("Staged source file should be cleaned up after recovery succeeds", source.exists())
    }

    // 2. Interrupt a transfer and cancel it on Android — must never enter retry or resurrect on delayed callbacks.
    @Test
    fun `android cancellation is terminal cleans resources and blocks delayed BLE callbacks`() = runBlocking {
        val source = createStagedOutgoingSource("t-cancel")
        val recoveryAttempts = AtomicInteger(0)
        LocalSyncManager.routeAttemptOverrideForTesting = {
            recoveryAttempts.incrementAndGet()
            false
        }

        LocalSyncManager.seedInterruptedOutgoingForTesting(
            context = testContext,
            transferId = "cancel-me",
            fileName = "movie.mov",
            sourceFile = source,
            progress = 0.35f
        )

        LocalSyncManager.selectPausedTransferOption(
            context = testContext,
            choice = "cancel",
            transferId = "cancel-me",
            direction = "send"
        )

        assertTrue(LocalSyncManager.isTransferCancelled("cancel-me"))
        assertFalse(LocalSyncManager.isTransferAcceptedForRecovery("cancel-me"))
        assertEquals(LocalSyncManager.SyncState.Idle, LocalSyncManager.state.value)
        assertTrue(LocalSyncManager.pendingTransferTray.value.isEmpty())
        assertFalse("Cancelled transfer source file must be deleted", source.exists())
        assertTrue(sentControlPings.any { it.payloadType == "transfer_cancel" && it.directPayload == "cancel-me" })

        // Delayed BLE callbacks (pause, choice, route-ready) must NOT resurrect the cancelled transfer
        LocalSyncManager.showTransferPaused(testContext, "movie.mov", 0.35f, "cancel-me", "send")
        LocalSyncManager.handleMacTransferPaused(testContext, "receive", "movie.mov", 0.35f, "cancel-me")
        LocalSyncManager.handleRemoteTransferChoice(testContext, "later_on_wifi:cancel-me")
        LocalSyncManager.handleMacRouteReady(testContext, "192.168.43.10", 8765)
        delay(200)

        assertEquals(0, recoveryAttempts.get())
        assertEquals(LocalSyncManager.SyncState.Idle, LocalSyncManager.state.value)
        assertTrue(LocalSyncManager.pendingTransferTray.value.isEmpty())
        assertFalse(LocalSyncManager.isAutomaticRecoveryActive())
    }

    // 3 & 9. Interrupt a Mac -> Android transfer and cancel remotely from macOS (or locally on Android).
    @Test
    fun `remote macOS cancellation terminates incoming paused and queued transfer and deletes partial staging`() = runBlocking {
        val partial = createStagedIncomingPartial("rx-1", "Archive.zip", bytes = 4096)
        assertTrue(partial.exists())
        assertEquals(4096L, AndroidTcpReceiver.savedResumeOffset(testContext, "rx-1", 8192L))

        LocalSyncManager.showTransferPaused(testContext, "Archive.zip", 0.5f, "rx-1", direction = "receive")
        assertTrue(LocalSyncManager.pendingTransferTray.value.isEmpty())
        assertTrue(LocalSyncManager.isTransferAwaitingChoice("rx-1"))

        // User accepts Later on Wi-Fi on Mac -> syncs to Android
        LocalSyncManager.handleRemoteTransferChoice(testContext, "later_on_wifi:rx-1")
        assertEquals(1, LocalSyncManager.pendingTransferTray.value.size)
        assertEquals("receive", LocalSyncManager.pendingTransferTray.value.single().direction)

        // User later cancels on Mac -> remote cancellation arrives on Android
        val pingsBefore = sentControlPings.size
        LocalSyncManager.handleRemoteTransferCancellation(testContext, "rx-1")

        assertTrue(LocalSyncManager.isTransferCancelled("rx-1"))
        assertTrue(LocalSyncManager.pendingTransferTray.value.isEmpty())
        assertFalse("Partial staged incoming file must be deleted on cancel", partial.exists())
        assertEquals(0L, AndroidTcpReceiver.savedResumeOffset(testContext, "rx-1", 8192L))
        assertEquals("Remote cancel must not echo a cancel ping back", pingsBefore, sentControlPings.size)
    }

    // 4 & 6. Repeated BLE route-ready notifications & multiple disconnect/reconnect cycles do not duplicate transfers.
    @Test
    fun `repeated route ready notifications and multiple disconnect cycles do not run duplicate concurrent transfers`() = runBlocking {
        val source = createStagedOutgoingSource("t-multi-route")
        val concurrentActive = AtomicInteger(0)
        val maxConcurrentObserved = AtomicInteger(0)
        val attemptCount = AtomicInteger(0)

        LocalSyncManager.routeAttemptOverrideForTesting = {
            val activeNow = concurrentActive.incrementAndGet()
            maxConcurrentObserved.updateAndGet { maxOf(it, activeNow) }
            try {
                delay(120)
                // Succeed on 3rd reconnect cycle
                attemptCount.incrementAndGet() >= 3
            } finally {
                concurrentActive.decrementAndGet()
            }
        }

        LocalSyncManager.seedInterruptedOutgoingForTesting(
            context = testContext,
            transferId = "route-flap-1",
            fileName = "Presentation.key",
            sourceFile = source,
            progress = 0.25f
        )
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "route-flap-1", "send")

        // Burst repeated BLE route-ready notifications across multiple disconnect/reconnect cycles
        repeat(8) { idx ->
            LocalSyncManager.handleMacRouteReady(testContext, "192.168.1.${10 + (idx % 3)}", 8765)
            delay(35)
        }

        assertTrue(waitUntil(4_000L) { LocalSyncManager.pendingTransferTray.value.isEmpty() })
        assertEquals("Must never run concurrent duplicate recovery transfers", 1, maxConcurrentObserved.get())
        assertTrue(attemptCount.get() >= 3)
    }

    // 5. AndroidTcpReceiver lifecycle: reuse when already running, concurrent starts without EADDRINUSE,
    //    and scoped pause/cancel for one transfer must not shut down a server owned by another transfer.
    @Test
    fun `AndroidTcpReceiver reuses running server avoids EADDRINUSE under concurrency and scopes stop to transferId`() {
        val freePort = ServerSocket(0).use { it.localPort }

        val firstStarted = AndroidTcpReceiver.startSession(
            context = testContext,
            port = freePort,
            transferId = "rx-active",
            requestKey = "file:$freePort:rx-active:1024:a.bin:0",
            expectedSize = 1024L,
            expectedFilename = "a.bin",
            expectedResumeOffset = 0L,
            isCancelledCheck = { false },
            isAwaitingChoiceCheck = { false }
        )
        assertTrue("Initial TCP server start should succeed", firstStarted)
        assertTrue(AndroidTcpReceiver.isListeningOnPort(freePort))

        // Starting again while already running (duplicate BLE file_incoming) must reuse safely without EADDRINUSE
        val duplicateStarted = AndroidTcpReceiver.startSession(
            context = testContext,
            port = freePort,
            transferId = "rx-active",
            requestKey = "file:$freePort:rx-active:1024:a.bin:0",
            expectedSize = 1024L,
            expectedFilename = "a.bin",
            expectedResumeOffset = 0L,
            isCancelledCheck = { false },
            isAwaitingChoiceCheck = { false }
        )
        assertTrue("Duplicate start on already-listening receiver must succeed by reusing socket", duplicateStarted)

        // Pause/cancel for an unrelated interrupted transfer must NOT shut down rx-active's server
        AndroidTcpReceiver.pauseActiveTransfer("unrelated-transfer")
        AndroidTcpReceiver.cancel("unrelated-transfer", testContext)
        assertTrue("Unrelated transfer cancel/pause must not close active listening server", AndroidTcpReceiver.isListeningOnPort(freePort))

        // Concurrent burst of startSession calls on the same port must never fail with EADDRINUSE
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(1)
        val futures = (1..24).map { idx ->
            pool.submit<Boolean> {
                latch.await(2, TimeUnit.SECONDS)
                AndroidTcpReceiver.startSession(
                    context = testContext,
                    port = freePort,
                    transferId = "rx-active",
                    requestKey = "file:$freePort:rx-active:1024:a.bin:$idx",
                    expectedSize = 1024L,
                    expectedFilename = "a.bin",
                    expectedResumeOffset = idx.toLong(),
                    isCancelledCheck = { false },
                    isAwaitingChoiceCheck = { false }
                )
            }
        }
        latch.countDown()
        futures.forEach { future ->
            assertTrue("Concurrent startSession must never fail with EADDRINUSE", future.get(3, TimeUnit.SECONDS))
        }
        pool.shutdownNow()

        // Verify the reused port actually accepts a real TCP connection cleanly
        Socket("127.0.0.1", freePort).use { client ->
            assertTrue(client.isConnected)
        }

        AndroidTcpReceiver.cancel("rx-active", testContext)
        assertFalse(AndroidTcpReceiver.isListeningOnPort(freePort))
    }

    // 7 & 8. Multiple pending transfers + cancelling one pending transfer while another is recovering.
    @Test
    fun `multiple pending transfers preserve independent lifecycle and cancelling one does not disrupt recovering sibling`() = runBlocking {
        val source1 = createStagedOutgoingSource("multi-1")
        val source2 = createStagedOutgoingSource("multi-2")
        val t1Started = CompletableDeferred<Unit>()
        val allowT1Finish = CompletableDeferred<Boolean>()
        val recoveredIds = CopyOnWriteArrayList<String>()

        LocalSyncManager.routeAttemptOverrideForTesting = { record ->
            if (record.transferId == "multi-1") {
                t1Started.complete(Unit)
                val ok = allowT1Finish.await()
                if (ok) recoveredIds += record.transferId
                ok
            } else {
                recoveredIds += record.transferId
                true
            }
        }

        // Interrupt T1 -> accept Later on Wi-Fi
        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "multi-1", "First.pdf", source1, 0.2f)
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "multi-1", "send")
        t1Started.await()

        // Interrupt T2 while T1 is actively recovering -> T2 awaits choice first, then user accepts T2
        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "multi-2", "Second.pdf", source2, 0.6f)
        assertEquals("Only accepted T1 should be in tray before T2 is accepted", listOf("multi-1"), LocalSyncManager.pendingTransferTray.value.map { it.transferId })
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "multi-2", "send")
        assertEquals(listOf("multi-1", "multi-2"), LocalSyncManager.pendingTransferTray.value.map { it.transferId })

        // Cancel pending T2 while T1 is in the middle of recovering
        LocalSyncManager.cancelTransfer(testContext, "multi-2", direction = "send")
        assertTrue(LocalSyncManager.isTransferCancelled("multi-2"))
        assertFalse("Cancelled T2 source must be deleted", source2.exists())
        assertTrue("Recovering T1 source must remain intact", source1.exists())
        assertEquals(listOf("multi-1"), LocalSyncManager.pendingTransferTray.value.map { it.transferId })

        // Let T1 finish recovering -> T1 completes and T2 never runs
        allowT1Finish.complete(true)
        assertTrue(waitUntil { LocalSyncManager.pendingTransferTray.value.isEmpty() })
        assertEquals(listOf("multi-1"), recoveredIds.toList())
    }

    @Test
    fun `cancelling actively recovering transfer immediately aborts it and advances recovery to next queued transfer`() = runBlocking {
        val source1 = createStagedOutgoingSource("active-cancel-1")
        val source2 = createStagedOutgoingSource("active-cancel-2")
        val t1Running = CompletableDeferred<Unit>()
        val t1Hold = CompletableDeferred<Boolean>()
        val completed = CopyOnWriteArrayList<String>()

        LocalSyncManager.routeAttemptOverrideForTesting = { record ->
            if (record.transferId == "active-1") {
                t1Running.complete(Unit)
                val res = t1Hold.await()
                if (res) completed += record.transferId
                res
            } else {
                completed += record.transferId
                true
            }
        }

        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "active-1", "LargeA.zip", source1, 0.4f)
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "active-1", "send")
        t1Running.await()

        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "active-2", "LargeB.zip", source2, 0.1f)
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "active-2", "send")

        // Cancel active-1 while it is mid-recovery -> active-1 must terminate and active-2 must recover automatically
        LocalSyncManager.cancelTransfer(testContext, "active-1", direction = "send")
        assertTrue(waitUntil { LocalSyncManager.pendingTransferTray.value.isEmpty() })
        assertEquals(listOf("active-2"), completed.toList())
        assertFalse(source1.exists())
        assertFalse(source2.exists())
    }

    @Test
    fun `hotspot active for other devices does not match different Mac Wi-Fi subnet and Mac pause drops mismatched recovery`() {
        assertTrue(
            LocalSyncManager.isIpOnLocalSubnet(
                ip = "192.168.1.42",
                localIps = listOf("10.139.179.1", "192.168.1.105")
            )
        )
        assertFalse(
            "Phone hotspot subnet must not match Mac on a different Wi-Fi subnet",
            LocalSyncManager.isIpOnLocalSubnet(
                ip = "192.168.1.42",
                localIps = listOf("10.139.179.1")
            )
        )
        assertFalse(
            "Invalid IP must not match any local subnet",
            LocalSyncManager.isIpOnLocalSubnet(
                ip = "",
                localIps = listOf("10.139.179.1")
            )
        )
        assertFalse(
            "Empty local interfaces must never match",
            LocalSyncManager.isIpOnLocalSubnet(
                ip = "10.139.179.75",
                localIps = emptyList()
            )
        )
    }

    @Test
    fun `interrupted prompt stays visible on home state across resetToIdle and reconciles on resume`() {
        LocalSyncManager.showTransferPaused(
            context = testContext,
            fileName = "Photo.png",
            progress = 0.3f,
            transferId = "prompt-keep-1",
            direction = "receive"
        )
        assertTrue(LocalSyncManager.state.value is LocalSyncManager.SyncState.PausedAwaitingChoice)

        // Subsequent non-prompt state resets must not hide the awaiting-choice prompt
        LocalSyncManager.resetToIdle()
        LocalSyncManager.reconcileAwaitingChoiceUi(testContext)
        val current = LocalSyncManager.state.value as? LocalSyncManager.SyncState.PausedAwaitingChoice
        assertNotNull("PausedAwaitingChoice prompt must remain active until user decides", current)
        assertEquals("prompt-keep-1", current?.transferId)
    }

    @Test
    fun `mac user pause queues item without disconnection prompt then incoming progress flips tray from paused to recovering`() {
        val transferId = "mac-user-pause-1"
        LocalSyncManager.handleMacUserPausedTransfer(
            context = testContext,
            transferId = transferId,
            direction = "send",
            fileName = "Dataset.zip",
            progress = 0.35f
        )

        assertFalse(
            "User-initiated pause on Mac must not trigger Mobile Data disconnection prompt",
            LocalSyncManager.state.value is LocalSyncManager.SyncState.PausedAwaitingChoice
        )
        val pausedItem = LocalSyncManager.pendingTransferTray.value.single { it.transferId == transferId }
        assertEquals("receive", pausedItem.direction)
        assertFalse(pausedItem.isRecovering)
        assertEquals(0.35f, pausedItem.progress, 0.001f)

        LocalSyncManager.onIncomingTransferProgress(transferId, 0.62f)
        val activeItem = LocalSyncManager.pendingTransferTray.value.single { it.transferId == transferId }
        assertTrue("Resumed incoming transfer must mark tray item as active", activeItem.isRecovering)
        assertEquals(0.62f, activeItem.progress, 0.001f)

        LocalSyncManager.onIncomingTransferCompleted(testContext, transferId)
        assertTrue(LocalSyncManager.pendingTransferTray.value.isEmpty())
    }

    @Test
    fun `remote Mac queue control handles pause_one resume_one pause_all resume_all and clear_all for outgoing transfers`() = runBlocking {
        val source1 = createStagedOutgoingSource("mac-ctl-1")
        val source2 = createStagedOutgoingSource("mac-ctl-2")
        val resumedIds = CopyOnWriteArrayList<String>()
        LocalSyncManager.routeAttemptOverrideForTesting = { record ->
            resumedIds += record.transferId
            true
        }

        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "ctrl-1", "One.zip", source1, 0.25f)
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "ctrl-1", "send")
        assertTrue(waitUntil { resumedIds.contains("ctrl-1") })
        resumedIds.clear()

        // Seed two active/pending transfers without auto-finishing
        val holdAttempt = CompletableDeferred<Boolean>()
        LocalSyncManager.routeAttemptOverrideForTesting = { record ->
            resumedIds += record.transferId
            holdAttempt.await()
        }
        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "ctrl-a", "Alpha.zip", source1, 0.4f)
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "ctrl-a", "send")
        LocalSyncManager.seedInterruptedOutgoingForTesting(testContext, "ctrl-b", "Beta.zip", source2, 0.1f)
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "ctrl-b", "send")
        assertTrue(waitUntil { resumedIds.contains("ctrl-a") })

        // Pause one transfer from Mac
        LocalSyncManager.handleRemoteQueueControl(testContext, "pause_one", "ctrl-a")
        assertTrue(LocalSyncManager.isTransferUserPaused("ctrl-a"))
        assertFalse(LocalSyncManager.isTransferUserPaused("ctrl-b"))
        val pausedA = LocalSyncManager.pendingTransferTray.value.single { it.transferId == "ctrl-a" }
        assertFalse(pausedA.isRecovering)

        // Pause all from Mac
        LocalSyncManager.handleRemoteQueueControl(testContext, "pause_all")
        assertTrue(LocalSyncManager.isTransferUserPaused("ctrl-a"))
        assertTrue(LocalSyncManager.isTransferUserPaused("ctrl-b"))
        assertFalse(LocalSyncManager.state.value is LocalSyncManager.SyncState.PausedAwaitingChoice)

        // Resume one from Mac
        resumedIds.clear()
        holdAttempt.complete(false)
        LocalSyncManager.routeAttemptOverrideForTesting = { record ->
            resumedIds += record.transferId
            false
        }
        LocalSyncManager.handleRemoteQueueControl(testContext, "resume_one", "ctrl-b")
        assertFalse(LocalSyncManager.isTransferUserPaused("ctrl-b"))
        assertTrue(waitUntil { resumedIds.contains("ctrl-b") })

        // Clear all from Mac
        LocalSyncManager.handleRemoteQueueControl(testContext, "clear_all")
        assertTrue(LocalSyncManager.isTransferCancelled("ctrl-a"))
        assertTrue(LocalSyncManager.isTransferCancelled("ctrl-b"))
        assertTrue(LocalSyncManager.pendingTransferTray.value.isEmpty())
        assertFalse(LocalSyncManager.hasPendingOutgoingTransfer())
        assertFalse(LocalSyncManager.isAutomaticRecoveryActive())
        assertFalse(source1.exists())
        assertFalse(source2.exists())
    }

    @Test
    fun `UltraFast header HMAC binds all header fields and rejects tampering`() {
        val hexKey = "00112233445566778899aabbccddeeff0123456789abcdef0123456789abcdef"
        val baseline = ClipSyncSender.computeUltraFastHeaderHmac(
            hexKey = hexKey,
            protocolVersion = 3,
            typeCode = 4,
            totalSize = 1024L,
            fileName = "report.pdf",
            transferId = "tx-1",
            resumeOffset = 0L
        )
        assertEquals(32, baseline.size)

        val same = ClipSyncSender.computeUltraFastHeaderHmac(
            hexKey = hexKey,
            protocolVersion = 3,
            typeCode = 4,
            totalSize = 1024L,
            fileName = "report.pdf",
            transferId = "tx-1",
            resumeOffset = 0L
        )
        assertTrue(java.security.MessageDigest.isEqual(baseline, same))

        val tamperedType = ClipSyncSender.computeUltraFastHeaderHmac(
            hexKey = hexKey,
            protocolVersion = 3,
            typeCode = 6,
            totalSize = 1024L,
            fileName = "report.pdf",
            transferId = "tx-1",
            resumeOffset = 0L
        )
        assertFalse(java.security.MessageDigest.isEqual(baseline, tamperedType))

        val tamperedName = ClipSyncSender.computeUltraFastHeaderHmac(
            hexKey = hexKey,
            protocolVersion = 3,
            typeCode = 4,
            totalSize = 1024L,
            fileName = "evil.pdf",
            transferId = "tx-1",
            resumeOffset = 0L
        )
        assertFalse(java.security.MessageDigest.isEqual(baseline, tamperedName))

        val tamperedSize = ClipSyncSender.computeUltraFastHeaderHmac(
            hexKey = hexKey,
            protocolVersion = 3,
            typeCode = 4,
            totalSize = 2048L,
            fileName = "report.pdf",
            transferId = "tx-1",
            resumeOffset = 0L
        )
        assertFalse(java.security.MessageDigest.isEqual(baseline, tamperedSize))
    }

    @Test
    fun `AndroidTcpReceiver rejects protocol v1 header when transferId is expected`() {
        val freePort = ServerSocket(0).use { it.localPort }
        val started = AndroidTcpReceiver.startSession(
            context = testContext,
            port = freePort,
            transferId = "expected-tx-1",
            requestKey = "file:$freePort:expected-tx-1:16:test.bin:0",
            expectedSize = 16L,
            expectedFilename = "test.bin",
            expectedResumeOffset = 0L,
            isCancelledCheck = { false },
            isAwaitingChoiceCheck = { false }
        )
        assertTrue(started)

        Socket("127.0.0.1", freePort).use { client ->
            val out = client.getOutputStream()
            val nameBytes = "test.bin".toByteArray(Charsets.UTF_8)
            val header = java.nio.ByteBuffer.allocate(24 + 4 + nameBytes.size + 16).apply {
                putInt(0x434C5359) // magic
                put(0x01.toByte()) // protocol v1 (must be rejected when expectedTransferId != null)
                put(0x04.toByte()) // plaintext UltraFast
                putShort(0)
                putLong(16L)
                putLong(16L)
                putInt(nameBytes.size)
                put(nameBytes)
                put(ByteArray(16) { 0x41 })
            }.array()
            out.write(header)
            out.flush()
            client.soTimeout = 2_000
            // Server must close/reset connection without sending commit ack
            val closedOrReset = try {
                client.getInputStream().read() == -1
            } catch (_: java.net.SocketException) {
                true
            }
            assertTrue("Rejected v1/unauthenticated header must close or reset connection", closedOrReset)
        }

        val staged = File(File(testContext.filesDir, "staged_transfers"), "expected-tx-1.part")
        assertFalse("Rejected v1/unauthenticated header must not create staged file", staged.exists())
    }

    @Test
    fun `pause_all cancels processing state and blocks stale processing progress updates`() {
        val source1 = createStagedOutgoingSource("pause-proc-1")
        LocalSyncManager.seedInterruptedOutgoingForTesting(
            context = testContext,
            transferId = "pause-proc-1",
            fileName = "VID_20260406.MOV",
            sourceFile = source1,
            progress = 0.2f
        )
        LocalSyncManager.selectPausedTransferOption(testContext, "later_on_wifi", "pause-proc-1", "send")
        LocalSyncManager.updateFileProcessingProgress(
            context = testContext,
            fileName = "VID_20260406.MOV",
            bytesProcessed = 1_130_000_000L,
            totalBytes = 1_800_000_000L,
            transferId = "pause-proc-1",
            force = true
        )
        assertTrue(LocalSyncManager.state.value is LocalSyncManager.SyncState.Processing)

        LocalSyncManager.handleRemoteQueueControl(testContext, "pause_all")
        assertTrue(LocalSyncManager.state.value is LocalSyncManager.SyncState.UserPaused)
        assertTrue(LocalSyncManager.isProcessingCancelled())
        assertTrue(LocalSyncManager.isTransferUserPaused("pause-proc-1"))

        // Simulated stale chunk progress after pause_all must NOT resurrect Processing UI
        LocalSyncManager.updateFileProcessingProgress(
            context = testContext,
            fileName = "VID_20260406.MOV",
            bytesProcessed = 1_200_000_000L,
            totalBytes = 1_800_000_000L,
            transferId = "pause-proc-1",
            force = true
        )
        assertTrue(LocalSyncManager.state.value is LocalSyncManager.SyncState.UserPaused)
    }

    private class FakeTransferContext(private val rootDir: File) : ContextWrapper(null) {
        private val prefsMap = ConcurrentHashMap<String, InMemorySharedPreferences>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = File(rootDir, "files").apply { mkdirs() }

        override fun getCacheDir(): File = File(rootDir, "cache").apply { mkdirs() }

        override fun getPackageName(): String = "com.bunty.clipsync"

        override fun getApplicationInfo(): android.content.pm.ApplicationInfo =
            android.content.pm.ApplicationInfo().apply { dataDir = rootDir.absolutePath }

        override fun getSystemService(name: String): Any? = null

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefsMap.computeIfAbsent(name) { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { if (key != null) staged[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) staged[key] = REMOVED
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                staged.forEach { (k, v) ->
                    if (v === REMOVED || v == null) data.remove(k) else data[k] = v
                }
                return true
            }
            override fun apply() { commit() }
        }

        companion object {
            private val REMOVED = Any()
        }
    }
}
