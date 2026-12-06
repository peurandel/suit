package prd.minecraft.suit.exosuit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicReference

enum class RegistryLoadSource {
    DATABASE,
    DEFAULT_FALLBACK
}

data class PartRegistryLoadResult(
    val snapshot: SuitPartRegistrySnapshot,
    val source: RegistryLoadSource,
    val skippedMalformedRows: Int = 0,
    val failureCause: Throwable? = null
)

/**
 * Immutable lock-free snapshot of `suit_part_definitions` for O(1) 20 TPS server-thread reads (`INV-THR-001`).
 */
data class SuitPartRegistrySnapshot(
    val byId: Map<String, SuitPartDefinition>
) {
    fun find(partId: String): SuitPartDefinition? = byId[partId]

    fun findActive(partId: String): SuitPartDefinition? = byId[partId]?.takeIf { it.active }

    fun allActive(): List<SuitPartDefinition> = byId.values.filter { it.active }.sortedBy { it.partId }

    fun activeBySlot(slot: SuitPartSlot): List<SuitPartDefinition> =
        byId.values.filter { it.active && it.slot == slot }.sortedBy { it.partId }
}

/**
 * PostgreSQL-backed data-driven registry for all Exosuit cores and functional parts (`REQ-3A1-001`).
 *
 * - All DB reads/writes run on `Dispatchers.IO` via [DatabaseHandle.dbQuery] (`INV-THR-001`).
 * - Server thread reads only lock-free [snapshot] via [AtomicReference].
 * - Updating or retiring a definition increments its `revision` / flips `active = false`,
 *   NEVER mutating already-minted physical items or assembled suits (`INV-SPEC-IMMUTABLE`).
 * - [loadFromDatabaseOrFallback] isolates malformed DB rows and falls back to [defaultSnapshot]
 *   on database outage without crashing the server (`REQ-HARD-06`).
 */
object SuitPartRegistry {
    private val defaultParts: List<SuitPartDefinition> = buildDefaultSeeds()
    private val defaultSnapshot = SuitPartRegistrySnapshot(defaultParts.associateBy { it.partId })
    private val currentSnapshot = AtomicReference(defaultSnapshot)
    private val currentLoadSource = AtomicReference(RegistryLoadSource.DEFAULT_FALLBACK)
    private val lastErrorMessage = AtomicReference<String?>(null)
    private val registryRefreshMutex = Mutex()

    fun snapshot(): SuitPartRegistrySnapshot = currentSnapshot.get()

    fun loadSource(): RegistryLoadSource = currentLoadSource.get()

    fun lastLoadError(): String? = lastErrorMessage.get()

    fun isUsingFallbackDefaults(): Boolean = currentLoadSource.get() == RegistryLoadSource.DEFAULT_FALLBACK

    fun resetToDefaults() {
        currentSnapshot.set(defaultSnapshot)
        currentLoadSource.set(RegistryLoadSource.DEFAULT_FALLBACK)
        lastErrorMessage.set(null)
    }

    fun allActiveParts(): List<SuitPartDefinition> = currentSnapshot.get().allActive()

    fun activePartsBySlot(slot: SuitPartSlot): List<SuitPartDefinition> = currentSnapshot.get().activeBySlot(slot)

    fun findPart(partId: String): SuitPartDefinition? = currentSnapshot.get().findActive(partId)

    fun findAnyPartIncludingRetired(partId: String): SuitPartDefinition? = currentSnapshot.get().find(partId)

    fun findCore(corePartId: String): SuitPartDefinition? =
        findPart(corePartId)?.takeIf { it.slot == SuitPartSlot.CORE }

    suspend fun loadFromDatabase(db: DatabaseHandle): SuitPartRegistrySnapshot = registryRefreshMutex.withLock {
        val (loaded, skipped) = db.dbQuery { loadAllRowsFaultIsolated(jdbc()) }
        if (loaded.isEmpty()) {
            currentSnapshot.set(defaultSnapshot)
            currentLoadSource.set(RegistryLoadSource.DEFAULT_FALLBACK)
            lastErrorMessage.set(
                if (skipped > 0) "All $skipped DB part rows were malformed; using default catalog fallback"
                else "suit_part_definitions table was empty; using default catalog fallback"
            )
            return@withLock defaultSnapshot
        }
        val snap = SuitPartRegistrySnapshot(loaded.associateBy { it.partId })
        currentSnapshot.set(snap)
        currentLoadSource.set(RegistryLoadSource.DATABASE)
        lastErrorMessage.set(
            if (skipped > 0) "Skipped $skipped malformed suit_part_definitions row(s)" else null
        )
        snap
    }

    /**
     * Loads part definitions from PostgreSQL with guaranteed fallback to the bundled default catalog
     * if the DB query fails or yields zero valid rows (`REQ-HARD-06`).
     */
    suspend fun loadFromDatabaseOrFallback(db: DatabaseHandle): PartRegistryLoadResult = registryRefreshMutex.withLock {
        try {
            val (loaded, skipped) = db.dbQuery { loadAllRowsFaultIsolated(jdbc()) }
            if (loaded.isEmpty()) {
                val msg = if (skipped > 0) {
                    "All $skipped suit_part_definitions row(s) failed parsing; falling back to default catalog"
                } else {
                    "suit_part_definitions returned 0 rows; falling back to default catalog"
                }
                SuitCoreRuntime.logger.warn(msg)
                currentSnapshot.set(defaultSnapshot)
                currentLoadSource.set(RegistryLoadSource.DEFAULT_FALLBACK)
                lastErrorMessage.set(msg)
                PartRegistryLoadResult(
                    snapshot = defaultSnapshot,
                    source = RegistryLoadSource.DEFAULT_FALLBACK,
                    skippedMalformedRows = skipped
                )
            } else {
                val snap = SuitPartRegistrySnapshot(loaded.associateBy { it.partId })
                currentSnapshot.set(snap)
                currentLoadSource.set(RegistryLoadSource.DATABASE)
                lastErrorMessage.set(if (skipped > 0) "Skipped $skipped malformed row(s)" else null)
                PartRegistryLoadResult(
                    snapshot = snap,
                    source = RegistryLoadSource.DATABASE,
                    skippedMalformedRows = skipped
                )
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("Failed to load suit_part_definitions from PostgreSQL; falling back to default catalog", ex)
            currentSnapshot.set(defaultSnapshot)
            currentLoadSource.set(RegistryLoadSource.DEFAULT_FALLBACK)
            lastErrorMessage.set(ex.message ?: ex.javaClass.simpleName)
            PartRegistryLoadResult(
                snapshot = defaultSnapshot,
                source = RegistryLoadSource.DEFAULT_FALLBACK,
                failureCause = ex
            )
        }
    }

    suspend fun upsertPartDefinition(
        db: DatabaseHandle,
        definition: SuitPartDefinition
    ): SuitPartDefinition = registryRefreshMutex.withLock {
        val (saved, nextSnap, skipped) = db.dbQuery {
            val conn = jdbc()
            val savedRow = conn.prepareStatement(
                """
                INSERT INTO suit_part_definitions (
                    part_id, revision, slot_type, display_name, summary, behavior_key,
                    detach_policy, spec_json, active, created_at, updated_at
                )
                VALUES (?, 1, ?, ?, ?, ?, ?, ?::jsonb, ?, NOW(), NOW())
                ON CONFLICT (part_id) DO UPDATE
                    SET revision = suit_part_definitions.revision + 1,
                        slot_type = EXCLUDED.slot_type,
                        display_name = EXCLUDED.display_name,
                        summary = EXCLUDED.summary,
                        behavior_key = EXCLUDED.behavior_key,
                        detach_policy = EXCLUDED.detach_policy,
                        spec_json = EXCLUDED.spec_json,
                        active = EXCLUDED.active,
                        updated_at = NOW()
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, definition.partId)
                stmt.setString(2, definition.slot.name)
                stmt.setString(3, definition.displayName)
                stmt.setString(4, definition.summary)
                stmt.setString(5, definition.behaviorKey)
                stmt.setString(6, definition.detachPolicy.name)
                stmt.setString(7, definition.toSpecJson())
                stmt.setBoolean(8, definition.active)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "Expected RETURNING row from suit_part_definitions upsert" }
                    rs.toPartDefinition()
                }
            }
            val (all, skippedCount) = loadAllRowsFaultIsolated(conn)
            Triple(savedRow, SuitPartRegistrySnapshot(all.associateBy { it.partId }), skippedCount)
        }
        currentSnapshot.set(nextSnap)
        currentLoadSource.set(RegistryLoadSource.DATABASE)
        lastErrorMessage.set(if (skipped > 0) "Skipped $skipped malformed suit_part_definitions row(s)" else null)
        saved
    }

    suspend fun retirePartDefinition(db: DatabaseHandle, partId: String): Boolean = registryRefreshMutex.withLock {
        val (retired, nextSnap, skipped) = db.dbQuery {
            val conn = jdbc()
            val changed = conn.prepareStatement(
                """
                UPDATE suit_part_definitions
                SET active = FALSE, updated_at = NOW()
                WHERE part_id = ? AND active = TRUE
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, partId)
                stmt.executeUpdate() > 0
            }
            val (all, skippedCount) = loadAllRowsFaultIsolated(conn)
            Triple(changed, SuitPartRegistrySnapshot(all.associateBy { it.partId }), skippedCount)
        }
        currentSnapshot.set(nextSnap)
        currentLoadSource.set(RegistryLoadSource.DATABASE)
        lastErrorMessage.set(if (skipped > 0) "Skipped $skipped malformed suit_part_definitions row(s)" else null)
        retired
    }

    suspend fun importPartJson(db: DatabaseHandle, rawJson: String): SuitPartDefinition {
        val parsed = SuitPartDefinition.fromFullJson(rawJson)
            ?: throw IllegalArgumentException("Invalid suit part JSON definition")
        require(SuitBehaviorRegistry.isRegisteredBehavior(parsed.behaviorKey)) {
            "Unregistered behavior_key '${parsed.behaviorKey}'. Allowed: ${SuitBehaviorRegistry.ALL_REGISTERED_BEHAVIORS.sorted().joinToString(", ")}"
        }
        return upsertPartDefinition(db, parsed)
    }

    fun exportPartJson(partId: String): String? =
        currentSnapshot.get().find(partId)?.toFullJson()

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.jdbc(): Connection = jdbcConnection()

    private fun loadAllRowsFaultIsolated(conn: Connection): Pair<List<SuitPartDefinition>, Int> {
        val loaded = mutableListOf<SuitPartDefinition>()
        var skipped = 0
        conn.prepareStatement("SELECT * FROM suit_part_definitions ORDER BY slot_type ASC, part_id ASC").use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val rowId = runCatching { rs.getString("part_id") }.getOrDefault("<unknown>")
                    runCatching { rs.toPartDefinition() }
                        .onSuccess { loaded += it }
                        .onFailure { ex ->
                            skipped++
                            SuitCoreRuntime.logger.error(
                                "Skipping malformed suit_part_definitions row '{}' during registry load",
                                rowId, ex
                            )
                        }
                }
            }
        }
        return loaded to skipped
    }

    private fun ResultSet.toPartDefinition(): SuitPartDefinition = SuitPartDefinition.fromDatabaseColumns(
        partId = getString("part_id"),
        revision = getInt("revision"),
        slotType = getString("slot_type"),
        displayName = getString("display_name"),
        summary = getString("summary"),
        behaviorKey = getString("behavior_key"),
        detachPolicy = getString("detach_policy"),
        specJson = getString("spec_json"),
        active = getBoolean("active")
    )

    private fun buildDefaultSeeds(): List<SuitPartDefinition> = listOf(
        // CORES
        SuitPartDefinition(
            partId = SuitPartCatalog.CORE_STANDARD_MK1_ID,
            slot = SuitPartSlot.CORE,
            displayName = "표준 Mk.1 동력 코어",
            summary = "균형 잡힌 출력과 발열 특성을 지닌 범용 코어 (가변 전술 2 / 소프트웨어 1)",
            costCoins = 5_000L,
            projectionItemId = "minecraft:heart_of_the_sea",
            deploymentMode = SuitDeploymentMode.DIRECT_CHEST,
            mutabilityPolicy = SuitMutabilityPolicy.MUTABLE_AT_ARMORY,
            armorConstraint = ArmorConstraint.ANY,
            tacticalSlotCount = 2,
            softwareSlotCount = 3,
            usesNanoparticles = false,
            tuningFeeCoins = 500L,
            activeSlotCount = 3
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.CORE_MHD_PLASMA_ID,
            slot = SuitPartSlot.CORE,
            displayName = "MHD 펄스 플라즈마 코어",
            summary = "고출력(+400 연료, 추력 +20%) 대신 발열 누적 +45%, 중장갑(다이아/네더라이트) 전용",
            costCoins = 9_500L,
            projectionItemId = "minecraft:nether_star",
            fuelDelta = 400,
            heatCapacityDelta = 20.0,
            heatGainMultiplier = 1.45,
            thrustMultiplier = 1.20,
            deploymentMode = SuitDeploymentMode.ARMORY_GANTRY,
            mutabilityPolicy = SuitMutabilityPolicy.MUTABLE_AT_ARMORY,
            armorConstraint = ArmorConstraint(
                mode = ArmorConstraintMode.MATERIAL_WHITELIST,
                allowedMaterials = setOf("diamond", "netherite")
            ),
            tacticalSlotCount = 2,
            softwareSlotCount = 2,
            usesNanoparticles = false,
            tuningFeeCoins = 800L,
            activeSlotCount = 4
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.CORE_CRYO_ENDOTHERMIC_ID,
            slot = SuitPartSlot.CORE,
            displayName = "극저온 흡열 크라이오 코어",
            summary = "발열 누적 -65% 억제 및 냉각 +40%, 아머스탠드 도킹형(전술 5 / 소프트웨어 6)",
            costCoins = 8_500L,
            projectionItemId = "minecraft:blue_ice",
            fuelDelta = -100,
            coolingPerSecMultiplier = 1.40,
            heatGainMultiplier = 0.35,
            fuelCostMultiplier = 1.20,
            deploymentMode = SuitDeploymentMode.ARMOR_STAND_DOCK,
            mutabilityPolicy = SuitMutabilityPolicy.MUTABLE_AT_ARMORY,
            armorConstraint = ArmorConstraint.ANY,
            tacticalSlotCount = 3,
            softwareSlotCount = 6,
            usesNanoparticles = false,
            tuningFeeCoins = 700L,
            activeSlotCount = 5
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.CORE_NANO_MK61_ID,
            slot = SuitPartSlot.CORE,
            displayName = "나노 매트릭스 Mk.61 코어",
            summary = "나노입자 전개 대응 고집적 코어 (액티브 4 / 소프트웨어 6, 경량 기동)",
            costCoins = 12_000L,
            projectionItemId = "minecraft:amethyst_cluster",
            fuelDelta = 200,
            thrustMultiplier = 1.10,
            deploymentMode = SuitDeploymentMode.NANO_DEPLOY,
            mutabilityPolicy = SuitMutabilityPolicy.MUTABLE_AT_ARMORY,
            armorConstraint = ArmorConstraint.ANY,
            tacticalSlotCount = 2,
            softwareSlotCount = 6,
            usesNanoparticles = true,
            tuningFeeCoins = 1_000L,
            activeSlotCount = 4
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.CORE_SEALED_PROTOTYPE_ID,
            slot = SuitPartSlot.CORE,
            displayName = "봉인형 프로토타입 코어 (Mk.42)",
            summary = "출하 즉시 영구 봉인(SEALED)되는 원격 파츠 호출 고출력 프로토타입 코어",
            costCoins = 11_000L,
            projectionItemId = "minecraft:heavy_core",
            fuelDelta = 300,
            thrustMultiplier = 1.15,
            coolingPerSecMultiplier = 1.15,
            deploymentMode = SuitDeploymentMode.REMOTE_PARTS_SUMMON,
            mutabilityPolicy = SuitMutabilityPolicy.SEALED_ON_SHIP,
            armorConstraint = ArmorConstraint.ANY,
            tacticalSlotCount = 2,
            softwareSlotCount = 4,
            usesNanoparticles = false,
            tuningFeeCoins = 0L,
            activeSlotCount = 4
        ),

        // ARMOR MODULES
        SuitPartDefinition(
            partId = SuitPartCatalog.ARMOR_SPACED_HULL_ID,
            slot = SuitPartSlot.ARMOR,
            displayName = "중공형 다층 복합 공간 장갑",
            summary = "실탄 -45% / 폭발 -60% 경감, 대신 체적(Scale) 1.35배 및 추력 -20% (무장 +1)",
            costCoins = 3_500L,
            projectionItemId = "minecraft:netherite_chestplate",
            thrustMultiplier = 0.80,
            verticalLiftMultiplier = 0.85,
            fuelCostMultiplier = 1.20,
            scaleModifier = 1.35,
            ballisticMitigation = 0.45,
            explosionMitigation = 0.60,
            weaponHardpointModifier = 1
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.ARMOR_ERA_CASSETTE_ID,
            slot = SuitPartSlot.ARMOR,
            displayName = "방향성 폭발 반응장갑 (ERA)",
            summary = "폭발 -45% / 실탄 -25% 방호, 질량 증가로 연료 소모 +10% (탈착 시 소각)",
            detachPolicy = PartDetachPolicy.DESTROY_ON_REMOVE,
            costCoins = 3_000L,
            projectionItemId = "minecraft:diamond_chestplate",
            fuelCostMultiplier = 1.10,
            scaleModifier = 1.08,
            ballisticMitigation = 0.25,
            explosionMitigation = 0.45,
            weaponHardpointModifier = 0
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.ARMOR_STF_NANOMESH_ID,
            slot = SuitPartSlot.ARMOR,
            displayName = "전단농화 유체(STF) 나노메쉬",
            summary = "체적 페널티 0(Scale 1.0), 고속탄 -35% 방호 및 경량 기동(+5% 추력)",
            costCoins = 3_200L,
            projectionItemId = "minecraft:chainmail_chestplate",
            thrustMultiplier = 1.05,
            scaleModifier = 1.0,
            ballisticMitigation = 0.35,
            explosionMitigation = 0.10,
            weaponHardpointModifier = 0
        ),

        // PROPULSION
        SuitPartDefinition(
            partId = SuitPartCatalog.PROP_REAPER_IMPULSE_ID,
            slot = SuitPartSlot.PROPULSION,
            displayName = "사신식 로켓 도약 추진기",
            summary = "2스택 Impulse 도약(alpha=0.3, beta=0.5), 범용 안정성",
            costCoins = 2_500L,
            projectionItemId = "minecraft:firework_rocket",
            alphaOverride = 0.3,
            betaOverride = 0.5,
            maxChargesOverride = 2
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.PROP_TVC_VECTOR_ID,
            slot = SuitPartSlot.PROPULSION,
            displayName = "3차원 추력편향 가변 노즐 (TVC)",
            summary = "3스택 고기동 도약(+15% 추력), 선회 연료 소모 +35%",
            costCoins = 4_000L,
            projectionItemId = "minecraft:breeze_rod",
            fuelCostMultiplier = 1.35,
            thrustMultiplier = 1.15,
            verticalLiftMultiplier = 1.10,
            alphaOverride = 0.15,
            betaOverride = 0.35,
            maxChargesOverride = 3
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.PROP_PD_RAMJET_ID,
            slot = SuitPartSlot.PROPULSION,
            displayName = "펄스 데토네이션 램제트",
            summary = "저고도 폭발적 가속(+30% 추력), 외기 의존도 극대(alpha=0.8, beta=2.0)",
            costCoins = 3_800L,
            projectionItemId = "minecraft:blaze_rod",
            thrustMultiplier = 1.30,
            heatGainMultiplier = 1.25,
            alphaOverride = 0.8,
            betaOverride = 2.0,
            maxChargesOverride = 2
        ),

        // FRAME
        SuitPartDefinition(
            partId = SuitPartCatalog.FRAME_STANDARD_ID,
            slot = SuitPartSlot.FRAME,
            displayName = "표준 외골격 프레임",
            summary = "균형 잡힌 관절 응답과 반동 20% 저감 (기본 무장 1)",
            costCoins = 1_500L,
            projectionItemId = "minecraft:piston",
            recoilReduction = 0.20,
            weaponHardpointCount = 1
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.FRAME_GYRO_DAMPER_ID,
            slot = SuitPartSlot.FRAME,
            displayName = "카운터-토크 자이로 댐퍼 암",
            summary = "사격 수직 반동 85% 상쇄, 관성 증가로 추력 -5% (기본 무장 2)",
            costCoins = 3_000L,
            projectionItemId = "minecraft:sticky_piston",
            thrustMultiplier = 0.95,
            recoilReduction = 0.85,
            weaponHardpointCount = 2
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.FRAME_SERVO_STABILIZER_ID,
            slot = SuitPartSlot.FRAME,
            displayName = "3축 서보 유압식 관성 분배기",
            summary = "공중 사격 넉백 상쇄(반동 65% 저감) 및 수직 기동 +10% (기본 무장 2)",
            costCoins = 2_800L,
            projectionItemId = "minecraft:observer",
            verticalLiftMultiplier = 1.10,
            recoilReduction = 0.65,
            weaponHardpointCount = 2
        ),

        // MUZZLES
        SuitPartDefinition(
            partId = SuitPartCatalog.MUZZLE_ETC_RAIL_ID,
            slot = SuitPartSlot.MUZZLE,
            displayName = "ETC 전열화학 차징 포구",
            summary = "장거리 고속 관통탄(고피해, 높은 발열/연료 소모)",
            behaviorKey = "RAYCAST_RAIL",
            costCoins = 3_500L,
            projectionItemId = "minecraft:crossbow",
            heatGainMultiplier = 1.10,
            weaponRange = 48.0,
            weaponDamage = 10.0f,
            weaponFuelCost = 25,
            weaponHeatGain = 22.0,
            weaponCooldownMs = 1_500L,
            weaponOffensive = true
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.MUZZLE_ROTARY_VENTURI_ID,
            slot = SuitPartSlot.MUZZLE,
            displayName = "벤투리 다총열 로터리 포구",
            summary = "짧은 쿨다운 속사 제압 포구(연속 사격 시 빠른 과열)",
            behaviorKey = "RAYCAST_ROTARY",
            costCoins = 3_200L,
            projectionItemId = "minecraft:dispenser",
            weaponRange = 28.0,
            weaponDamage = 4.5f,
            weaponFuelCost = 8,
            weaponHeatGain = 7.0,
            weaponCooldownMs = 250L,
            weaponOffensive = true
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.MUZZLE_ACOUSTIC_CAVITATION_ID,
            slot = SuitPartSlot.MUZZLE,
            displayName = "공진 주파수 음향 집속 포구",
            summary = "근중거리 공간 장갑 무시 음파 충격 및 추진체 교란",
            behaviorKey = "ACOUSTIC_PULSE",
            costCoins = 3_400L,
            projectionItemId = "minecraft:echo_shard",
            weaponRange = 15.0,
            weaponDamage = 7.0f,
            weaponFuelCost = 18,
            weaponHeatGain = 15.0,
            weaponCooldownMs = 1_200L,
            weaponOffensive = true
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.MUZZLE_NANO_CORROSIVE_ID,
            slot = SuitPartSlot.MUZZLE,
            displayName = "고압 나노 용해 스트림",
            summary = "연속 명중 시 피해 증폭(1x -> 2x -> 3.5x) 중장갑 분쇄 빔",
            behaviorKey = "NANO_CORROSIVE_BEAM",
            costCoins = 3_800L,
            projectionItemId = "minecraft:end_rod",
            weaponRange = 24.0,
            weaponDamage = 4.0f,
            weaponFuelCost = 15,
            weaponHeatGain = 14.0,
            weaponCooldownMs = 600L,
            weaponOffensive = true
        ),

        // TACTICALS
        SuitPartDefinition(
            partId = SuitPartCatalog.TACTICAL_CORROSIVE_SHELL_ID,
            slot = SuitPartSlot.TACTICAL,
            displayName = "표식형 장갑 부식탄",
            summary = "착탄 반경 5블록 적에게 발광(Glowing) + 부식 표식 부여",
            behaviorKey = "CORROSIVE_AOE",
            costCoins = 2_200L,
            projectionItemId = "minecraft:magma_cream",
            weaponRange = 36.0,
            weaponDamage = 4.0f,
            weaponFuelCost = 30,
            weaponHeatGain = 16.0,
            weaponCooldownMs = 8_000L,
            weaponOffensive = true,
            effectRadius = 5.0
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.TACTICAL_PHASE_BLINK_ID,
            slot = SuitPartSlot.TACTICAL,
            displayName = "위상 점멸기 (Phase Blink)",
            summary = "시선 방향 최대 12블록 벽 비투과 순간이동",
            behaviorKey = "PHASE_BLINK",
            costCoins = 2_800L,
            projectionItemId = "minecraft:ender_pearl",
            weaponRange = 12.0,
            weaponFuelCost = 35,
            weaponHeatGain = 18.0,
            weaponCooldownMs = 6_000L,
            weaponOffensive = false
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.TACTICAL_NANO_COATING_ID,
            slot = SuitPartSlot.TACTICAL,
            displayName = "나노 응급 장갑 코팅",
            summary = "10초간 피해를 흡수하는 일회성 나노 보호막(Absorption) 부여",
            behaviorKey = "NANO_COATING",
            costCoins = 2_500L,
            projectionItemId = "minecraft:golden_apple",
            weaponFuelCost = 25,
            weaponHeatGain = 8.0,
            weaponCooldownMs = 12_000L,
            weaponOffensive = false,
            effectDurationTicks = 200,
            effectAmplifier = 2
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.TACTICAL_THERMAL_FEEDBACK_ID,
            slot = SuitPartSlot.TACTICAL,
            displayName = "적 에너지 역폭발 (환류)",
            summary = "대상 슈트의 누적 열량을 강제 증발시키고 고정 피해 부여",
            behaviorKey = "THERMAL_FEEDBACK",
            costCoins = 3_000L,
            projectionItemId = "minecraft:blaze_powder",
            weaponRange = 32.0,
            weaponDamage = 5.0f,
            weaponFuelCost = 30,
            weaponHeatGain = 12.0,
            weaponCooldownMs = 10_000L,
            weaponOffensive = true
        ),

        // SOFTWARE / PASSIVE CHIPS
        SuitPartDefinition(
            partId = SuitPartCatalog.SOFTWARE_THERMAL_GOVERNOR_ID,
            slot = SuitPartSlot.SOFTWARE,
            displayName = "열역학 제어 펌웨어 v1",
            summary = "패시브 냉각 +15%, 발열 누적 -10% 최적화 칩",
            behaviorKey = "PASSIVE_COOLING",
            costCoins = 2_000L,
            projectionItemId = "minecraft:comparator",
            coolingPerSecMultiplier = 1.15,
            heatGainMultiplier = 0.90
        ),
        SuitPartDefinition(
            partId = SuitPartCatalog.SOFTWARE_BALLISTIC_COPILOT_ID,
            slot = SuitPartSlot.SOFTWARE,
            displayName = "탄도 보정 코파일럿 칩",
            summary = "반동 추가 -15% 저감 및 연료 효율 +5%",
            behaviorKey = "PASSIVE_STABILIZER",
            costCoins = 2_200L,
            projectionItemId = "minecraft:repeater",
            fuelCostMultiplier = 0.95,
            recoilReduction = 0.15
        ),

        // PHASE 3A-2 / ADR-012 NON-COMBAT UTILITY MODULES
        SuitPartDefinition(
            partId = "muzzle_mining_laser",
            slot = SuitPartSlot.MUZZLE,
            displayName = "광산 채굴 레이저 (Mining Laser)",
            summary = "비전투 광석·암반 절단용 집속 레이저 (구역 보호 경계 준수, PvP 피해 0)",
            behaviorKey = SuitUtilityController.BEHAVIOR_UTILITY_MINING_LASER,
            costCoins = 6_500L,
            projectionItemId = "minecraft:golden_pickaxe",
            weaponRange = 16.0,
            weaponDamage = 0.0f,
            weaponFuelCost = 15,
            weaponHeatGain = 6.0,
            weaponCooldownMs = 250L,
            weaponOffensive = false
        ),
        SuitPartDefinition(
            partId = "tac_ore_scanner",
            slot = SuitPartSlot.TACTICAL,
            displayName = "지질 광맥 스캐너 (Ore Scanner)",
            summary = "반경 내 희귀 광맥 분포를 탐지하는 비전투 지질 스캐너",
            behaviorKey = SuitUtilityController.BEHAVIOR_UTILITY_ORE_SCANNER,
            costCoins = 5_500L,
            projectionItemId = "minecraft:compass",
            effectRadius = 16.0,
            weaponFuelCost = 25,
            weaponHeatGain = 8.0,
            weaponCooldownMs = 5_000L,
            weaponOffensive = false
        ),
        SuitPartDefinition(
            partId = "tac_precision_hover",
            slot = SuitPartSlot.TACTICAL,
            displayName = "정밀 호버 안정기 (Precision Hover)",
            summary = "고소 건축·정비 작업 시 수직 드리프트를 억제하는 정밀 자세 유지 모듈",
            behaviorKey = SuitUtilityController.BEHAVIOR_UTILITY_PRECISION_HOVER,
            costCoins = 6_000L,
            projectionItemId = "minecraft:feather",
            effectDurationTicks = 200,
            effectAmplifier = 1,
            weaponFuelCost = 20,
            weaponHeatGain = 5.0,
            weaponCooldownMs = 4_000L,
            weaponOffensive = false
        ),
        SuitPartDefinition(
            partId = "tac_repair_beam",
            slot = SuitPartSlot.TACTICAL,
            displayName = "공병 수리 빔 (Repair Beam)",
            summary = "자신 또는 아군 외골격 갑옷 내구도를 현장에서 복구하는 비전투 공병 빔",
            behaviorKey = SuitUtilityController.BEHAVIOR_UTILITY_REPAIR_BEAM,
            costCoins = 7_000L,
            projectionItemId = "minecraft:blaze_rod",
            weaponRange = 10.0,
            effectAmplifier = 15,
            weaponFuelCost = 30,
            weaponHeatGain = 10.0,
            weaponCooldownMs = 3_000L,
            weaponOffensive = false
        )
    )
}

