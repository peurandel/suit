package prd.minecraft.suit.mothership

import com.fasterxml.jackson.databind.ObjectMapper
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.DyedItemColor
import net.minecraft.world.item.equipment.trim.ArmorTrim
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.AuctionShowcaseProviderPort
import prd.minecraft.suit.core.persistence.SuitLoadoutImportPort
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 0-Mixin, visual-only ArmorStand Suit Showroom runtime & Track B Curated/Trend GUI (`ADR-027`, `INV-SHW-001`).
 *
 * Security & Concurrency invariants:
 * - Spawned ArmorStands carry ONLY freshly created cosmetic vanilla gear derived from `cosmeticHintJson`
 *   and NEVER hold real `suit:exosuit_carrier`, `suit_uuid`, or `core_uuid`.
 * - Every `UseEntityCallback` returns `InteractionResult.CONSUME` for all hands (preventing armor removal/swapping),
 *   and every `AttackEntityCallback` returns `InteractionResult.FAIL` (zero damage, zero drops).
 * - All equipment slots are cleared to `ItemStack.EMPTY` before `discard()`.
 */
object MothershipSuitShowroomRuntime {
    const val SHOWROOM_ENTITY_TAG: String = "suit:showroom_booth"
    const val SHOWROOM_TEST_TAG: String = "suit:showroom_test_booth"
    private const val LUXURY_TAG_PREFIX: String = "suit:showroom_listing:"
    private const val CURATED_TAG_PREFIX: String = "suit:showroom_curated:"
    private const val SLOT_TAG_PREFIX: String = "suit:showroom_slot:"

    private val logger = LoggerFactory.getLogger(MothershipSuitShowroomRuntime::class.java)
    private val jsonMapper = ObjectMapper()
    private val clickCooldown = CommandCooldownThrottle(cooldownMs = 500L)
    private val callbacksRegistered = AtomicBoolean(false)
    private val syncInFlight = AtomicBoolean(false)
    private val forceSyncRequested = AtomicBoolean(false)
    private val lastSyncMs = AtomicLong(0L)
    private val rotationCounter = AtomicLong(0L)
    private val activeServerRef = AtomicReference<MinecraftServer?>(null)

    private data class SpawnedBoothRef(
        val entityUuid: UUID,
        val dimensionKey: ResourceKey<Level>,
        val blockPos: BlockPos,
        val pos: Vec3
    )

    // Accessed on server thread ONLY
    private val spawnedBoothsBySlot = LinkedHashMap<Int, SpawnedBoothRef>()
    private val pendingDespawnRefs = LinkedHashMap<UUID, SpawnedBoothRef>()
    private val latestTargetsBySlot = ConcurrentHashMap<Int, ShowroomDisplayTarget>()
    private var tickAccumulator = 0

    fun register() {
        if (!callbacksRegistered.compareAndSet(false, true)) return

        AttackEntityCallback.EVENT.register { _, _, _, entity, _ ->
            if (entity.entityTags().contains(SHOWROOM_ENTITY_TAG)) {
                InteractionResult.FAIL
            } else {
                InteractionResult.PASS
            }
        }

        UseEntityCallback.EVENT.register { player, level, hand, entity, _ ->
            if (!entity.entityTags().contains(SHOWROOM_ENTITY_TAG)) {
                return@register InteractionResult.PASS
            }
            if (level.isClientSide || player !is ServerPlayer) {
                return@register InteractionResult.CONSUME
            }
            if (hand != InteractionHand.MAIN_HAND) {
                return@register InteractionResult.CONSUME
            }
            if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
                return@register InteractionResult.CONSUME
            }
            if (clickCooldown.tryAcquire(player.uuid) > 0L) {
                return@register InteractionResult.CONSUME
            }
            handleBoothInteract(player, entity.entityTags())
            InteractionResult.CONSUME
        }

        ServerEntityEvents.ENTITY_LOAD.register { entity, level ->
            if (entity is ArmorStand && isOrphanedShowroomStand(entity.entityTags(), entity.uuid)) {
                queueDeferredOrphanDespawn(entity, level)
            }
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            if (activeServerRef.get() !== server || SuitCoreRuntime.isShuttingDown) return@register
            tickAccumulator++
            if (tickAccumulator < 20) return@register
            tickAccumulator = 0
            if (pendingDespawnRefs.isNotEmpty()) {
                sweepLoadedPendingDespawns(server)
            }
            maybeTriggerSync(server)
        }
    }

    fun onServerStarted(server: MinecraftServer) {
        activeServerRef.set(server)
        lastSyncMs.set(0L)
        forceSyncRequested.set(true)
    }

    fun onServerStopping(server: MinecraftServer) {
        activeServerRef.compareAndSet(server, null)
        latestTargetsBySlot.clear()
        runCatching {
            if (server.isSameThread) {
                despawnAllOnServerThread(server)
                pendingDespawnRefs.clear()
            } else {
                server.execute {
                    runCatching {
                        despawnAllOnServerThread(server)
                        pendingDespawnRefs.clear()
                    }
                }
            }
        }
    }

    fun requestSync(server: MinecraftServer? = activeServerRef.get()) {
        forceSyncRequested.set(true)
        if (server != null && activeServerRef.get() === server && !SuitCoreRuntime.isShuttingDown) {
            maybeTriggerSync(server)
        }
    }

    private fun maybeTriggerSync(server: MinecraftServer) {
        if (SuitCoreRuntime.isShuttingDown) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!handle.isOpen) return

        val cfg = MothershipShowroomService.currentConfig()
        val nowMs = System.currentTimeMillis()
        val intervalMs = cfg.rotationIntervalSec.toLong().coerceIn(5L, 3600L) * 1_000L
        val forced = forceSyncRequested.get()
        if (!forced && (nowMs - lastSyncMs.get()) < intervalMs) {
            return
        }
        if (!syncInFlight.compareAndSet(false, true)) {
            return
        }
        forceSyncRequested.set(false)
        lastSyncMs.set(nowMs)
        val step = rotationCounter.getAndIncrement()

        SuitCoreRuntime.ioScope.launch {
            try {
                if (!cfg.enabled) {
                    server.execute {
                        if (activeServerRef.get() === server && !SuitCoreRuntime.isShuttingDown) {
                            latestTargetsBySlot.clear()
                            despawnAllOnServerThread(server)
                        }
                    }
                    return@launch
                }

                val showroomSvc = MothershipShowroomService(handle)
                val slots = showroomSvc.listEnabledSlots(limit = cfg.maxSlots)
                if (slots.isEmpty()) {
                    server.execute {
                        if (activeServerRef.get() === server && !SuitCoreRuntime.isShuttingDown) {
                            latestTargetsBySlot.clear()
                            despawnAllOnServerThread(server)
                        }
                    }
                    return@launch
                }

                val showcasePort = SuitCoreRuntime.capabilities.getCapability<AuctionShowcaseProviderPort>()
                val luxuryListings = showcasePort?.listPromotedSuitListings(handle, 32).orEmpty()
                val curatedList = showroomSvc.listActiveCurated(32)
                val trending = showcasePort?.listTopTrendingSuitLoadouts(handle, 16).orEmpty()

                val assignments = MothershipShowroomService.selectDisplayEntriesForSlotTick(
                    slots = slots,
                    luxuryListings = luxuryListings,
                    curatedList = curatedList,
                    trendingLoadouts = trending,
                    rotationStep = step,
                    maxSlots = cfg.maxSlots
                )

                server.execute {
                    if (activeServerRef.get() === server && !SuitCoreRuntime.isShuttingDown) {
                        applyAssignmentsOnServerThread(server, assignments)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                logger.warn("Showroom rotation sync failed", ex)
            } finally {
                syncInFlight.set(false)
            }
        }
    }

    private fun sweepShowroomStandsNear(level: ServerLevel, pos: Vec3) {
        val sweepBox = net.minecraft.world.phys.AABB(
            pos.x - 1.5, pos.y - 1.5, pos.z - 1.5,
            pos.x + 1.5, pos.y + 1.5, pos.z + 1.5
        )
        for (old in level.getEntitiesOfClass(ArmorStand::class.java, sweepBox)) {
            val tags = old.entityTags()
            if (tags.contains(SHOWROOM_ENTITY_TAG) && !tags.contains(SHOWROOM_TEST_TAG)) {
                despawnBoothSafely(old)
            }
        }
    }

    private fun sweepLoadedPendingDespawns(server: MinecraftServer) {
        val it = pendingDespawnRefs.entries.iterator()
        while (it.hasNext()) {
            val ref = it.next().value
            val level = server.getLevel(ref.dimensionKey)
            if (level == null) {
                it.remove()
                continue
            }
            if (!level.isLoaded(ref.blockPos)) {
                continue
            }
            val entity = level.getEntity(ref.entityUuid)
            if (entity is ArmorStand) {
                despawnBoothSafely(entity)
            } else {
                sweepShowroomStandsNear(level, ref.pos)
            }
            it.remove()
        }
    }

    private fun applyAssignmentsOnServerThread(
        server: MinecraftServer,
        assignments: List<ShowroomDisplayAssignment>
    ) {
        despawnAllOnServerThread(server)
        latestTargetsBySlot.clear()
        for (a in assignments) {
            latestTargetsBySlot[a.slot.slotIndex] = a.target
        }
        for (assignment in assignments) {
            val slot = assignment.slot
            val dimIdentifier = runCatching { Identifier.parse(slot.dimensionId) }.getOrNull() ?: continue
            val dimKey = ResourceKey.create(Registries.DIMENSION, dimIdentifier)
            val level = server.getLevel(dimKey) ?: continue
            val pos = Vec3(slot.posX, slot.posY, slot.posZ)
            val blockPos = BlockPos.containing(pos)
            if (!level.isLoaded(blockPos)) {
                continue
            }

            sweepShowroomStandsNear(level, pos)

            val (title, hintJson, targetTag) = when (val t = assignment.target) {
                is ShowroomDisplayTarget.LuxuryAuction -> {
                    val priceText = "${t.entry.currentPrice}C"
                    val label = "${t.entry.title.take(36)} [$priceText]"
                    Triple(label, t.entry.cosmeticHintJson, "$LUXURY_TAG_PREFIX${t.entry.listingId}")
                }
                is ShowroomDisplayTarget.CuratedOrTrend -> {
                    Triple(t.title.take(48), t.cosmeticHintJson, "$CURATED_TAG_PREFIX${slot.slotIndex}")
                }
            }

            val stand = buildVisualBoothStand(
                level = level,
                slotIndex = slot.slotIndex,
                pos = pos,
                yaw = slot.yaw,
                title = title,
                cosmeticHintJson = hintJson,
                extraTags = listOf(targetTag)
            )
            val boothRef = SpawnedBoothRef(stand.uuid, dimKey, blockPos, pos)
            spawnedBoothsBySlot[slot.slotIndex] = boothRef
            pendingDespawnRefs.remove(stand.uuid)
            if (!level.addFreshEntity(stand)) {
                spawnedBoothsBySlot.remove(slot.slotIndex, boothRef)
                despawnBoothSafely(stand)
            }
        }
    }

    private fun despawnAllOnServerThread(server: MinecraftServer) {
        for (ref in spawnedBoothsBySlot.values) {
            val level = server.getLevel(ref.dimensionKey) ?: continue
            if (!level.isLoaded(ref.blockPos)) {
                pendingDespawnRefs[ref.entityUuid] = ref
                continue
            }
            val entity = level.getEntity(ref.entityUuid)
            if (entity is ArmorStand) {
                despawnBoothSafely(entity)
            } else {
                sweepShowroomStandsNear(level, ref.pos)
            }
        }
        spawnedBoothsBySlot.clear()
        sweepLoadedPendingDespawns(server)
    }

    internal fun isOrphanedShowroomStand(tags: Set<String>, entityUuid: UUID): Boolean =
        tags.contains(SHOWROOM_ENTITY_TAG) &&
            !tags.contains(SHOWROOM_TEST_TAG) &&
            spawnedBoothsBySlot.values.none { it.entityUuid == entityUuid }

    private fun queueDeferredOrphanDespawn(stand: ArmorStand, level: ServerLevel) {
        pendingDespawnRefs[stand.uuid] = SpawnedBoothRef(
            entityUuid = stand.uuid,
            dimensionKey = level.dimension(),
            blockPos = stand.blockPosition(),
            pos = stand.position()
        )
        // Schedule explicitly onto pendingRunnables rather than execute(), because BlockableEventLoop.execute()
        // runs synchronously on-thread when reentrantCount == 0 (inside tickChildren / ENTITY_LOAD).
        val server = level.server
        server.schedule(server.wrapRunnable {
            if (!stand.isRemoved && isOrphanedShowroomStand(stand.entityTags(), stand.uuid)) {
                pendingDespawnRefs.remove(stand.uuid)
                despawnBoothSafely(stand)
            } else {
                pendingDespawnRefs.remove(stand.uuid)
            }
        })
    }

    fun despawnBoothSafely(stand: ArmorStand) {
        for (eqSlot in EquipmentSlot.entries) {
            stand.setItemSlot(eqSlot, ItemStack.EMPTY)
        }
        stand.discard()
    }

    fun spawnVisualOnlyBoothForTest(
        level: ServerLevel,
        pos: Vec3,
        title: String,
        cosmeticHintJson: String = "{}"
    ): ArmorStand {
        register()
        return buildVisualBoothStand(
            level = level,
            slotIndex = 999,
            pos = pos,
            yaw = 0.0f,
            title = title,
            cosmeticHintJson = cosmeticHintJson,
            extraTags = listOf(SHOWROOM_TEST_TAG)
        ).also { level.addFreshEntity(it) }
    }

    private fun buildVisualBoothStand(
        level: ServerLevel,
        slotIndex: Int,
        pos: Vec3,
        yaw: Float,
        title: String,
        cosmeticHintJson: String,
        extraTags: List<String>
    ): ArmorStand {
        val stand = ArmorStand(level, pos.x, pos.y, pos.z)
        stand.setYRot(yaw)
        stand.yHeadRot = yaw
        stand.setPermanentlyInvulnerable(true)
        stand.isNoGravity = true
        stand.isSilent = true
        stand.setShowArms(true)
        stand.setNoBasePlate(true)
        stand.customName = Component.literal(title.take(64)).withStyle(ChatFormatting.GOLD)
        stand.isCustomNameVisible = true
        stand.addTag(SHOWROOM_ENTITY_TAG)
        stand.addTag("$SLOT_TAG_PREFIX$slotIndex")
        for (tag in extraTags) {
            stand.addTag(tag)
        }
        equipCosmeticArmor(stand, level, cosmeticHintJson)
        return stand
    }

    private fun equipCosmeticArmor(stand: ArmorStand, level: ServerLevel, cosmeticHintJson: String) {
        var chestItem: Item = Items.NETHERITE_CHESTPLATE
        var tintRgb: Int? = null
        var trimPattern: String? = null
        var trimMaterial: String? = null

        runCatching {
            val node = jsonMapper.readTree(cosmeticHintJson)
            if (node != null && node.isObject) {
                val rawChest = node.path("projectionItemId").asText("").trim().lowercase()
                if (rawChest.startsWith("minecraft:")) {
                    val id = runCatching { Identifier.parse(rawChest) }.getOrNull()
                    if (id != null) {
                        val candidate = BuiltInRegistries.ITEM.getOptional(id).orElse(Items.NETHERITE_CHESTPLATE)
                        if (candidate != Items.AIR) chestItem = candidate
                    }
                }
                if (node.has("tintRgb") && node.get("tintRgb").isNumber) {
                    tintRgb = node.get("tintRgb").asInt()
                }
                trimPattern = node.path("trimPattern").asText("").takeIf { it.isNotBlank() }
                trimMaterial = node.path("trimMaterial").asText("").takeIf { it.isNotBlank() }
            }
        }

        val lookup = level.registryAccess()
        val trim = resolveTrim(lookup, trimPattern, trimMaterial)

        val dyed = tintRgb != null
        val helm = ItemStack(if (dyed) Items.LEATHER_HELMET else Items.NETHERITE_HELMET)
        val chest = ItemStack(chestItem)
        val legs = ItemStack(if (dyed) Items.LEATHER_LEGGINGS else Items.NETHERITE_LEGGINGS)
        val boots = ItemStack(if (dyed) Items.LEATHER_BOOTS else Items.NETHERITE_BOOTS)

        for (piece in listOf(helm, chest, legs, boots)) {
            if (tintRgb != null) {
                piece.set(DataComponents.DYED_COLOR, DyedItemColor(tintRgb))
            }
            if (trim != null) {
                piece.set(DataComponents.TRIM, trim)
            }
        }
        stand.setItemSlot(EquipmentSlot.HEAD, helm)
        stand.setItemSlot(EquipmentSlot.CHEST, chest)
        stand.setItemSlot(EquipmentSlot.LEGS, legs)
        stand.setItemSlot(EquipmentSlot.FEET, boots)
    }

    private fun resolveTrim(
        lookup: net.minecraft.core.HolderLookup.Provider,
        patternId: String?,
        materialId: String?
    ): ArmorTrim? {
        if (patternId.isNullOrBlank() || materialId.isNullOrBlank()) return null
        val patternIdent = runCatching { Identifier.parse(patternId) }.getOrNull() ?: return null
        val materialIdent = runCatching { Identifier.parse(materialId) }.getOrNull() ?: return null
        val patternHolder = lookup.lookup(Registries.TRIM_PATTERN)
            .flatMap { it.get(ResourceKey.create(Registries.TRIM_PATTERN, patternIdent)) }
            .orElse(null) ?: return null
        val materialHolder = lookup.lookup(Registries.TRIM_MATERIAL)
            .flatMap { it.get(ResourceKey.create(Registries.TRIM_MATERIAL, materialIdent)) }
            .orElse(null) ?: return null
        return ArmorTrim(materialHolder, patternHolder)
    }

    private fun handleBoothInteract(player: ServerPlayer, tags: Set<String>) {
        val listingTag = tags.firstOrNull { it.startsWith(LUXURY_TAG_PREFIX) }
        if (listingTag != null) {
            val listingId = listingTag.removePrefix(LUXURY_TAG_PREFIX).toLongOrNull()
            val showcasePort = SuitCoreRuntime.capabilities.getCapability<AuctionShowcaseProviderPort>()
            if (listingId != null && showcasePort != null) {
                showcasePort.openListingDetailGui(player, listingId)
                return
            }
        }
        val curatedTag = tags.firstOrNull { it.startsWith(CURATED_TAG_PREFIX) }
        if (curatedTag != null) {
            val slotIdx = curatedTag.removePrefix(CURATED_TAG_PREFIX).toIntOrNull()
            val target = slotIdx?.let { latestTargetsBySlot[it] as? ShowroomDisplayTarget.CuratedOrTrend }
            ShowroomCuratedGui.openFor(player, initialTarget = target)
            return
        }
        val showcasePort = SuitCoreRuntime.capabilities.getCapability<AuctionShowcaseProviderPort>()
        if (showcasePort != null) {
            showcasePort.openShowroomBrowserGui(player)
        } else {
            ShowroomCuratedGui.openFor(player, initialTarget = null)
        }
    }

    fun openCuratedBrowserGui(player: ServerPlayer) {
        ShowroomCuratedGui.openFor(player, initialTarget = null)
    }
}

/**
 * Track B Curated & Trending Suit Loadout Showroom GUI (`ADR-027`):
 * - Lets players inspect curated/trending suit loadouts, view live Bazaar part quotes via [BazaarPartQuotePort],
 *   and import `SLB1:` blueprints safely via [SuitLoadoutImportPort].
 */
class ShowroomCuratedGui private constructor(
    private val viewer: ServerPlayer,
    private val focusedTarget: ShowroomDisplayTarget.CuratedOrTrend?
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {

    private var generation = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("트렌드 · 명예의 슈트 전시장")
        renderLoading()
    }

    override fun onOpen() {
        super.onOpen()
        refreshAsync(focusedTarget)
    }

    override fun onTick() {
        if (SuitCoreRuntime.isShuttingDown ||
            !ServerSessionGuard.isLivePlayer(viewer) ||
            SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED
        ) {
            close()
            return
        }
        super.onTick()
    }

    private fun renderLoading() {
        for (i in 0 until 27) clearSlot(i)
        setSlot(
            13,
            GuiElementBuilder(Items.CLOCK)
                .setName(Component.literal("전시장 데이터를 불러오는 중...").withStyle(ChatFormatting.YELLOW))
                .build()
        )
    }

    private fun refreshAsync(target: ShowroomDisplayTarget.CuratedOrTrend?) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(viewer)) {
            if (isOpen) close()
            return
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            viewer.sendSystemMessage(Component.literal("[Showroom] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            if (isOpen) close()
            return
        }
        val gen = ++generation
        val playerUuid = viewer.uuid
        val server = viewer.level().server

        SuitCoreRuntime.ioScope.launch {
            try {
                if (target != null) {
                    val importPort = SuitCoreRuntime.capabilities.getCapability<SuitLoadoutImportPort>()
                    val partDescriptions = importPort?.describeLoadoutParts(target.loadoutCode).orEmpty()
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                        if (!isOpen || gen != generation) return@runOnValidatedPlayer
                        renderDetail(target, partDescriptions)
                    }
                } else {
                    val curated = MothershipShowroomService(handle).listActiveCurated(18)
                    val showcasePort = SuitCoreRuntime.capabilities.getCapability<AuctionShowcaseProviderPort>()
                    val trending = showcasePort?.listTopTrendingSuitLoadouts(handle, 12).orEmpty()
                    val list = buildList {
                        val seen = HashSet<String>()
                        for (c in curated) {
                            if (seen.add(c.suitLoadoutCode)) {
                                add(
                                    ShowroomDisplayTarget.CuratedOrTrend(
                                        curatedId = c.curatedId,
                                        title = c.title,
                                        note = c.curatorNote,
                                        loadoutCode = c.suitLoadoutCode,
                                        cosmeticHintJson = c.cosmeticHintJson,
                                        isTrendAuto = false
                                    )
                                )
                            }
                        }
                        for ((tTitle, code) in trending) {
                            if (seen.add(code)) {
                                add(
                                    ShowroomDisplayTarget.CuratedOrTrend(
                                        curatedId = null,
                                        title = "[트렌드] $tTitle",
                                        note = "최근 경매 인기 로드아웃",
                                        loadoutCode = code,
                                        cosmeticHintJson = "{}",
                                        isTrendAuto = true
                                    )
                                )
                            }
                        }
                    }
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                        if (!isOpen || gen != generation) return@runOnValidatedPlayer
                        renderList(list)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.warn("ShowroomCuratedGui load failed", ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (isOpen) close()
                }
            }
        }
    }

    private fun renderList(entries: List<ShowroomDisplayTarget.CuratedOrTrend>) {
        for (i in 0 until 27) clearSlot(i)
        title = Component.literal("트렌드 · 명예의 전시장 (${entries.size}종)")
        if (entries.isEmpty()) {
            setSlot(
                13,
                GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("현재 전시 중인 큐레이션/트렌드 슈트가 없습니다.").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            for ((idx, entry) in entries.take(18).withIndex()) {
                val icon = if (entry.isTrendAuto) Items.BEACON else Items.NETHERITE_CHESTPLATE
                setSlot(
                    idx,
                    GuiElementBuilder(icon)
                        .setName(
                            Component.literal(entry.title)
                                .withStyle(if (entry.isTrendAuto) ChatFormatting.AQUA else ChatFormatting.GOLD)
                        )
                        .addLoreLine(Component.literal(entry.note.ifBlank { "표준 큐레이션 슈트" }).withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("클릭하여 부품 구성 확인 및 청사진 가져오기").withStyle(ChatFormatting.GREEN))
                        .setCallback(Runnable { refreshAsync(entry) })
                        .build()
                )
            }
        }

        val showcasePort = SuitCoreRuntime.capabilities.getCapability<AuctionShowcaseProviderPort>()
        if (showcasePort != null) {
            setSlot(
                22,
                GuiElementBuilder(Items.GOLD_INGOT)
                    .setName(Component.literal("럭셔리 경매 전시장 보기").withStyle(ChatFormatting.GOLD))
                    .setCallback(Runnable {
                        close()
                        showcasePort.openShowroomBrowserGui(viewer)
                    })
                    .build()
            )
        }

        setSlot(
            26,
            GuiElementBuilder(Items.BARRIER)
                .setName(Component.literal("닫기").withStyle(ChatFormatting.RED))
                .setCallback(Runnable { close() })
                .build()
        )
    }

    private fun renderDetail(
        entry: ShowroomDisplayTarget.CuratedOrTrend,
        partDescriptions: List<Pair<String, Int>>
    ) {
        for (i in 0 until 27) clearSlot(i)
        title = Component.literal("슈트 전시 상세: ${entry.title.take(20)}")

        val summaryItem = GuiElementBuilder(if (entry.isTrendAuto) Items.BEACON else Items.NETHERITE_CHESTPLATE)
            .setName(Component.literal(entry.title).withStyle(ChatFormatting.GOLD))
            .addLoreLine(Component.literal(entry.note.ifBlank { "전시장 슈트 로드아웃" }).withStyle(ChatFormatting.GRAY))
            .addLoreLine(Component.literal("부품 구성 (${partDescriptions.size}종):").withStyle(ChatFormatting.YELLOW))
        if (partDescriptions.isEmpty()) {
            summaryItem.addLoreLine(Component.literal(" - 부품 구성을 불러오지 못했습니다.").withStyle(ChatFormatting.DARK_GRAY))
        } else {
            for ((partName, count) in partDescriptions.take(8)) {
                val suffix = if (count > 1) " x$count" else ""
                summaryItem.addLoreLine(Component.literal(" - $partName$suffix").withStyle(ChatFormatting.GREEN))
            }
            if (partDescriptions.size > 8) {
                summaryItem.addLoreLine(Component.literal(" ... 외 ${partDescriptions.size - 8}종").withStyle(ChatFormatting.DARK_GRAY))
            }
        }
        setSlot(11, summaryItem.build())

        setSlot(
            15,
            GuiElementBuilder(Items.WRITABLE_BOOK)
                .setName(Component.literal("내 청사진 목록으로 가져오기").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("개인 저장소에 SLB1: 로드아웃을 복사합니다.").withStyle(ChatFormatting.GRAY))
                .glow()
                .setCallback(Runnable {
                    val importPort = SuitCoreRuntime.capabilities.getCapability<SuitLoadoutImportPort>()
                    if (importPort == null) {
                        viewer.sendSystemMessage(Component.literal("[전시장] 슈트 모듈이 활성화되지 않았습니다.").withStyle(ChatFormatting.RED))
                    } else {
                        close()
                        importPort.importLoadoutToPlayer(viewer, entry.title, entry.loadoutCode)
                    }
                })
                .build()
        )

        setSlot(
            26,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("전시장 목록으로").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable { refreshAsync(null) })
                .build()
        )
    }

    companion object {
        fun openFor(player: ServerPlayer, initialTarget: ShowroomDisplayTarget.CuratedOrTrend?) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[Showroom] 서버 종료 중에는 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return
            if (SuitGuiApi.reevaluateContainerAccess(player) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                player.sendSystemMessage(Component.literal("[Showroom] 현재 보안 구역에서 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            SuitGuiApi.prepareGuiOpen(player, "suit_mothership_showroom")
            ShowroomCuratedGui(player, initialTarget).open()
        }
    }
}
