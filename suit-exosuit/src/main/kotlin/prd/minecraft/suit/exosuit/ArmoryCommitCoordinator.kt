package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.thread.ServerSessionRuntime
import java.util.UUID

data class PayloadInsertOutcome(
    val insertedEntries: Int,
    val remainingEntries: List<ArmoryDeliveryItemEntry>
)

/**
 * Abstraction bridging server-thread inventory insertion and UI notifications so [ArmoryCommitCoordinator]
 * executes identically in live Minecraft (`SuitArmoryGui`) and in deterministic PostgreSQL integration tests.
 */
interface ArmorySessionDeliveryAdapter<S : Any> {
    fun insertSuitReservation(session: S, reservation: SuitDeliveryReservation): Boolean
    fun insertDeliveryPayload(session: S, payload: ArmoryDeliveryPayload): PayloadInsertOutcome
    fun returnEscrowedItems(session: S, drained: EscrowDrainResult): ArmoryDeliveryPayload
    fun onUiFeedback(session: S, message: String, isError: Boolean = false, isWarning: Boolean = false)
    fun onCommitFinished(session: S, shouldCloseGui: Boolean)
}

/**
 * Coordinates atomic Armory Workbench commits across the server thread and PostgreSQL (`SuitCoreRuntime.ioScope`).
 *
 * Guarantees (`INV-THR-001 ~ 003`, `INV-CORE-ONCE`, `INV-PART-CONSERVATION`, `INV-CNC-003 ~ 005`, `INV-INST-004`):
 * - Transitions [ArmoryWorkbenchSession] `EDITING -> COMMITTING` synchronously on the server thread before I/O.
 * - Executes `NEW_ASSEMBLY` (`assembleSuitFromCoreAndReserve`) and `TUNE_EXISTING` (`tuneExistingSuitWithDelivery`)
 *   each in a SINGLE PostgreSQL transaction with initial `DELIVERING` reservation + idempotency key.
 * - Revalidates exact session identity via [ServerSessionGuard.runWithSessionCheck] on EVERY outcome.
 * - On disconnect or full inventory after DB commit, transitions/splits delivery into `AVAILABLE` for `/suit claim`
 *   while purging workbench escrow (zero duplication, zero item loss, zero ground drop).
 * - On ambiguous DB exceptions, verifies commit state by `commitId` before releasing escrow; never blindly
 *   returns items when DB state is unreachable (`INV-CNC-005`).
 */
class ArmoryCommitCoordinator<S : Any>(
    private val armoryService: SuitArmoryService,
    private val suitService: SuitService,
    private val runtime: ServerSessionRuntime<S>,
    private val adapter: ArmorySessionDeliveryAdapter<S>,
    private val scope: CoroutineScope = SuitCoreRuntime.ioScope,
    private val beforeDbCommit: (suspend () -> Unit)? = null,
    private val afterDbCommitBeforeSessionCheck: (suspend () -> Unit)? = null
) {
    /**
     * Starts an asynchronous commit from the server thread.
     * Returns the launched [Job], or `null` if the session was not in `EDITING` state.
     */
    fun submitCommit(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        plan: WorkbenchCommitPlan
    ): Job? {
        ServerSessionGuard.requireServerThread(runtime, "ArmoryCommitCoordinator.submitCommit")
        if (SuitCoreRuntime.isShuttingDown) {
            adapter.onUiFeedback(expectedSession, "[Suit Armory] 서버 종료 중이므로 조립/튜닝을 진행할 수 없습니다.", isError = true)
            return null
        }
        if (!workbench.beginCommit(plan.commitId)) {
            return null
        }

        return scope.launch {
            when (plan.mode) {
                WorkbenchCommitPlan.Mode.NEW_ASSEMBLY -> executeNewAssembly(playerUuid, expectedSession, workbench, plan)
                WorkbenchCommitPlan.Mode.TUNE_EXISTING -> executeTuneExisting(playerUuid, expectedSession, workbench, plan)
            }
        }
    }

    /**
     * Safely delivers a reserved `armory_deliveries` package (e.g. from `/suit core buy` or `/suit claim`)
     * with session revalidation and partial-overflow splitting into child `AVAILABLE` rows.
     */
    fun deliverReservedArmoryPackage(
        playerUuid: UUID,
        expectedSession: S,
        reservation: ArmoryDeliveryReservation,
        onComplete: ((validSession: Boolean, deliveredCount: Int, remainingCount: Int) -> Unit)? = null
    ) {
        // C-01 defense-in-depth: during shutdown, release DELIVERING -> AVAILABLE directly on IO scope without server.execute bounce.
        if (SuitCoreRuntime.isShuttingDown) {
            scope.launch {
                try {
                    armoryService.finishArmoryDelivery(
                        deliveryId = reservation.deliveryId,
                        deliveryToken = reservation.deliveryToken,
                        deliveredEntries = 0,
                        remainingPayload = reservation.payload
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishArmoryDelivery shutdown release failed (deliveryId={}, token={})",
                        reservation.deliveryId, reservation.deliveryToken, ex
                    )
                } finally {
                    onComplete?.invoke(false, 0, reservation.payload.items.size)
                }
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            onValidSession = { active ->
                if (SuitCoreRuntime.isShuttingDown) {
                    PayloadInsertOutcome(0, reservation.payload.items)
                } else {
                    adapter.insertDeliveryPayload(active, reservation.payload)
                }
            },
            onInvalidSession = {
                PayloadInsertOutcome(0, reservation.payload.items)
            }
        ) { validSession, outcome ->
            scope.launch {
                val remainderPayload = outcome.remainingEntries.takeIf { it.isNotEmpty() }
                    ?.let { ArmoryDeliveryPayload(it) }
                try {
                    armoryService.finishArmoryDelivery(
                        deliveryId = reservation.deliveryId,
                        deliveryToken = reservation.deliveryToken,
                        deliveredEntries = outcome.insertedEntries,
                        remainingPayload = remainderPayload
                    )
                } catch (ex: CancellationException) {
                    onComplete?.invoke(false, outcome.insertedEntries, outcome.remainingEntries.size)
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishArmoryDelivery failed after inserted={} remaining={} (deliveryId={}, token={})",
                        outcome.insertedEntries, outcome.remainingEntries.size, reservation.deliveryId, reservation.deliveryToken, ex
                    )
                }
                if (onComplete != null) {
                    if (validSession && !SuitCoreRuntime.isShuttingDown) {
                        ServerSessionGuard.runWithSessionCheck(
                            runtime = runtime,
                            playerUuid = playerUuid,
                            expectedSession = expectedSession,
                            onValidSession = {
                                onComplete(true, outcome.insertedEntries, outcome.remainingEntries.size)
                                true
                            },
                            onInvalidSession = {
                                onComplete(false, outcome.insertedEntries, outcome.remainingEntries.size)
                                false
                            }
                        ) { _, _ -> }
                    } else {
                        onComplete(false, outcome.insertedEntries, outcome.remainingEntries.size)
                    }
                }
            }
        }
    }

    private suspend fun executeNewAssembly(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        plan: WorkbenchCommitPlan
    ) {
        val coreUuid = requireNotNull(plan.coreUuid) { "NEW_ASSEMBLY requires coreUuid" }
        val assembled: AssembledSuitReservation? = try {
            beforeDbCommit?.invoke()
            armoryService.assembleSuitFromCoreAndReserve(
                assemblerUuid = playerUuid,
                coreUuid = coreUuid,
                assembly = plan.assembly,
                idempotencyKey = plan.commitId
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("Armory NEW_ASSEMBLY DB call failed (player={}, core={}, commitId={})", playerUuid, coreUuid, plan.commitId, ex)
            handleAmbiguousNewAssemblyError(playerUuid, expectedSession, workbench, plan, coreUuid)
            return
        }

        if (assembled == null) {
            handleDefinitiveRollback(
                playerUuid = playerUuid,
                expectedSession = expectedSession,
                workbench = workbench,
                reasonMessage = "[Suit Armory] 코어가 이미 사용되었거나 조립할 수 없습니다. 투입 아이템을 보존했습니다."
            )
            return
        }

        // DB transaction is DEFINITIVELY COMMITTED from this line onward.
        // Even if any post-commit hook or dispatch throws, escrow MUST be purged and suit released to AVAILABLE.
        try {
            afterDbCommitBeforeSessionCheck?.invoke()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error(
                "Post-commit delivery handoff failed for assembled suit {} (commitId={}); releasing to AVAILABLE for /suit claim",
                assembled.suit.suitUuid, plan.commitId, ex
            )
            finalizePostCommitAssemblyFallback(playerUuid, expectedSession, workbench, assembled)
            return
        }

        // H-09: During shutdown, release DELIVERING -> AVAILABLE directly on IO without server-thread bounce.
        if (SuitCoreRuntime.isShuttingDown) {
            finalizePostCommitAssemblyFallback(playerUuid, expectedSession, workbench, assembled)
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            onValidSession = { active ->
                workbench.markCommitted()
                if (SuitCoreRuntime.isShuttingDown) {
                    false
                } else {
                    adapter.insertSuitReservation(active, assembled.reservation)
                }
            },
            onInvalidSession = {
                workbench.markCommitted()
                false
            }
        ) { validSession, delivered ->
            scope.launch {
                try {
                    suitService.finishSuitDelivery(
                        suitUuid = assembled.reservation.suitUuid,
                        deliveryToken = assembled.reservation.deliveryToken,
                        delivered = delivered
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishSuitDelivery failed after delivered={} (suitUuid={}, token={})",
                        delivered, assembled.reservation.suitUuid, assembled.reservation.deliveryToken, ex
                    )
                }
                if (validSession && !SuitCoreRuntime.isShuttingDown) {
                    ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, expectedSession) { active ->
                        val shortId = assembled.suit.suitUuid.toString().take(8)
                        if (delivered) {
                            adapter.onUiFeedback(
                                active,
                                "[Suit Armory] ${plan.assembly.displayName} 조립 및 지급 완료! (UUID: $shortId)"
                            )
                        } else {
                            adapter.onUiFeedback(
                                active,
                                "[Suit Armory] 조립 완료! 인벤토리 부족으로 보관 중이니 `/suit claim`으로 수령하세요. (UUID: $shortId)",
                                isWarning = true
                            )
                        }
                        adapter.onCommitFinished(active, shouldCloseGui = true)
                    }
                }
            }
        }
    }

    private suspend fun executeTuneExisting(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        plan: WorkbenchCommitPlan
    ) {
        val suitUuid = requireNotNull(plan.existingSuitUuid) { "TUNE_EXISTING requires existingSuitUuid" }
        val deliveryPayload = ArmoryDeliveryPayload.fromTunePlan(plan)

        val tuneResult: SuitTuneWithDeliveryResult = try {
            beforeDbCommit?.invoke()
            armoryService.tuneExistingSuitWithDelivery(
                actorUuid = playerUuid,
                suitUuid = suitUuid,
                updatedAssembly = plan.assembly,
                tuningFeeCoins = plan.tuningFeeCoins,
                deliveryPayload = deliveryPayload,
                idempotencyKey = plan.commitId,
                expectedTuningCount = plan.existingCarrier?.tuningCount
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("Armory TUNE_EXISTING DB call failed (player={}, suit={}, commitId={})", playerUuid, suitUuid, plan.commitId, ex)
            handleAmbiguousTuneError(playerUuid, expectedSession, workbench, plan)
            return
        }

        when (tuneResult) {
            is SuitTuneWithDeliveryResult.InsufficientFunds -> {
                handleDefinitiveRollback(
                    playerUuid = playerUuid,
                    expectedSession = expectedSession,
                    workbench = workbench,
                    reasonMessage = "[Suit Armory] 튜닝 수수료가 부족합니다. (필요: ${tuneResult.required}, 보유: ${tuneResult.currentBalance})"
                )
                return
            }
            SuitTuneWithDeliveryResult.Sealed -> {
                handleDefinitiveRollback(
                    playerUuid = playerUuid,
                    expectedSession = expectedSession,
                    workbench = workbench,
                    reasonMessage = "[Suit Armory] 영구 봉인된 슈트는 튜닝할 수 없습니다."
                )
                return
            }
            is SuitTuneWithDeliveryResult.StaleCarrierVersion -> {
                handleDefinitiveRollback(
                    playerUuid = playerUuid,
                    expectedSession = expectedSession,
                    workbench = workbench,
                    reasonMessage = "[Suit Armory] 구버전 슈트 캐리어입니다 (기대 튜닝 #${tuneResult.expectedTuningCount}, 서버 #${tuneResult.actualTuningCount}). 최신 슈트로 다시 시도하세요."
                )
                return
            }
            SuitTuneWithDeliveryResult.NotFoundOrDestroyed -> {
                handleDefinitiveRollback(
                    playerUuid = playerUuid,
                    expectedSession = expectedSession,
                    workbench = workbench,
                    reasonMessage = "[Suit Armory] 이미 파괴되었거나 존재하지 않는 슈트입니다."
                )
                return
            }
            is SuitTuneWithDeliveryResult.Success -> {
                // DB transaction is DEFINITIVELY COMMITTED from this line onward.
                try {
                    afterDbCommitBeforeSessionCheck?.invoke()
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "Post-commit delivery handoff failed for tuned suit {} (deliveryId={}); releasing to AVAILABLE",
                        suitUuid, tuneResult.delivery.deliveryId, ex
                    )
                    finalizePostCommitTuneFallback(playerUuid, expectedSession, workbench, tuneResult)
                    return
                }

                // H-09: During shutdown, release DELIVERING -> AVAILABLE directly on IO without server-thread bounce.
                if (SuitCoreRuntime.isShuttingDown) {
                    finalizePostCommitTuneFallback(playerUuid, expectedSession, workbench, tuneResult)
                    return
                }

                ServerSessionGuard.runWithSessionCheck(
                    runtime = runtime,
                    playerUuid = playerUuid,
                    expectedSession = expectedSession,
                    onValidSession = { active ->
                        workbench.markCommitted()
                        if (SuitCoreRuntime.isShuttingDown) {
                            PayloadInsertOutcome(0, tuneResult.delivery.payload.items)
                        } else {
                            adapter.insertDeliveryPayload(active, tuneResult.delivery.payload)
                        }
                    },
                    onInvalidSession = {
                        workbench.markCommitted()
                        PayloadInsertOutcome(0, tuneResult.delivery.payload.items)
                    }
                ) { validSession, outcome ->
                    scope.launch {
                        val remainderPayload = outcome.remainingEntries.takeIf { it.isNotEmpty() }
                            ?.let { ArmoryDeliveryPayload(it) }
                        try {
                            armoryService.finishArmoryDelivery(
                                deliveryId = tuneResult.delivery.deliveryId,
                                deliveryToken = tuneResult.delivery.deliveryToken,
                                deliveredEntries = outcome.insertedEntries,
                                remainingPayload = remainderPayload
                            )
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error(
                                "CRITICAL: finishArmoryDelivery failed after tune commit (deliveryId={}, token={}, inserted={})",
                                tuneResult.delivery.deliveryId, tuneResult.delivery.deliveryToken, outcome.insertedEntries, ex
                            )
                        }
                        if (validSession && !SuitCoreRuntime.isShuttingDown) {
                            ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, expectedSession) { active ->
                                val destroyedMsg = if (plan.destroyedOnRemovePartIds.isNotEmpty()) {
                                    " (탈착 소각: ${plan.destroyedOnRemovePartIds.joinToString(", ")})"
                                } else ""
                                if (outcome.remainingEntries.isEmpty()) {
                                    adapter.onUiFeedback(
                                        active,
                                        "[Suit Armory] 슈트 재튜닝 #${tuneResult.updatedSuit.tuningCount} 완료! (-${tuneResult.feePaid} 코인, 회수 부품 ${plan.recoveredPartDefinitions.size}개)$destroyedMsg"
                                    )
                                } else {
                                    adapter.onUiFeedback(
                                        active,
                                        "[Suit Armory] 슈트 재튜닝 #${tuneResult.updatedSuit.tuningCount} 완료! 인벤토리 부족분 ${outcome.remainingEntries.size}개는 안전 보관 중이니 `/suit claim`으로 수령하세요.$destroyedMsg",
                                        isWarning = true
                                    )
                                }
                                adapter.onCommitFinished(active, shouldCloseGui = true)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun finalizePostCommitAssemblyFallback(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        assembled: AssembledSuitReservation
    ) {
        try {
            suitService.finishSuitDelivery(
                suitUuid = assembled.reservation.suitUuid,
                deliveryToken = assembled.reservation.deliveryToken,
                delivered = false
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error(
                "CRITICAL: failed to release DELIVERING suit {} to AVAILABLE after handoff failure",
                assembled.suit.suitUuid, ex
            )
        }
        if (SuitCoreRuntime.isShuttingDown) {
            workbench.markCommitted()
            return
        }
        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            onValidSession = { active ->
                workbench.markCommitted()
                adapter.onUiFeedback(
                    active,
                    "[Suit Armory] 조립은 확정되었으나 즉시 지급에 실패했습니다. `/suit claim`으로 수령하세요. (UUID: ${assembled.suit.suitUuid.toString().take(8)})",
                    isWarning = true
                )
                adapter.onCommitFinished(active, shouldCloseGui = true)
            },
            onInvalidSession = {
                workbench.markCommitted()
            }
        ) { _, _ -> }
    }

    private suspend fun finalizePostCommitTuneFallback(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        tuneResult: SuitTuneWithDeliveryResult.Success
    ) {
        try {
            armoryService.finishArmoryDelivery(
                deliveryId = tuneResult.delivery.deliveryId,
                deliveryToken = tuneResult.delivery.deliveryToken,
                deliveredEntries = 0,
                remainingPayload = null
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error(
                "CRITICAL: failed to release DELIVERING tune package {} to AVAILABLE after handoff failure",
                tuneResult.delivery.deliveryId, ex
            )
        }
        if (SuitCoreRuntime.isShuttingDown) {
            workbench.markCommitted()
            return
        }
        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            onValidSession = { active ->
                workbench.markCommitted()
                adapter.onUiFeedback(
                    active,
                    "[Suit Armory] 재튜닝은 확정되었으나 즉시 지급에 실패했습니다. `/suit claim`으로 갱신 슈트와 회수 부품을 수령하세요.",
                    isWarning = true
                )
                adapter.onCommitFinished(active, shouldCloseGui = true)
            },
            onInvalidSession = {
                workbench.markCommitted()
            }
        ) { _, _ -> }
    }

    private suspend fun handleAmbiguousNewAssemblyError(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        plan: WorkbenchCommitPlan,
        coreUuid: UUID
    ) {
        val committedSuit = try {
            armoryService.findAssemblyByIdempotencyKey(plan.commitId)
        } catch (ex: CancellationException) {
            throw ex
        } catch (probeEx: Exception) {
            SuitCoreRuntime.logger.error(
                "CRITICAL (INV-CNC-005): DB unreachable while probing commitId={} for player={} (mode={}, coreUuid={}, modelId={}); withholding automatic escrow return",
                plan.commitId, playerUuid, plan.mode, coreUuid, plan.assembly.modelId, probeEx
            )
            notifyAmbiguousHold(playerUuid, expectedSession)
            return
        }
        if (committedSuit != null) {
            if (committedSuit.deliveryStatus == SuitDeliveryStatus.DELIVERING && committedSuit.deliveryToken != null) {
                try {
                    suitService.finishSuitDelivery(committedSuit.suitUuid, committedSuit.deliveryToken, false)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                }
            }
            if (SuitCoreRuntime.isShuttingDown) {
                workbench.markCommitted()
                return
            }
            ServerSessionGuard.runWithSessionCheck(
                runtime = runtime,
                playerUuid = playerUuid,
                expectedSession = expectedSession,
                onValidSession = { active ->
                    workbench.markCommitted()
                    adapter.onUiFeedback(
                        active,
                        "[Suit Armory] 조립이 확정되었습니다. `/suit claim`으로 수령하세요. (UUID: ${committedSuit.suitUuid.toString().take(8)})",
                        isWarning = true
                    )
                    adapter.onCommitFinished(active, shouldCloseGui = true)
                },
                onInvalidSession = { workbench.markCommitted() }
            ) { _, _ -> }
            return
        }
        // DB is reachable and no suit exists for this commitId -> TX definitively rolled back
        handleDefinitiveRollback(
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            workbench = workbench,
            reasonMessage = "[Suit Armory] 무기고 처리 중 오류가 발생했습니다. 투입 아이템을 보존했습니다."
        )
    }

    private suspend fun handleAmbiguousTuneError(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        plan: WorkbenchCommitPlan
    ) {
        val committedDelivery = try {
            armoryService.findArmoryDeliveryByIdempotencyKey(plan.commitId)
        } catch (ex: CancellationException) {
            throw ex
        } catch (probeEx: Exception) {
            SuitCoreRuntime.logger.error(
                "CRITICAL (INV-CNC-005): DB unreachable while probing tune commitId={} for player={} (mode={}, suitUuid={}); withholding automatic escrow return",
                plan.commitId, playerUuid, plan.mode, plan.existingSuitUuid, probeEx
            )
            notifyAmbiguousHold(playerUuid, expectedSession)
            return
        }
        if (committedDelivery != null) {
            if (committedDelivery.deliveryStatus == SuitDeliveryStatus.DELIVERING && committedDelivery.deliveryToken != null) {
                try {
                    armoryService.finishArmoryDelivery(
                        committedDelivery.deliveryId,
                        committedDelivery.deliveryToken,
                        0,
                        null
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                }
            }
            if (SuitCoreRuntime.isShuttingDown) {
                workbench.markCommitted()
                return
            }
            ServerSessionGuard.runWithSessionCheck(
                runtime = runtime,
                playerUuid = playerUuid,
                expectedSession = expectedSession,
                onValidSession = { active ->
                    workbench.markCommitted()
                    adapter.onUiFeedback(
                        active,
                        "[Suit Armory] 재튜닝이 확정되었습니다. `/suit claim`으로 수령하세요.",
                        isWarning = true
                    )
                    adapter.onCommitFinished(active, shouldCloseGui = true)
                },
                onInvalidSession = { workbench.markCommitted() }
            ) { _, _ -> }
            return
        }
        handleDefinitiveRollback(
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            workbench = workbench,
            reasonMessage = "[Suit Armory] 재튜닝 처리 중 오류가 발생했습니다. 투입 아이템을 보존했습니다."
        )
    }

    private fun notifyAmbiguousHold(playerUuid: UUID, expectedSession: S) {
        if (SuitCoreRuntime.isShuttingDown) return
        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, expectedSession) { active ->
            adapter.onUiFeedback(
                active,
                "[Suit Armory] DB 응답이 불명확하여 복사 방지를 위해 에스크로를 보류했습니다. 관리자에게 문의하세요.",
                isError = true
            )
            adapter.onCommitFinished(active, shouldCloseGui = true)
        }
    }

    private suspend fun handleDefinitiveRollback(
        playerUuid: UUID,
        expectedSession: S,
        workbench: ArmoryWorkbenchSession,
        reasonMessage: String
    ) {
        // M-1/M-3: During SERVER_STOPPING, the server thread is blocked inside runBlocking(joinAll),
        // so hopping to server.execute would deadlock and drop ROLLBACK_ESCROW. Persist directly on IO!
        if (SuitCoreRuntime.isShuttingDown) {
            val drained = workbench.rollbackCommitAndDrainDetailed()
            val payload = ArmoryDeliveryPayload(drained.entries)
            if (payload.items.isNotEmpty()) {
                try {
                    armoryService.createRollbackEscrowDelivery(
                        ownerUuid = playerUuid,
                        payload = payload,
                        packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: failed to persist ROLLBACK_ESCROW during shutdown ({} items, json={}) for {}",
                        payload.items.size, payload.toJson(), playerUuid, ex
                    )
                }
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = runtime,
            playerUuid = playerUuid,
            expectedSession = expectedSession,
            onValidSession = { active ->
                if (workbench.rollbackCommitToEditing()) {
                    adapter.onUiFeedback(active, reasonMessage, isError = true)
                    adapter.onCommitFinished(active, shouldCloseGui = false)
                    ArmoryDeliveryPayload(emptyList())
                } else {
                    val drained = workbench.rollbackCommitAndDrainDetailed()
                    val unreturned = adapter.returnEscrowedItems(active, drained)
                    if (unreturned.items.isEmpty()) {
                        adapter.onUiFeedback(active, reasonMessage, isError = true)
                    }
                    unreturned
                }
            },
            onInvalidSession = {
                val deathCtx = workbench.escrow.deathDuringCommit
                val drained = workbench.rollbackCommitAndDrainDetailed()
                // M-3: If player died while COMMITTING on keepInventory=false, drop at death site instead of hiding in DB!
                if (deathCtx != null && !deathCtx.keepInventory && deathCtx.dropCallback != null) {
                    deathCtx.dropCallback.invoke(drained)
                    ArmoryDeliveryPayload(emptyList())
                } else {
                    ArmoryDeliveryPayload(drained.entries)
                }
            }
        ) { validSession, payloadToPersist ->
            if (payloadToPersist.items.isNotEmpty()) {
                scope.launch {
                    val persisted = try {
                        armoryService.createRollbackEscrowDelivery(
                            ownerUuid = playerUuid,
                            payload = payloadToPersist,
                            packageType = ArmoryDeliveryPackageType.ROLLBACK_ESCROW
                        )
                        true
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: failed to persist ROLLBACK_ESCROW ({} items, json={}) for offline/full-inventory player {}",
                            payloadToPersist.items.size, payloadToPersist.toJson(), playerUuid, ex
                        )
                        false
                    }
                    if (validSession && !SuitCoreRuntime.isShuttingDown) {
                        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, expectedSession) { active ->
                            if (persisted) {
                                adapter.onUiFeedback(
                                    active,
                                    "$reasonMessage 인벤토리 부족분 ${payloadToPersist.items.size}개는 `/suit claim`으로 안전 보관되었습니다.",
                                    isWarning = true
                                )
                            } else {
                                adapter.onUiFeedback(
                                    active,
                                    "$reasonMessage 경고: 인벤토리 부족분 ${payloadToPersist.items.size}개의 DB 보관에 실패했습니다. 관리자에게 문의하세요.",
                                    isError = true
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
