package prd.minecraft.suit.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger

class SuitTransactionContractUnitTest {

    private class FakeConnectionState(
        var commitFailure: SQLException? = null,
        var rollbackFailure: SQLException? = null
    ) {
        var commits: Int = 0
        var rollbacks: Int = 0
        var closes: Int = 0
        var closed: Boolean = false
    }

    private fun fakeConnection(state: FakeConnectionState): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "commit" -> {
                    state.commits++
                    state.commitFailure?.let { throw it }
                    null
                }
                "rollback" -> {
                    state.rollbacks++
                    state.rollbackFailure?.let { throw it }
                    null
                }
                "close" -> {
                    state.closes++
                    state.closed = true
                    null
                }
                "isClosed" -> state.closed
                "getAutoCommit" -> false
                "toString" -> "FakeConnection"
                "hashCode" -> System.identityHashCode(state)
                "equals" -> false
                else -> throw UnsupportedOperationException("Unexpected Connection method: ${method.name}")
            }
        } as Connection

    @Test
    fun `ADR-025 SuitTransaction commits once on normal return and skips commit after mid-block rollback`() {
        val commitState = FakeConnectionState()
        val result = DatabaseHandle.executeWithRetry({ fakeConnection(commitState) }) {
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(1, commitState.commits)
        assertEquals(0, commitState.rollbacks)
        assertEquals(1, commitState.closes)

        val rollbackState = FakeConnectionState()
        val rolledBackResult = DatabaseHandle.executeWithRetry({ fakeConnection(rollbackState) }) {
            rollback()
            "aborted"
        }
        assertEquals("aborted", rolledBackResult)
        assertEquals(0, rollbackState.commits, "Trailing commit must be skipped after explicit rollback()")
        assertEquals(1, rollbackState.rollbacks)
        assertEquals(1, rollbackState.closes)
    }

    @Test
    fun `ADR-025 executeWithRetry retries pre-commit SQLState 40001 up to MAX_TX_ATTEMPTS and never retries commit failures`() {
        val attempts = AtomicInteger(0)
        val states = mutableListOf<FakeConnectionState>()
        val succeeded = DatabaseHandle.executeWithRetry({
            FakeConnectionState().also { states.add(it) }.let(::fakeConnection)
        }) {
            if (attempts.incrementAndGet() < 3) {
                throw SQLException("could not serialize access", "40001")
            }
            "recovered"
        }
        assertEquals("recovered", succeeded)
        assertEquals(3, attempts.get())
        assertEquals(listOf(0, 0, 1), states.map { it.commits })
        assertEquals(listOf(1, 1, 0), states.map { it.rollbacks })

        // Exceeding MAX_TX_ATTEMPTS rethrows the 40001 SQLException
        val exhaustedAttempts = AtomicInteger(0)
        val exhausted = assertThrows(SQLException::class.java) {
            DatabaseHandle.executeWithRetry({ fakeConnection(FakeConnectionState()) }) {
                exhaustedAttempts.incrementAndGet()
                throw SQLException("persistent serialization failure", "40001")
            }
        }
        assertEquals("40001", exhausted.sqlState)
        assertEquals(DatabaseHandle.MAX_TX_ATTEMPTS, exhaustedAttempts.get())

        // Commit-time failure MUST NEVER retry even for 08006 or 40001 (prevents duplicate side effects on ambiguous commit)
        for (sqlState in listOf("08006", "40001")) {
            val commitAttempts = AtomicInteger(0)
            val err = assertThrows(SQLException::class.java) {
                DatabaseHandle.executeWithRetry({
                    fakeConnection(FakeConnectionState(commitFailure = SQLException("commit failure", sqlState)))
                }) {
                    commitAttempts.incrementAndGet()
                }
            }
            assertEquals(sqlState, err.sqlState)
            assertEquals(1, commitAttempts.get(), "Commit failure with SQLState $sqlState must never re-run block")
        }
    }

    @Test
    fun `ADR-025 executeWithRetry fails fast without retry on deterministic SQLStates, deadlocks, timeouts, and non-SQL throwables`() {
        val nonRetryableStates = listOf("23505", "23514", "23503", "40P01", "57014", "08006", "42601")
        for (state in nonRetryableStates) {
            assertFalse(
                DatabaseHandle.isRetryableTransactionFailure(SQLException("err", state)),
                "SQLState $state must not be retried"
            )
            val attempts = AtomicInteger(0)
            val connState = FakeConnectionState()
            assertThrows(SQLException::class.java) {
                DatabaseHandle.executeWithRetry({ fakeConnection(connState) }) {
                    attempts.incrementAndGet()
                    throw SQLException("deterministic/non-retryable", state)
                }
            }
            assertEquals(1, attempts.get(), "SQLState $state must execute exactly once")
            assertEquals(0, connState.commits)
            assertEquals(1, connState.rollbacks)
        }
        assertTrue(DatabaseHandle.isRetryableTransactionFailure(SQLException("serial", "40001")))
        assertTrue(
            DatabaseHandle.isRetryableTransactionFailure(
                RuntimeException("wrapped", SQLException("serial", "40001"))
            )
        )

        val runtimeAttempts = AtomicInteger(0)
        val runtimeState = FakeConnectionState()
        assertThrows(IllegalStateException::class.java) {
            DatabaseHandle.executeWithRetry({ fakeConnection(runtimeState) }) {
                runtimeAttempts.incrementAndGet()
                throw IllegalStateException("domain abort")
            }
        }
        assertEquals(1, runtimeAttempts.get())
        assertEquals(0, runtimeState.commits)
        assertEquals(1, runtimeState.rollbacks)
    }

    @Test
    fun `ADR-025 executeWithRetry rejects nested transactions on the same thread and preserves suppressed rollback failures`() {
        val outerState = FakeConnectionState()
        val nestedEx = assertThrows(IllegalStateException::class.java) {
            DatabaseHandle.executeWithRetry({ fakeConnection(outerState) }) {
                DatabaseHandle.executeWithRetry({ fakeConnection(FakeConnectionState()) }) {}
            }
        }
        assertTrue(nestedEx.message!!.contains("Nested DatabaseHandle.dbQuery"))
        assertEquals(0, outerState.commits)
        assertEquals(1, outerState.rollbacks)

        // ThreadLocal depth must be cleaned up after exception so subsequent transactions succeed.
        val followUpState = FakeConnectionState()
        assertEquals("clean", DatabaseHandle.executeWithRetry({ fakeConnection(followUpState) }) { "clean" })
        assertEquals(1, followUpState.commits)

        // Rollback SQLException is attached as suppressed on the primary cause.
        val primary = IllegalArgumentException("primary failure")
        val rollbackErr = SQLException("rollback failed", "08003")
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            DatabaseHandle.executeWithRetry({
                fakeConnection(FakeConnectionState(rollbackFailure = rollbackErr))
            }) {
                throw primary
            }
        }
        assertSame(primary, thrown)
        assertEquals(1, thrown.suppressed.size)
        assertSame(rollbackErr, thrown.suppressed[0])
    }
}
