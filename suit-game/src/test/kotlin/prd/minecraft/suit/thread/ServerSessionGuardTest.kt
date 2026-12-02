package prd.minecraft.suit.thread

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ServerSessionGuardTest {
    private class DummySession(val sessionTag: String)

    private class HarnessRuntime(
        private val executor: ExecutorService,
        private val serverThreadRef: AtomicReference<Thread?>
    ) : ServerSessionRuntime<DummySession> {
        val sessions = ConcurrentHashMap<UUID, DummySession>()

        override fun isOnServerThread(): Boolean = Thread.currentThread() === serverThreadRef.get()

        override fun executeOnServer(task: () -> Unit) {
            executor.execute(task)
        }

        override fun activeSession(playerUuid: UUID): DummySession? = sessions[playerUuid]
    }

    private lateinit var serverExecutor: ExecutorService
    private val serverThreadRef = AtomicReference<Thread?>(null)
    private lateinit var runtime: HarnessRuntime

    @BeforeEach
    fun setUp() {
        ServerSessionGuard.clearServerThread()
        serverExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Test-MC-Server-Thread")
        }
        val ready = CountDownLatch(1)
        serverExecutor.execute {
            val thread = Thread.currentThread()
            serverThreadRef.set(thread)
            ServerSessionGuard.bindServerThread(thread)
            ready.countDown()
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        runtime = HarnessRuntime(serverExecutor, serverThreadRef)
    }

    @AfterEach
    fun tearDown() {
        ServerSessionGuard.clearServerThread()
        serverExecutor.shutdownNow()
        serverExecutor.awaitTermination(5, TimeUnit.SECONDS)
    }

    @Test
    fun `INV-THR-001 checkNotOnBoundServerThread rejects synchronous call on bound server thread and allows IO threads`() {
        val serverThreadViolation = AtomicReference<Throwable?>(null)
        val serverLatch = CountDownLatch(1)
        serverExecutor.execute {
            try {
                ServerSessionGuard.checkNotOnBoundServerThread("DatabaseHandle.dbQuery")
            } catch (t: Throwable) {
                serverThreadViolation.set(t)
            } finally {
                serverLatch.countDown()
            }
        }
        assertTrue(serverLatch.await(5, TimeUnit.SECONDS))
        assertTrue(serverThreadViolation.get() is IllegalStateException)
        assertTrue(serverThreadViolation.get()?.message?.contains("INV-THR-001") == true)

        runBlocking(Dispatchers.IO) {
            ServerSessionGuard.checkNotOnBoundServerThread("DatabaseHandle.dbQuery")
        }
    }

    @Test
    fun `INV-THR-002 requireServerThread rejects off-thread calls and runOnValidatedSession executes strictly on server thread`() {
        val offThreadError = assertThrows(IllegalStateException::class.java) {
            ServerSessionGuard.requireServerThread(runtime, "inventoryMutation")
        }
        assertTrue(offThreadError.message?.contains("INV-THR-002") == true)

        val playerUuid = UUID.randomUUID()
        val session = DummySession("session-1")
        runtime.sessions[playerUuid] = session

        val executedOnServerThread = AtomicBoolean(false)
        val executedThreadName = AtomicReference<String?>(null)
        val done = CountDownLatch(1)

        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, session) { active ->
            assertTrue(active === session)
            executedOnServerThread.set(runtime.isOnServerThread())
            executedThreadName.set(Thread.currentThread().name)
            done.countDown()
        }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(executedOnServerThread.get())
        assertEquals("Test-MC-Server-Thread", executedThreadName.get())
    }

    @Test
    fun `INV-THR-003 runOnValidatedSession suppresses callback on disconnect and on same-UUID session replacement`() {
        val playerUuid = UUID.randomUUID()
        val originalSession = DummySession("original")
        runtime.sessions[playerUuid] = originalSession

        // Disconnect case: remove active session before server task executes.
        val serverPaused = CountDownLatch(1)
        val resumeServer = CountDownLatch(1)
        serverExecutor.execute {
            serverPaused.countDown()
            resumeServer.await(5, TimeUnit.SECONDS)
        }
        assertTrue(serverPaused.await(5, TimeUnit.SECONDS))

        val disconnectedCallbackRan = AtomicBoolean(false)
        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, originalSession) {
            disconnectedCallbackRan.set(true)
        }
        runtime.sessions.remove(playerUuid)
        resumeServer.countDown()

        val flushDisconnect = CountDownLatch(1)
        serverExecutor.execute { flushDisconnect.countDown() }
        assertTrue(flushDisconnect.await(5, TimeUnit.SECONDS))
        assertFalse(disconnectedCallbackRan.get())

        // Same-UUID reconnect replacement: replace with a brand new session instance.
        val pauseReconnect = CountDownLatch(1)
        val resumeReconnect = CountDownLatch(1)
        serverExecutor.execute {
            pauseReconnect.countDown()
            resumeReconnect.await(5, TimeUnit.SECONDS)
        }
        assertTrue(pauseReconnect.await(5, TimeUnit.SECONDS))

        val staleCallbackRan = AtomicBoolean(false)
        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, originalSession) {
            staleCallbackRan.set(true)
        }
        val reconnectedSession = DummySession("reconnected")
        runtime.sessions[playerUuid] = reconnectedSession
        resumeReconnect.countDown()

        val flushReconnect = CountDownLatch(1)
        serverExecutor.execute { flushReconnect.countDown() }
        assertTrue(flushReconnect.await(5, TimeUnit.SECONDS))
        assertFalse(staleCallbackRan.get())

        // Reconnected session itself still executes normally.
        val reconnectedRan = AtomicBoolean(false)
        val doneNew = CountDownLatch(1)
        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, reconnectedSession) { active ->
            reconnectedRan.set(active === reconnectedSession)
            doneNew.countDown()
        }
        assertTrue(doneNew.await(5, TimeUnit.SECONDS))
        assertTrue(reconnectedRan.get())
    }

    @Test
    fun `INV-THR-002 and INV-THR-003 runWithSessionCheck executes valid branch only for identical session object on server thread`() {
        val playerUuid = UUID.randomUUID()
        val sessionA = DummySession("A")
        val sessionB = DummySession("B")
        runtime.sessions[playerUuid] = sessionB

        val invalidResult = AtomicReference<String?>(null)
        val invalidValidFlag = AtomicBoolean(true)
        val invalidRanOnServer = AtomicBoolean(false)
        val invalidDone = CountDownLatch(1)

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = sessionA,
            onValidSession = { "VALID" },
            onInvalidSession = {
                invalidRanOnServer.set(runtime.isOnServerThread())
                "INVALID"
            }
        ) { valid, result ->
            invalidValidFlag.set(valid)
            invalidResult.set(result)
            invalidDone.countDown()
        }

        assertTrue(invalidDone.await(5, TimeUnit.SECONDS))
        assertFalse(invalidValidFlag.get())
        assertTrue(invalidRanOnServer.get())
        assertEquals("INVALID", invalidResult.get())

        val validResult = AtomicReference<String?>(null)
        val validFlag = AtomicBoolean(false)
        val validRanOnServer = AtomicBoolean(false)
        val validDone = CountDownLatch(1)

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = sessionB,
            onValidSession = { active ->
                validRanOnServer.set(runtime.isOnServerThread())
                active.sessionTag
            },
            onInvalidSession = { "INVALID" }
        ) { valid, result ->
            validFlag.set(valid)
            validResult.set(result)
            validDone.countDown()
        }

        assertTrue(validDone.await(5, TimeUnit.SECONDS))
        assertTrue(validFlag.get())
        assertTrue(validRanOnServer.get())
        assertEquals("B", validResult.get())
    }
}

