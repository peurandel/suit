package prd.minecraft.suit.newsquest

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `/quest` (`/q`) GUI-first contract quest board & live Day-1 quest progression CLI (`ADR-023`, `ADR-028`).
 */
object QuestCommand {
    private val cooldown = CommandCooldownThrottle(800L)
    private val inFlightDeliveries = ConcurrentHashMap.newKeySet<UUID>()
    @Volatile
    private var cachedOpenContractIds: List<String> = emptyList()

    fun clearInFlightForShutdown() {
        inFlightDeliveries.clear()
    }

    /**
     * Strictly matches plain vanilla stacks with default components (`H-09`), rejecting custom Polymer/Suit
     * items or renamed/enchanted items that merely share a backing item type.
     */
    fun isExactPlainVanillaStack(stack: ItemStack, targetItem: Item): Boolean =
        !stack.isEmpty && ItemStack.isSameItemSameComponents(stack, ItemStack(targetItem))

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        SuitCommandRegistry.registerWithAliases(dispatcher, "quest", listOf("q")) {
            executes { ctx -> listQuests(ctx.source.playerOrException, openGui = true) }
            then(Commands.literal("list").executes { ctx -> listQuests(ctx.source.playerOrException, openGui = false) })
            then(Commands.literal("my").executes { ctx -> showMyQuests(ctx.source.playerOrException, openGui = false) })
            then(
                Commands.literal("accept")
                    .then(
                        Commands.argument("contractUuid", StringArgumentType.string())
                            .suggests { _, builder ->
                                SuitCommandAuthz.suggestMatches(builder, cachedOpenContractIds)
                            }
                            .executes { ctx ->
                                val cid = runCatching { UUID.fromString(StringArgumentType.getString(ctx, "contractUuid").trim()) }.getOrNull()
                                if (cid == null) {
                                    ctx.source.sendFailure(Component.literal("[퀘스트] 올바른 계약 ID를 입력해 주세요."))
                                    return@executes 0
                                }
                                acceptQuest(ctx.source.playerOrException, cid)
                            }
                    )
            )
            then(
                Commands.literal("deliver")
                    .executes { ctx -> deliverQuest(ctx.source.playerOrException, null) }
                    .then(
                        Commands.argument("contractUuid", StringArgumentType.string())
                            .suggests { ctx, builder ->
                                val p = ctx.source.player
                                val ids = if (p != null) {
                                    QuestLiveTracker.getCachedActive(p.uuid)
                                        .filter { it.contract.objectiveType == QuestObjectiveType.DELIVERY }
                                        .map { it.contract.contractId.toString() }
                                } else emptyList()
                                SuitCommandAuthz.suggestMatches(builder, ids)
                            }
                            .executes { ctx ->
                                val cid = runCatching { UUID.fromString(StringArgumentType.getString(ctx, "contractUuid").trim()) }.getOrNull()
                                if (cid == null) {
                                    ctx.source.sendFailure(Component.literal("[퀘스트] 올바른 계약 ID를 입력해 주세요."))
                                    return@executes 0
                                }
                                deliverQuest(ctx.source.playerOrException, cid)
                            }
                    )
            )
            then(
                Commands.literal("abandon")
                    .then(
                        Commands.argument("contractUuid", StringArgumentType.string())
                            .suggests { ctx, builder ->
                                val p = ctx.source.player
                                val ids = if (p != null) {
                                    QuestLiveTracker.getCachedActive(p.uuid).map { it.contract.contractId.toString() }
                                } else emptyList()
                                SuitCommandAuthz.suggestMatches(builder, ids)
                            }
                            .executes { ctx ->
                                val cid = runCatching { UUID.fromString(StringArgumentType.getString(ctx, "contractUuid").trim()) }.getOrNull()
                                if (cid == null) {
                                    ctx.source.sendFailure(Component.literal("[퀘스트] 올바른 계약 ID를 입력해 주세요."))
                                    return@executes 0
                                }
                                abandonQuest(ctx.source.playerOrException, cid)
                            }
                    )
            )
            then(
                Commands.literal("help").executes { ctx ->
                    ctx.source.server.commands.performPrefixedCommand(ctx.source, "help quest")
                    1
                }
            )
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "quest",
                label = "퀘스트 게시판 (/quest)",
                description = "초보자 안내 및 의뢰 수락 · 진행 · 납품",
                icon = { Items.WRITABLE_BOOK },
                order = 60,
                onClick = { p -> listQuests(p, openGui = true, bypassCooldown = true) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "quest",
                title = "퀘스트 계약 (/quest, /q)",
                summary = "초보자·의뢰 퀘스트를 수락하고 진행 상황 확인, 물품 납품, 포기를 수행합니다.",
                examples = listOf(
                    "/quest" to "열린 퀘스트 게시판 GUI 열기 (별칭: /q)",
                    "/quest my" to "내가 수락한 퀘스트 진행 상황 및 납품·포기 버튼 보기",
                    "/quest deliver" to "진행 중인 납품 퀘스트 아이템 인벤토리에서 납품",
                    "/quest list" to "열린 퀘스트 목록 채팅 출력",
                    "/quest abandon <id>" to "진행 중인 퀘스트 포기"
                )
            )
        )
    }

    internal fun localizeObjective(contract: QuestContractRecord): String = when (contract.objectiveType) {
        QuestObjectiveType.DELIVERY -> "물품 납품: ${localizeResourceName(contract.objectiveTarget)} x${contract.targetAmount}"
        QuestObjectiveType.MINING -> "채굴: ${localizeResourceName(contract.objectiveTarget)} x${contract.targetAmount}"
        QuestObjectiveType.COORDINATE_REACH -> "목표 구역 도착 (${contract.title})"
        QuestObjectiveType.KILL -> "처치: ${localizeResourceName(contract.objectiveTarget)} x${contract.targetAmount}"
        QuestObjectiveType.RESEARCH_CONTRIBUTION -> "연구 기여 x${contract.targetAmount}"
    }

    private fun localizeResourceName(raw: String): String = when (raw.trim().lowercase()) {
        "minecraft:iron_ore" -> "철 광석"
        "minecraft:iron_ingot" -> "철 주괴"
        "minecraft:copper_ingot" -> "구리 주괴"
        "minecraft:gold_ingot" -> "금 주괴"
        "minecraft:coal" -> "석탄"
        "minecraft:redstone" -> "레드스톤"
        "minecraft:diamond" -> "다이아몬드"
        "minecraft:oak_log" -> "참나무 원목"
        "minecraft:cobblestone" -> "조약돌"
        "minecraft:glass" -> "유리"
        "minecraft:cooked_beef" -> "구운 소고기"
        else -> raw.substringAfter(':')
    }

    private fun listQuests(player: ServerPlayer, openGui: Boolean, bypassCooldown: Boolean = false): Int {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return 0
        if (!bypassCooldown && cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[퀘스트] 잠시 후 다시 시도해 주세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[퀘스트] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = QuestContractService(handle)
                val list = svc.listOpenContracts(limit = 36)
                cachedOpenContractIds = list.map { it.contractId.toString() }
                val activeClaims = svc.listActiveClaimsForPlayer(uuid, limit = 20)
                val activeIds = activeClaims.map { it.contract.contractId }.toSet()
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (!openGui) {
                        if (list.isEmpty()) {
                            live.sendSystemMessage(Component.literal("[퀘스트] 현재 수락 가능한 의뢰가 없습니다.").withStyle(ChatFormatting.YELLOW))
                        } else {
                            live.sendSystemMessage(Component.literal("━━━ 열린 퀘스트 (${list.size}건) ━━━").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
                            for (q in list) {
                                val acceptedBadge = if (q.contractId in activeIds) " [진행 중]" else ""
                                val line = Component.literal("  • ${q.title}$acceptedBadge")
                                    .withStyle(if (q.contractId in activeIds) ChatFormatting.GREEN else ChatFormatting.GOLD)
                                    .append(Component.literal(" | ${localizeObjective(q)} | 보상 ${String.format("%,d", q.rewardCoins)} 코인 ").withStyle(ChatFormatting.GRAY))
                                if (q.contractId !in activeIds) {
                                    line.append(
                                        Component.literal("[수락]")
                                            .withStyle { s ->
                                                s.withColor(ChatFormatting.GREEN)
                                                    .withBold(true)
                                                    .withClickEvent(ClickEvent.RunCommand("/quest accept ${q.contractId}"))
                                                    .withHoverEvent(HoverEvent.ShowText(Component.literal("클릭하여 퀘스트 수락")))
                                            }
                                    )
                                }
                                live.sendSystemMessage(line)
                            }
                        }
                    } else {
                        openBoardGui(live, list, activeClaims)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list quests", ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[퀘스트] 목록을 불러오는 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun openBoardGui(
        live: ServerPlayer,
        list: List<QuestContractRecord>,
        activeClaims: List<ActivePlayerQuest>
    ) {
        SuitGuiApi.prepareGuiOpen(live, "suit_quest_board")
        val activeIds = activeClaims.map { it.contract.contractId }.toSet()
        val gui = object : SimpleGui(MenuType.GENERIC_9x4, live, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("퀘스트 게시판 (열림 ${list.size}건)")
                if (list.isEmpty()) {
                    setSlot(
                        13,
                        GuiElementBuilder(Items.BOOK)
                            .setName(Component.literal("현재 수락 가능한 퀘스트가 없습니다").withStyle(ChatFormatting.GRAY))
                            .addLoreLine(Component.literal("진행 중인 의뢰는 아래 '내 퀘스트'에서 확인하세요.").withStyle(ChatFormatting.DARK_GRAY))
                            .build()
                    )
                } else {
                    for ((idx, q) in list.take(27).withIndex()) {
                        val isActive = q.contractId in activeIds
                        setSlot(
                            idx,
                            GuiElementBuilder(if (isActive) Items.EMERALD else Items.PAPER)
                                .setName(Component.literal(q.title).withStyle(if (isActive) ChatFormatting.GREEN else ChatFormatting.GOLD))
                                .addLoreLine(Component.literal("목표: ${localizeObjective(q)}").withStyle(ChatFormatting.GRAY))
                                .addLoreLine(Component.literal("보상: ${String.format("%,d", q.rewardCoins)} 코인").withStyle(ChatFormatting.AQUA))
                                .addLoreLine(
                                    Component.literal(if (isActive) "이미 진행 중입니다 (클릭 시 내 목록 보기)" else "클릭하여 의뢰 수락")
                                        .withStyle(if (isActive) ChatFormatting.YELLOW else ChatFormatting.GREEN)
                                )
                                .setCallback(Runnable {
                                    SuitUiSounds.playClick(live)
                                    close()
                                    if (isActive) {
                                        showMyQuests(live, openGui = true, bypassCooldown = true)
                                    } else {
                                        acceptQuest(live, q.contractId, bypassCooldown = true)
                                    }
                                })
                                .build()
                        )
                    }
                }
                val myBtn = GuiElementBuilder(Items.COMPASS)
                    .setName(Component.literal("내 진행 중 퀘스트 (${activeClaims.size}건)").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("진행도 확인 · 납품 · 포기").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(live)
                        close()
                        showMyQuests(live, openGui = true, bypassCooldown = true)
                    })
                SuitGuiLayout.renderBottomBar(
                    gui = this,
                    extraLeft = myBtn,
                    centerItem = GuiElementBuilder(Items.WRITABLE_BOOK)
                        .setName(Component.literal("진행 팁").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("채굴/탐사 퀘스트는 조건 달성 시 자동 완료됩니다.").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("납품 퀘스트는 /quest deliver 로 납품하세요.").withStyle(ChatFormatting.YELLOW)),
                    onClose = {
                        SuitUiSounds.playClick(live)
                        close()
                    }
                )
            }

            override fun onTick() {
                if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(live)) {
                    close()
                    return
                }
                super.onTick()
            }
        }
        gui.open()
    }

    private fun showMyQuests(player: ServerPlayer, openGui: Boolean, bypassCooldown: Boolean = false): Int {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return 0
        if (!bypassCooldown && cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[퀘스트] 잠시 후 다시 시도해 주세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[퀘스트] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val active = QuestContractService(handle).listActiveClaimsForPlayer(uuid)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (!openGui) {
                        if (active.isEmpty()) {
                            live.sendSystemMessage(Component.literal("[퀘스트] 진행 중인 의뢰가 없습니다. /quest 로 의뢰를 수락해 보세요.").withStyle(ChatFormatting.YELLOW))
                        } else {
                            live.sendSystemMessage(Component.literal("━━━ 진행 중인 퀘스트 (${active.size}건) ━━━").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD))
                            for (aq in active) {
                                val q = aq.contract
                                val c = aq.claim
                                val line = Component.literal("  • ${q.title} ")
                                    .withStyle(ChatFormatting.GOLD)
                                    .append(Component.literal("(${c.progressAmount}/${q.targetAmount}) ").withStyle(ChatFormatting.WHITE))
                                    .append(Component.literal("| 보상 ${String.format("%,d", q.rewardCoins)} 코인 ").withStyle(ChatFormatting.GRAY))
                                if (q.objectiveType == QuestObjectiveType.DELIVERY) {
                                    line.append(
                                        Component.literal("[납품] ")
                                            .withStyle { s ->
                                                s.withColor(ChatFormatting.GREEN)
                                                    .withBold(true)
                                                    .withClickEvent(ClickEvent.RunCommand("/quest deliver ${q.contractId}"))
                                                    .withHoverEvent(HoverEvent.ShowText(Component.literal("인벤토리 아이템 납품하기")))
                                            }
                                    )
                                }
                                line.append(
                                    Component.literal("[포기]")
                                        .withStyle { s ->
                                            s.withColor(ChatFormatting.RED)
                                                .withClickEvent(ClickEvent.RunCommand("/quest abandon ${q.contractId}"))
                                                .withHoverEvent(HoverEvent.ShowText(Component.literal("이 의뢰 포기하기")))
                                        }
                                )
                                live.sendSystemMessage(line)
                            }
                        }
                    } else {
                        SuitGuiApi.prepareGuiOpen(live, "suit_quest_my")
                        val gui = object : SimpleGui(MenuType.GENERIC_9x4, live, false) {
                            init {
                                setLockPlayerInventory(true)
                                title = Component.literal("내 진행 중 퀘스트 (${active.size}건)")
                                if (active.isEmpty()) {
                                    setSlot(
                                        13,
                                        GuiElementBuilder(Items.PAPER)
                                            .setName(Component.literal("진행 중인 퀘스트가 없습니다").withStyle(ChatFormatting.GRAY))
                                            .addLoreLine(Component.literal("게시판에서 의뢰를 먼저 수락해 주세요.").withStyle(ChatFormatting.DARK_GRAY))
                                            .build()
                                    )
                                } else {
                                    for ((idx, aq) in active.take(27).withIndex()) {
                                        val q = aq.contract
                                        val c = aq.claim
                                        val b = GuiElementBuilder(if (q.objectiveType == QuestObjectiveType.DELIVERY) Items.CHEST else Items.MAP)
                                            .setName(Component.literal(q.title).withStyle(ChatFormatting.GOLD))
                                            .addLoreLine(Component.literal("진행도: ${c.progressAmount} / ${q.targetAmount}").withStyle(ChatFormatting.AQUA))
                                            .addLoreLine(Component.literal("보상: ${String.format("%,d", q.rewardCoins)} 코인").withStyle(ChatFormatting.GREEN))
                                        if (q.objectiveType == QuestObjectiveType.DELIVERY) {
                                            b.addLoreLine(Component.literal("좌클릭: 인벤토리에서 물품 납품").withStyle(ChatFormatting.YELLOW))
                                        }
                                        b.addLoreLine(Component.literal("우클릭 또는 /quest abandon: 의뢰 포기").withStyle(ChatFormatting.RED))
                                        b.setCallback { _, clickType, _, _ ->
                                            close()
                                            if (clickType.isRight) {
                                                abandonQuest(live, q.contractId, bypassCooldown = true)
                                            } else if (q.objectiveType == QuestObjectiveType.DELIVERY) {
                                                deliverQuest(live, q.contractId)
                                            }
                                        }
                                        setSlot(idx, b.build())
                                    }
                                }
                                SuitGuiLayout.renderBottomBar(
                                    gui = this,
                                    backLabel = "퀘스트 게시판으로",
                                    onBack = {
                                        SuitUiSounds.playClick(live)
                                        close()
                                        listQuests(live, openGui = true, bypassCooldown = true)
                                    },
                                    onClose = {
                                        SuitUiSounds.playClick(live)
                                        close()
                                    }
                                )
                            }

                            override fun onTick() {
                                if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(live)) {
                                    close()
                                    return
                                }
                                super.onTick()
                            }
                        }
                        gui.open()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list my quests for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[퀘스트] 진행 목록 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun acceptQuest(player: ServerPlayer, contractId: UUID, bypassCooldown: Boolean = false): Int {
        if (!bypassCooldown && cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[퀘스트] 잠시 후 다시 시도해 주세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[퀘스트] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = QuestContractService(handle).acceptContract(contractId, uuid)
                if (res.success) {
                    QuestLiveTracker.refreshPlayerAsync(handle, uuid)
                }
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    val claim = res.data
                    if (res.success && claim != null) {
                        SuitUiSounds.playSuccess(live)
                        live.sendSystemMessage(
                            Component.literal("[퀘스트] 의뢰를 수락했습니다! (/quest my 로 확인)")
                                .withStyle(ChatFormatting.GREEN)
                        )
                    } else {
                        SuitUiSounds.playError(live)
                        live.sendSystemMessage(
                            Component.literal("[퀘스트] 수락할 수 없습니다: ${res.message.ifBlank { "조건을 확인해 주세요" }}")
                                .withStyle(ChatFormatting.RED)
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to accept quest contract {} for {}", contractId, uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[퀘스트] 수락 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    internal fun canAcceptDeliveryNow(
        isShuttingDown: Boolean = SuitCoreRuntime.isShuttingDown,
        ioScopeActive: Boolean = SuitCoreRuntime.ioScope.isActive
    ): Boolean = !isShuttingDown && ioScopeActive

    private fun deliverQuest(player: ServerPlayer, contractIdFilter: UUID?): Int {
        if (!canAcceptDeliveryNow()) {
            player.sendSystemMessage(Component.literal("[퀘스트] 서버 종료 중에는 납품을 진행할 수 없습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        if (!inFlightDeliveries.add(player.uuid)) {
            player.sendSystemMessage(Component.literal("[퀘스트] 이미 납품을 처리하고 있습니다.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            inFlightDeliveries.remove(player.uuid)
            player.sendSystemMessage(Component.literal("[퀘스트] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = QuestContractService(handle)
                val activeDeliveries = svc.listActiveClaimsForPlayer(uuid)
                    .filter { it.contract.objectiveType == QuestObjectiveType.DELIVERY }
                    .filter { contractIdFilter == null || it.contract.contractId == contractIdFilter }
                val target = activeDeliveries.firstOrNull()
                if (target == null) {
                    inFlightDeliveries.remove(uuid)
                    ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                        SuitUiSounds.playError(live)
                        live.sendSystemMessage(
                            Component.literal("[퀘스트] 납품할 진행 중 의뢰가 없습니다. /quest 에서 의뢰를 먼저 수락하세요.")
                                .withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    return@launch
                }

                ServerSessionGuard.runWithSessionCheck(
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    playerUuid = uuid,
                    expectedSession = player,
                    onValidSession = { live ->
                        if (!canAcceptDeliveryNow()) {
                            inFlightDeliveries.remove(uuid)
                            live.sendSystemMessage(
                                Component.literal("[퀘스트] 서버 종료 중에는 납품을 진행할 수 없습니다.")
                                    .withStyle(ChatFormatting.RED)
                            )
                            return@runWithSessionCheck
                        }
                        val itemIdent = Identifier.tryParse(target.contract.objectiveTarget.trim())
                        val itemOpt = if (itemIdent != null) BuiltInRegistries.ITEM.getOptional(itemIdent) else java.util.Optional.empty()
                        if (itemOpt.isEmpty) {
                            inFlightDeliveries.remove(uuid)
                            live.sendSystemMessage(Component.literal("[퀘스트] 대상 아이템을 찾을 수 없습니다.").withStyle(ChatFormatting.RED))
                            return@runWithSessionCheck
                        }
                        val targetItem = itemOpt.get()
                        val neededLong = (target.contract.targetAmount - target.claim.progressAmount).coerceAtLeast(1L)
                        val needed = neededLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

                        var available = 0
                        for (slot in 0 until Inventory.INVENTORY_SIZE) {
                            val st = live.inventory.getItem(slot)
                            if (isExactPlainVanillaStack(st, targetItem)) {
                                available = (available + st.count).coerceAtMost(Int.MAX_VALUE)
                            }
                        }
                        val toTake = minOf(needed, available)
                        if (toTake <= 0) {
                            inFlightDeliveries.remove(uuid)
                            SuitUiSounds.playError(live)
                            live.sendSystemMessage(
                                Component.literal("[퀘스트] 인벤토리에 순수 바닐라 '${localizeResourceName(target.contract.objectiveTarget)}'이(가) 없습니다.")
                                    .withStyle(ChatFormatting.YELLOW)
                            )
                            return@runWithSessionCheck
                        }

                        // Atomically remove exact default-component vanilla stacks on server thread BEFORE DB write (`H-09`, `INV-CONS-001`, `INV-THR-002`).
                        var remaining = toTake
                        val removedStacks = ArrayList<ItemStack>()
                        for (slot in 0 until Inventory.INVENTORY_SIZE) {
                            if (remaining <= 0) break
                            val st = live.inventory.getItem(slot)
                            if (!isExactPlainVanillaStack(st, targetItem)) continue
                            val take = minOf(remaining, st.count)
                            removedStacks.add(st.copyWithCount(take))
                            st.shrink(take)
                            if (st.isEmpty) live.inventory.setItem(slot, ItemStack.EMPTY)
                            remaining -= take
                        }
                        live.inventory.setChanged()

                        val canonicalItemId = BuiltInRegistries.ITEM.getKey(targetItem).toString()
                        val deliveryKey = UUID.randomUUID()
                        SuitCoreRuntime.ioScope.launch {
                            var settled = false
                            try {
                                val res = svc.recordProgressAndSettle(
                                    contractId = target.contract.contractId,
                                    claimerUuid = uuid,
                                    progressDelta = toTake.toLong(),
                                    idempotencyKey = deliveryKey
                                )
                                settled = res.success && res.data != null
                                QuestLiveTracker.refreshPlayerAsync(handle, uuid)
                                if (settled) {
                                    val outcome = res.data!!
                                    ServerSessionGuard.runOnValidatedPlayer(server, uuid, live) { activeLive ->
                                        if (outcome.settledNow) {
                                            SuitUiSounds.playSuccess(activeLive)
                                            activeLive.sendSystemMessage(
                                                Component.literal(
                                                    "[퀘스트 완료] '${outcome.contract.title}' 납품 완료! 보상 +${String.format("%,d", outcome.contract.rewardCoins)} 코인"
                                                ).withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                                            )
                                        } else {
                                            SuitUiSounds.playClick(activeLive)
                                            activeLive.sendSystemMessage(
                                                Component.literal(
                                                    "[퀘스트] ${toTake}개 납품 완료 (${outcome.claim.progressAmount}/${outcome.contract.targetAmount})"
                                                ).withStyle(ChatFormatting.AQUA)
                                            )
                                        }
                                    }
                                } else {
                                    returnRemovedOnFailure(
                                        handle = handle,
                                        contractId = target.contract.contractId,
                                        canonicalItemId = canonicalItemId,
                                        server = server,
                                        playerUuid = uuid,
                                        expectedPlayer = live,
                                        removedStacks = removedStacks,
                                        reason = res.message.ifBlank { "납품 정산 실패" }
                                    )
                                }
                            } catch (ce: CancellationException) {
                                if (!settled) {
                                    SuitCoreRuntime.logger.error(
                                        "Quest delivery cancelled before confirmation (withholding auto-refund, C-04): player={}, contract={}, key={}, item={} x{}",
                                        uuid, target.contract.contractId, deliveryKey, canonicalItemId, toTake
                                    )
                                }
                                throw ce
                            } catch (ex: Exception) {
                                SuitCoreRuntime.logger.error("Failed quest delivery DB commit for {} / {} (key={})", uuid, target.contract.contractId, deliveryKey, ex)
                                val probeOutcome = runCatching {
                                    withContext(NonCancellable) {
                                        svc.hasDeliveryIdempotency(uuid, deliveryKey)
                                    }
                                }
                                when {
                                    probeOutcome.getOrNull() == true -> {
                                        QuestLiveTracker.refreshPlayerAsync(handle, uuid)
                                        ServerSessionGuard.runOnValidatedPlayer(server, uuid, live) { activeLive ->
                                            SuitUiSounds.playSuccess(activeLive)
                                            activeLive.sendSystemMessage(
                                                Component.literal("[퀘스트] ${toTake}개 납품이 정상 반영되었습니다.").withStyle(ChatFormatting.GREEN)
                                            )
                                        }
                                    }
                                    probeOutcome.getOrNull() == false -> {
                                        returnRemovedOnFailure(
                                            handle = handle,
                                            contractId = target.contract.contractId,
                                            canonicalItemId = canonicalItemId,
                                            server = server,
                                            playerUuid = uuid,
                                            expectedPlayer = live,
                                            removedStacks = removedStacks,
                                            reason = "저장소 오류"
                                        )
                                    }
                                    else -> {
                                        SuitCoreRuntime.logger.error(
                                            "CRITICAL: quest delivery idempotency probe failed (manual audit required, C-04): player={}, contract={}, key={}, item={} x{}",
                                            uuid, target.contract.contractId, deliveryKey, canonicalItemId, toTake, probeOutcome.exceptionOrNull()
                                        )
                                        ServerSessionGuard.runOnValidatedPlayer(server, uuid, live) { activeLive ->
                                            SuitUiSounds.playError(activeLive)
                                            activeLive.sendSystemMessage(
                                                Component.literal("[퀘스트] 납품 결과 확인 중 일시적 오류가 발생했습니다. 운영진에게 문의해 주세요 (참조키: ${deliveryKey.toString().take(8)}).")
                                                    .withStyle(ChatFormatting.RED)
                                            )
                                        }
                                    }
                                }
                            } finally {
                                inFlightDeliveries.remove(uuid)
                            }
                        }
                    },
                    onInvalidSession = { inFlightDeliveries.remove(uuid) },
                    onResult = { _, _ -> }
                )
            } catch (ce: CancellationException) {
                inFlightDeliveries.remove(uuid)
                throw ce
            } catch (ex: Exception) {
                inFlightDeliveries.remove(uuid)
                SuitCoreRuntime.logger.error("Failed to prepare quest delivery for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[퀘스트] 납품 준비 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun returnRemovedOnFailure(
        handle: DatabaseHandle,
        contractId: UUID,
        canonicalItemId: String,
        server: net.minecraft.server.MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        removedStacks: List<ItemStack>,
        reason: String
    ) {
        val totalRemoved = removedStacks.sumOf { if (it.isEmpty) 0 else it.count }
        if (totalRemoved <= 0) return

        var callbackDispatched = false
        try {
            ServerSessionGuard.runWithSessionCheck(
                runtime = ServerSessionGuard.minecraftRuntime(server),
                playerUuid = playerUuid,
                expectedSession = expectedPlayer,
                onValidSession = { live ->
                    callbackDispatched = true
                    if (!ServerSessionGuard.isLivePlayer(live)) {
                        persistRefundAsync(handle, contractId, playerUuid, canonicalItemId, totalRemoved, reason)
                        return@runWithSessionCheck
                    }
                    var insertedTotal = 0
                    var remainderTotal = 0
                    for (st in removedStacks) {
                        if (st.isEmpty) continue
                        val res = InventoryDelivery.insertUpTo(live.inventory, st, st.count)
                        insertedTotal += res.inserted
                        remainderTotal += res.remainder
                    }
                    if (insertedTotal > 0) {
                        live.inventory.setChanged()
                    }
                    SuitUiSounds.playError(live)
                    if (remainderTotal > 0) {
                        persistRefundAsync(handle, contractId, playerUuid, canonicalItemId, remainderTotal, reason)
                        live.sendSystemMessage(
                            Component.literal(
                                "[퀘스트] 납품 실패($reason): 인벤토리에 ${insertedTotal}개를 반환했고, 공간 부족분 ${remainderTotal}개는 `/claim` 수령함에 안전 보관했습니다."
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    } else {
                        live.sendSystemMessage(
                            Component.literal("[퀘스트] 납품에 실패하여 물품을 반환했습니다: $reason").withStyle(ChatFormatting.RED)
                        )
                    }
                },
                onInvalidSession = {
                    callbackDispatched = true
                    persistRefundAsync(handle, contractId, playerUuid, canonicalItemId, totalRemoved, reason)
                },
                onResult = { _, _ -> }
            )
        } catch (ex: Exception) {
            if (!callbackDispatched) {
                persistRefundAsync(handle, contractId, playerUuid, canonicalItemId, totalRemoved, reason)
            }
            SuitCoreRuntime.logger.warn("Failed scheduling quest failure refund on server thread for {}", playerUuid, ex)
        }
    }

    private fun persistRefundAsync(
        handle: DatabaseHandle,
        contractId: UUID,
        playerUuid: UUID,
        canonicalItemId: String,
        quantity: Int,
        reason: String
    ) {
        if (quantity <= 0) return
        if (SuitCoreRuntime.ioScope.coroutineContext[kotlinx.coroutines.Job]?.isActive != true) {
            SuitCoreRuntime.logger.error(
                "CRITICAL: ioScope inactive; unable to persist quest delivery refund ({} x{}, contract={}) for {} (reason={})",
                canonicalItemId, quantity, contractId, playerUuid, reason
            )
            return
        }
        SuitCoreRuntime.ioScope.launch {
            try {
                withContext(NonCancellable) {
                    QuestDeliveryRefundService(handle).recordRefundAvailable(
                        ownerUuid = playerUuid,
                        contractId = contractId,
                        itemId = canonicalItemId,
                        quantity = quantity,
                        reason = reason
                    )
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: failed to persist quest delivery refund ({} x{}) for {}",
                    canonicalItemId, quantity, playerUuid, ex
                )
            }
        }
    }

    private fun abandonQuest(player: ServerPlayer, contractId: UUID, bypassCooldown: Boolean = false): Int {
        if (!bypassCooldown && cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[퀘스트] 잠시 후 다시 시도해 주세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[퀘스트] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = QuestContractService(handle).abandonClaim(contractId, uuid)
                QuestLiveTracker.refreshPlayerAsync(handle, uuid)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (res.success) {
                        SuitUiSounds.playToggle(live)
                        live.sendSystemMessage(Component.literal("[퀘스트] 진행 중인 의뢰를 포기했습니다.").withStyle(ChatFormatting.YELLOW))
                    } else {
                        SuitUiSounds.playError(live)
                        live.sendSystemMessage(Component.literal("[퀘스트] ${res.message}").withStyle(ChatFormatting.RED))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to abandon quest {} for {}", contractId, uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[퀘스트] 포기 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}
