package prd.minecraft.suit.thread

import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction over a server execution and active-session registry so INV-THR-002 and INV-THR-003
 * can be enforced identically in production Minecraft and in deterministic test harnesses.
 */
interface ServerSessionRuntime<S : Any> {
    fun isOnServerThread(): Boolean
    fun executeOnServer(task: () -> Unit)
    fun activeSession(playerUuid: UUID): S?
}

/**
 * Runtime enforcement for server/IO thread boundaries and session revalidation (INV-THR-001 ~ 003).
 */
object ServerSessionGuard {
    private val boundServerThread = AtomicReference<Thread?>(null)

    fun bindServerThread(thread: Thread) {
        boundServerThread.set(thread)
    }

    fun clearServerThread() {
        boundServerThread.set(null)
    }

    fun boundServerThreadOrNull(): Thread? = boundServerThread.get()

    /**
     * Guards against synchronous PostgreSQL execution on the Minecraft server thread (INV-THR-001).
     */
    fun checkNotOnBoundServerThread(operation: String) {
        if (boundServerThread.get() === Thread.currentThread()) {
            throw IllegalStateException(
                "INV-THR-001 violation: $operation must not be invoked on the Minecraft server thread"
            )
        }
    }

    /**
     * Verifies that game/inventory/session state access runs on the server thread (INV-THR-002).
     */
    fun <S : Any> requireServerThread(runtime: ServerSessionRuntime<S>, operation: String) {
        if (!runtime.isOnServerThread()) {
            throw IllegalStateException(
                "INV-THR-002 violation: $operation must execute on the server thread"
            )
        }
    }

    /**
     * Revalidates exact session object identity on the server thread (INV-THR-003).
     */
    fun <S : Any> isSameActiveSession(
        runtime: ServerSessionRuntime<S>,
        playerUuid: UUID,
        expectedSession: S
    ): Boolean {
        requireServerThread(runtime, "isSameActiveSession")
        return runtime.activeSession(playerUuid) === expectedSession
    }

    /**
     * Dispatches [block] onto the server thread and executes it only if [expectedSession] is still
     * the active session for [playerUuid] (INV-THR-002, INV-THR-003).
     */
    fun <S : Any> runOnValidatedSession(
        runtime: ServerSessionRuntime<S>,
        playerUuid: UUID,
        expectedSession: S,
        block: (S) -> Unit
    ) {
        runtime.executeOnServer {
            if (isSameActiveSession(runtime, playerUuid, expectedSession)) {
                block(expectedSession)
            }
        }
    }

    /**
     * Convenience overload for Minecraft [ServerPlayer] sessions (`INV-THR-002`, `INV-THR-003`).
     */
    fun runOnValidatedPlayer(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        block: (ServerPlayer) -> Unit
    ) {
        runOnValidatedSession(
            runtime = minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expectedPlayer,
            block = block
        )
    }

    /**
     * Dispatches onto the server thread, checks [expectedSession] identity, invokes [onValidSession]
     * or [onInvalidSession], and passes `(validSession, result)` to [onResult].
     */
    fun <S : Any, R> runWithSessionCheck(
        runtime: ServerSessionRuntime<S>,
        playerUuid: UUID,
        expectedSession: S,
        onValidSession: (S) -> R,
        onInvalidSession: () -> R,
        onResult: (validSession: Boolean, result: R) -> Unit
    ) {
        runtime.executeOnServer {
            val valid = isSameActiveSession(runtime, playerUuid, expectedSession)
            val result = if (valid) onValidSession(expectedSession) else onInvalidSession()
            onResult(valid, result)
        }
    }

    /**
     * Pure deterministic player session liveness predicate (`C-7`, `INV-THR-003`).
     * Rejects players on the death screen (`!isAlive || isDeadOrDying`), disconnected, or removed,
     * preventing async Bazaar/Suit/Armory deliveries from inserting items into a discarded corpse inventory.
     */
    fun isLivePlayerSession(
        isAlive: Boolean,
        isDeadOrDying: Boolean,
        hasDisconnected: Boolean,
        isRemoved: Boolean
    ): Boolean = isAlive && !isDeadOrDying && !hasDisconnected && !isRemoved

    fun isLivePlayer(player: ServerPlayer): Boolean = isLivePlayerSession(
        isAlive = player.isAlive,
        isDeadOrDying = player.isDeadOrDying,
        hasDisconnected = player.hasDisconnected(),
        isRemoved = player.isRemoved
    )

    @Volatile
    private var cachedRuntimeServer: MinecraftServer? = null

    @Volatile
    private var cachedRuntime: ServerSessionRuntime<ServerPlayer>? = null

    fun minecraftRuntime(server: MinecraftServer): ServerSessionRuntime<ServerPlayer> {
        val current = cachedRuntime
        if (cachedRuntimeServer === server && current != null) {
            return current
        }
        val created = object : ServerSessionRuntime<ServerPlayer> {
            override fun isOnServerThread(): Boolean = server.isSameThread

            override fun executeOnServer(task: () -> Unit) {
                server.execute {
                    boundServerThread.compareAndSet(null, Thread.currentThread())
                    task()
                }
            }

            override fun activeSession(playerUuid: UUID): ServerPlayer? =
                server.playerList.getPlayer(playerUuid)?.takeIf(::isLivePlayer)
        }
        cachedRuntime = created
        cachedRuntimeServer = server
        return created
    }
}
