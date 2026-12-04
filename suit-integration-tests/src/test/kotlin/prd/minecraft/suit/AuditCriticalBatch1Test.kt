package prd.minecraft.suit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.core.SuitBootstrapOutcome
import prd.minecraft.suit.core.SuitCoreRuntime
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AuditCriticalBatch1Test {

    @Test
    fun `C-01 INV-THR-001 INV-CONS-006 shutdown drain pumps chained server tasks and IO completions`() {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverQueue = ConcurrentLinkedQueue<Runnable>()
        val stagesCompleted = AtomicInteger(0)
        val finalIoCompleted = AtomicBoolean(false)

        try {
            // Simulate an in-flight DB reservation that bounces to server.execute, which in turn launches
            // a chained IO completion (e.g., finishItemDelivery / finishSuitDelivery / createFallbackItemSettlement),
            // which bounces once more to server.execute and then launches a final IO audit task.
            testScope.launch {
                delay(15L)
                stagesCompleted.incrementAndGet()
                serverQueue.add(Runnable {
                    stagesCompleted.incrementAndGet()
                    testScope.launch {
                        delay(20L)
                        stagesCompleted.incrementAndGet()
                        serverQueue.add(Runnable {
                            stagesCompleted.incrementAndGet()
                            testScope.launch {
                                delay(15L)
                                finalIoCompleted.set(true)
                            }
                        })
                    }
                })
            }

            val drainedCleanly = SuitCoreRuntime.drainIoAndServerTasksForShutdown(
                scope = testScope,
                pollServerTask = {
                    val task = serverQueue.poll() ?: return@drainIoAndServerTasksForShutdown false
                    task.run()
                    true
                },
                timeoutMs = 2_000L,
                sliceMs = 10L
            )

            assertTrue(drainedCleanly, "Shutdown drain must finish chained server.execute <-> ioScope tasks cleanly")
            assertEquals(4, stagesCompleted.get(), "All 4 chained IO/server stages must execute before shutdown")
            assertTrue(finalIoCompleted.get(), "Final chained IO DB persistence task must complete before DB shutdown")
            assertTrue(serverQueue.isEmpty(), "Server task queue must be empty after drain")
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `C-01 BazaarCoordinator clearInFlightForShutdown clears stale in-flight players`() {
        val playerA = UUID.randomUUID()
        val playerB = UUID.randomUUID()
        try {
            assertTrue(BazaarCoordinator.tryAcquireInFlight(playerA))
            assertTrue(BazaarCoordinator.tryAcquireInFlight(playerB))
            assertTrue(BazaarCoordinator.isPlayerInFlight(playerA))

            BazaarCoordinator.clearInFlightForShutdown()

            assertFalse(BazaarCoordinator.isPlayerInFlight(playerA))
            assertFalse(BazaarCoordinator.isPlayerInFlight(playerB))
            assertTrue(BazaarCoordinator.tryAcquireInFlight(playerA))
        } finally {
            BazaarCoordinator.clearInFlightForTest()
        }
    }

    @Test
    fun `C-02 INV-ZONE-001 PROD bootstrap failure fails closed and invokes server halt instead of fail-open`() = runBlocking {
        // 1. DB connection / Flyway exception must NOT be swallowed silently by SupervisorJob.
        val dbFailOutcome = SuitCoreRuntime.executeDatabaseBootstrap(
            prodMode = true,
            openHandle = { throw IllegalStateException("Simulated Flyway migration error") }
        )
        assertTrue(dbFailOutcome is SuitBootstrapOutcome.Failed, "DB/Flyway failure must surface as Failed outcome")

        val haltCalledOnDbFail = AtomicBoolean(false)
        assertThrows(IllegalStateException::class.java) {
            SuitCoreRuntime.awaitBootstrapBeforeStart(
                deferred = CompletableDeferred(dbFailOutcome),
                prodMode = true,
                onProdFailure = { haltCalledOnDbFail.set(true) }
            )
        }
        assertTrue(haltCalledOnDbFail.get(), "PROD DB failure must invoke server halt (fail-closed)")

        // 2. Timeout awaiting bootstrap in PROD must also fail-closed and halt.
        val neverFinishesScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val haltCalledOnTimeout = AtomicBoolean(false)
        try {
            val slowDeferred = neverFinishesScope.async {
                delay(5_000L)
                SuitBootstrapOutcome.Ready
            }
            assertThrows(IllegalStateException::class.java) {
                SuitCoreRuntime.awaitBootstrapBeforeStart(
                    deferred = slowDeferred,
                    prodMode = true,
                    timeoutMs = 50L,
                    onProdFailure = { haltCalledOnTimeout.set(true) }
                )
            }
            assertTrue(haltCalledOnTimeout.get(), "PROD bootstrap timeout must invoke server halt (fail-closed)")
        } finally {
            neverFinishesScope.cancel()
        }

        // 3. DEV mode with unconfigured DB gracefully returns DisabledInDev without halting.
        val devOutcome = SuitCoreRuntime.executeDatabaseBootstrap(
            prodMode = false,
            openHandle = { null }
        )
        assertEquals(SuitBootstrapOutcome.DisabledInDev, devOutcome)
        val awaitedDev = SuitCoreRuntime.awaitBootstrapBeforeStart(
            deferred = CompletableDeferred(devOutcome),
            prodMode = false
        )
        assertEquals(SuitBootstrapOutcome.DisabledInDev, awaitedDev)
    }
}
