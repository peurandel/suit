package prd.minecraft.suit.combat

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free immutable registry of EULA-compliant SF weapons, ammo cores, and attachments (`ADR-014`, `ADR-020`, `ADR-023`).
 *
 * Preloaded from PostgreSQL `combat V1~V2` (`flyway_history_combat`) on `Dispatchers.IO`,
 * read lock-free in O(1) on the Minecraft server thread (`INV-THR-001`).
 */
class CombatDefinitionRegistry {

    data class Snapshot(
        val ammoByKey: Map<String, SfAmmoDefinition>,
        val weaponsByKey: Map<String, SfWeaponDefinition>,
        val attachmentsByKey: Map<String, SfAttachmentDefinition>
    )

    private val ref = AtomicReference(defaultSnapshot())
    private val refreshMutex = Mutex()

    fun snapshot(): Snapshot = ref.get()
    fun ammo(key: String): SfAmmoDefinition? = ref.get().ammoByKey[key]
    fun weapon(key: String): SfWeaponDefinition? = ref.get().weaponsByKey[key]
    fun attachment(key: String): SfAttachmentDefinition? = ref.get().attachmentsByKey[key]

    fun publish(snapshot: Snapshot) {
        ref.set(snapshot)
        SuitMetricsRegistry.recordSnapshotRefresh("combat")
    }

    fun resetToDefaults() {
        ref.set(defaultSnapshot())
    }

    suspend fun refresh(handle: DatabaseHandle): Snapshot = refreshMutex.withLock {
        val loaded = handle.readOnlyRepeatableReadJdbc { conn ->
            val ammoMap = linkedMapOf<String, SfAmmoDefinition>()
            conn.prepareStatement("SELECT * FROM combat_ammo_definitions ORDER BY ammo_key").use { stmt ->
                stmt.executeQuery().use { rs ->
                    val cols = columnNames(rs)
                    while (rs.next()) {
                        val def = SfAmmoDefinition(
                            ammoKey = rs.getString("ammo_key"),
                            displayName = rs.getString("display_name"),
                            shieldDamageKind = ZoneShieldDamageKind.valueOf(rs.getString("shield_damage_kind")),
                            baseDamage = rs.getDouble("base_damage"),
                            muzzleVelocityBlocksPerTick = rs.getDouble("muzzle_velocity_bpt"),
                            gravityDropPerTickSq = rs.getDouble("gravity_drop_bpt2"),
                            airDrag = rs.getDouble("air_drag"),
                            armorIgnore = rs.getDouble("armor_ignore"),
                            headshotArmorIgnore = rs.getDouble("headshot_armor_ignore"),
                            headshotMultiplier = rs.getDouble("headshot_multiplier"),
                            penetrationPower = rs.getDouble("penetration_power"),
                            maxEntityPierce = rs.getInt("max_entity_pierce"),
                            hitscan = rs.getBoolean("hitscan"),
                            pelletCount = if ("pellet_count" in cols) rs.getInt("pellet_count").coerceIn(1, 32) else 1,
                            waterDrag = if ("water_drag" in cols) rs.getDouble("water_drag").coerceIn(0.0, 0.99) else 0.50,
                            maxRicochets = if ("max_ricochets" in cols) rs.getInt("max_ricochets").coerceIn(0, SuitArmorProfile.MAX_RICOCHETS_HARD_CAP) else 1,
                            bluntDamageRatio = if ("blunt_damage_ratio" in cols) rs.getDouble("blunt_damage_ratio").coerceIn(0.0, 1.0) else 0.10,
                            explosionRadius = if ("explosion_radius" in cols) rs.getDouble("explosion_radius").coerceAtLeast(0.0) else 0.0,
                            explosionDamage = if ("explosion_damage" in cols) rs.getDouble("explosion_damage").coerceAtLeast(0.0) else 0.0,
                            detonateOnBlunt = if ("detonate_on_blunt" in cols) rs.getBoolean("detonate_on_blunt") else true,
                            detonateOnRicochet = if ("detonate_on_ricochet" in cols) rs.getBoolean("detonate_on_ricochet") else false,
                            dotKind = if ("dot_kind" in cols) parseEnum(rs.getString("dot_kind"), DotKind.NONE) else DotKind.NONE,
                            dotDurationMs = if ("dot_duration_ms" in cols) rs.getInt("dot_duration_ms").coerceAtLeast(0) else 0,
                            dotDamagePerSec = if ("dot_damage_per_sec" in cols) rs.getDouble("dot_damage_per_sec").coerceAtLeast(0.0) else 0.0
                        )
                        ammoMap[def.ammoKey] = def
                    }
                }
            }

            val weaponMap = linkedMapOf<String, SfWeaponDefinition>()
            conn.prepareStatement("SELECT * FROM combat_weapon_definitions ORDER BY weapon_key").use { stmt ->
                stmt.executeQuery().use { rs ->
                    val cols = columnNames(rs)
                    while (rs.next()) {
                        val defaultAmmo = rs.getString("default_ammo_key")
                        val modes = rs.getString("fire_modes")
                            .split(',')
                            .mapNotNull { token ->
                                token.trim().takeIf { it.isNotEmpty() }?.let { raw ->
                                    runCatching { FireMode.valueOf(raw.uppercase()) }.getOrNull()
                                }
                            }
                            .distinct()
                            .ifEmpty { listOf(FireMode.SEMI) }
                        val tacReload = rs.getInt("tactical_reload_ms").toLong()
                        val empReload = rs.getInt("empty_reload_ms").toLong()
                        val compatRaw = if ("compatible_ammo_keys" in cols) rs.getString("compatible_ammo_keys").orEmpty() else ""
                        val compat = compatRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                            .ifEmpty { listOf(defaultAmmo) }
                        val def = SfWeaponDefinition(
                            weaponKey = rs.getString("weapon_key"),
                            displayName = rs.getString("display_name"),
                            defaultAmmoKey = defaultAmmo,
                            supportedFireModes = modes,
                            rpm = rs.getInt("rpm"),
                            burstCount = rs.getInt("burst_count"),
                            magazineCapacity = rs.getInt("magazine_capacity"),
                            supportsChamberPlusOne = rs.getBoolean("supports_chamber_plus_one"),
                            drawTimeMs = rs.getInt("draw_time_ms").toLong(),
                            tacticalReloadMs = tacReload,
                            emptyReloadMs = empReload,
                            baseSpreadDeg = rs.getDouble("base_spread_deg"),
                            adsSpreadMultiplier = rs.getDouble("ads_spread_multiplier"),
                            verticalRecoilDeg = rs.getDouble("vertical_recoil_deg"),
                            horizontalRecoilDeg = rs.getDouble("horizontal_recoil_deg"),
                            falloff = DistanceDamageFalloff(
                                nearDistanceMeters = rs.getDouble("falloff_near_m"),
                                farDistanceMeters = rs.getDouble("falloff_far_m"),
                                minDamageRatio = rs.getDouble("falloff_min_ratio")
                            ),
                            feedType = if ("feed_type" in cols) parseEnum(rs.getString("feed_type"), FeedType.MAGAZINE) else FeedType.MAGAZINE,
                            compatibleAmmoKeys = compat,
                            velocityInheritance = if ("velocity_inheritance" in cols) rs.getDouble("velocity_inheritance").coerceIn(0.0, 1.0) else 0.15,
                            tacticalFeedMs = if ("tactical_feed_ms" in cols) rs.getInt("tactical_feed_ms").toLong().coerceIn(50L, tacReload) else tacReload,
                            emptyFeedMs = if ("empty_feed_ms" in cols) rs.getInt("empty_feed_ms").toLong().coerceIn(50L, empReload) else empReload,
                            perRoundFeedMs = if ("per_round_feed_ms" in cols) rs.getInt("per_round_feed_ms").toLong().coerceAtLeast(50L) else 420L,
                            burstRpm = if ("burst_rpm" in cols) rs.getInt("burst_rpm").coerceAtLeast(0) else 0,
                            burstIntervalMs = if ("burst_interval_ms" in cols) rs.getInt("burst_interval_ms").toLong().coerceAtLeast(0L) else 200L,
                            burstContinuousHold = if ("burst_continuous_hold" in cols) rs.getBoolean("burst_continuous_hold") else false,
                            boltTimeMs = if ("bolt_time_ms" in cols) rs.getInt("bolt_time_ms").toLong().coerceAtLeast(0L) else 0L,
                            unscopeOnBolt = if ("unscope_on_bolt" in cols) rs.getBoolean("unscope_on_bolt") else false,
                            chargeTimeMs = if ("charge_time_ms" in cols) rs.getInt("charge_time_ms").toLong().coerceAtLeast(0L) else 0L,
                            chargeMaxDamageMult = if ("charge_max_damage_mult" in cols) rs.getDouble("charge_max_damage_mult").coerceAtLeast(1.0) else 1.0,
                            chargeMaxVelocityMult = if ("charge_max_velocity_mult" in cols) rs.getDouble("charge_max_velocity_mult").coerceAtLeast(1.0) else 1.0,
                            chargeMaxPenMult = if ("charge_max_pen_mult" in cols) rs.getDouble("charge_max_pen_mult").coerceAtLeast(1.0) else 1.0,
                            maxHeat = if ("max_heat" in cols) rs.getDouble("max_heat").coerceAtLeast(0.0) else 0.0,
                            heatPerShot = if ("heat_per_shot" in cols) rs.getDouble("heat_per_shot").coerceAtLeast(0.0) else 0.0,
                            coolPerSec = if ("cool_per_sec" in cols) rs.getDouble("cool_per_sec").coerceAtLeast(0.0) else 0.0,
                            coolInInventory = if ("cool_in_inventory" in cols) rs.getBoolean("cool_in_inventory") else true,
                            weightKg = if ("weight_kg" in cols) rs.getDouble("weight_kg").coerceAtLeast(0.0) else 3.0,
                            inaccuracy = if ("inaccuracy_json" in cols) parseInaccuracy(rs.getString("inaccuracy_json")) else InaccuracyProfile.DEFAULT,
                            recoilPush = if ("recoil_push_json" in cols) parseRecoilPush(rs.getString("recoil_push_json")) else RecoilPushProfile.DEFAULT
                        )
                        weaponMap[def.weaponKey] = def
                    }
                }
            }

            val attachMap = linkedMapOf<String, SfAttachmentDefinition>()
            conn.prepareStatement("SELECT * FROM combat_attachment_definitions ORDER BY attachment_key").use { stmt ->
                stmt.executeQuery().use { rs ->
                    val cols = columnNames(rs)
                    while (rs.next()) {
                        val def = SfAttachmentDefinition(
                            attachmentKey = rs.getString("attachment_key"),
                            slot = AttachmentSlot.valueOf(rs.getString("slot")),
                            displayName = rs.getString("display_name"),
                            spreadMultiplier = rs.getDouble("spread_multiplier"),
                            recoilMultiplier = rs.getDouble("recoil_multiplier"),
                            velocityMultiplier = rs.getDouble("velocity_multiplier"),
                            damageMultiplier = rs.getDouble("damage_multiplier"),
                            magazineBonus = rs.getInt("magazine_bonus"),
                            drawTimeDeltaMs = rs.getInt("draw_time_delta_ms").toLong(),
                            reloadTimeMultiplier = rs.getDouble("reload_time_multiplier"),
                            weightKg = if ("weight_kg" in cols) rs.getDouble("weight_kg") else 0.0,
                            armorPenMultiplier = if ("armor_pen_multiplier" in cols) rs.getDouble("armor_pen_multiplier") else 1.0,
                            heatMultiplier = if ("heat_multiplier" in cols) rs.getDouble("heat_multiplier") else 1.0
                        )
                        attachMap[def.attachmentKey] = def
                    }
                }
            }
            Snapshot(ammoMap, weaponMap, attachMap)
        }
        publish(loaded)
        loaded
    }

    companion object {
        private val mapper = ObjectMapper()

        private fun columnNames(rs: ResultSet): Set<String> {
            val meta = rs.metaData
            val set = HashSet<String>(meta.columnCount * 2)
            for (i in 1..meta.columnCount) {
                set.add(meta.getColumnLabel(i).lowercase())
            }
            return set
        }

        private inline fun <reified E : Enum<E>> parseEnum(raw: String?, fallback: E): E {
            val token = raw?.trim()?.uppercase() ?: return fallback
            return runCatching { enumValueOf<E>(token) }.getOrDefault(fallback)
        }

        private fun parseInaccuracy(json: String?): InaccuracyProfile {
            if (json.isNullOrBlank() || json.trim() == "{}") return InaccuracyProfile.DEFAULT
            return runCatching {
                val n = mapper.readTree(json)
                InaccuracyProfile(
                    standBonusDeg = n.path("stand").asDouble(InaccuracyProfile.DEFAULT.standBonusDeg),
                    moveBonusDeg = n.path("move").asDouble(InaccuracyProfile.DEFAULT.moveBonusDeg),
                    sneakBonusDeg = n.path("sneak").asDouble(InaccuracyProfile.DEFAULT.sneakBonusDeg),
                    proneBonusDeg = n.path("prone").asDouble(InaccuracyProfile.DEFAULT.proneBonusDeg),
                    airborneBonusDeg = n.path("airborne").asDouble(InaccuracyProfile.DEFAULT.airborneBonusDeg)
                )
            }.getOrDefault(InaccuracyProfile.DEFAULT)
        }

        private fun parseRecoilPush(json: String?): RecoilPushProfile {
            if (json.isNullOrBlank() || json.trim() == "{}") return RecoilPushProfile.DEFAULT
            return runCatching {
                val n = mapper.readTree(json)
                RecoilPushProfile(
                    standImpulse = n.path("stand").asDouble(RecoilPushProfile.DEFAULT.standImpulse),
                    sneakImpulse = n.path("sneak").asDouble(RecoilPushProfile.DEFAULT.sneakImpulse),
                    proneImpulse = n.path("prone").asDouble(RecoilPushProfile.DEFAULT.proneImpulse),
                    airborneImpulse = n.path("airborne").asDouble(RecoilPushProfile.DEFAULT.airborneImpulse)
                )
            }.getOrDefault(RecoilPushProfile.DEFAULT)
        }

        fun defaultSnapshot(): Snapshot {
            val ammo = listOf(
                SfAmmoDefinition("pulse_cell_std", "Pulse Cell (Standard)", ZoneShieldDamageKind.BALLISTIC_LIGHT, 6.5, 4.2, 0.015, 0.008, 0.25, 0.40, 1.75, 0.45, 0, false),
                SfAmmoDefinition("pulse_cell_ap", "Pulse Cell (Piercing)", ZoneShieldDamageKind.BALLISTIC_LIGHT, 5.8, 4.8, 0.012, 0.006, 0.50, 0.65, 1.80, 0.95, 1, false, waterDrag = 0.45),
                SfAmmoDefinition("pulse_cell_he", "Pulse Cell (Explosive)", ZoneShieldDamageKind.BALLISTIC_HEAVY, 4.5, 3.6, 0.020, 0.010, 0.15, 0.25, 1.00, 0.25, 0, false, waterDrag = 0.55, explosionRadius = 2.2, explosionDamage = 7.5, detonateOnBlunt = true, detonateOnRicochet = false),
                SfAmmoDefinition("pulse_cell_inc", "Pulse Cell (Thermal)", ZoneShieldDamageKind.BALLISTIC_LIGHT, 5.6, 4.0, 0.016, 0.009, 0.20, 0.35, 1.65, 0.40, 0, false, waterDrag = 0.60, maxRicochets = 0, dotKind = DotKind.IGNITE, dotDurationMs = 2000, dotDamagePerSec = 1.5),
                SfAmmoDefinition("nano_dart_pod", "Nano-Dart Pod", ZoneShieldDamageKind.BALLISTIC_LIGHT, 28.0, 3.6, 0.025, 0.015, 0.15, 0.30, 1.50, 0.25, 0, false, pelletCount = 8, maxRicochets = 0),
                SfAmmoDefinition("plasma_core_heavy", "Plasma Core (Heavy)", ZoneShieldDamageKind.BALLISTIC_HEAVY, 11.0, 3.8, 0.018, 0.010, 0.45, 0.60, 1.85, 0.70, 1, false),
                SfAmmoDefinition("rail_slug_piercing", "Rail Slug (Piercing)", ZoneShieldDamageKind.BALLISTIC_HEAVY, 16.0, 9.5, 0.004, 0.002, 0.70, 0.85, 2.20, 1.35, 3, false),
                SfAmmoDefinition("sonic_resonator", "Sonic Resonator Wave", ZoneShieldDamageKind.BALLISTIC_LIGHT, 7.5, 999.0, 0.0, 0.0, 0.55, 0.65, 1.50, 0.40, 1, true, maxRicochets = 0),
                SfAmmoDefinition("siege_charge_orbital", "Siege Plasma Charge", ZoneShieldDamageKind.SIEGE_EXPLOSION, 24.0, 2.8, 0.035, 0.012, 0.65, 0.75, 1.50, 1.50, 0, false, explosionRadius = 4.0, explosionDamage = 28.0, detonateOnBlunt = true, detonateOnRicochet = true),
                SfAmmoDefinition("exosuit_etc_slug", "Exosuit ETC Rail Slug", ZoneShieldDamageKind.SUIT_WEAPON, 14.0, 8.5, 0.006, 0.003, 0.60, 0.75, 2.00, 1.10, 2, false),
                SfAmmoDefinition("exosuit_rotary_cell", "Exosuit Rotary Link Cell", ZoneShieldDamageKind.SUIT_WEAPON, 5.0, 5.2, 0.012, 0.007, 0.35, 0.50, 1.60, 0.65, 0, false, waterDrag = 0.45)
            ).associateBy { it.ammoKey }

            val weapons = listOf(
                SfWeaponDefinition(
                    "pulse_carbine_mk1", "Pulse Carbine Mk.I", "pulse_cell_std",
                    listOf(FireMode.SEMI, FireMode.BURST, FireMode.AUTO), 650, 3, 30, true, 400, 1500, 2100,
                    1.2, 0.35, 1.1, 0.45, DistanceDamageFalloff(20.0, 55.0, 0.55),
                    compatibleAmmoKeys = listOf("pulse_cell_std", "pulse_cell_ap", "pulse_cell_he", "pulse_cell_inc"),
                    tacticalFeedMs = 1150, emptyFeedMs = 1650, burstRpm = 900, burstIntervalMs = 220, weightKg = 3.2
                ),
                SfWeaponDefinition(
                    "nano_scatter_mk1", "Nano-Dart Scatter Emitter", "nano_dart_pod",
                    listOf(FireMode.SEMI), 180, 1, 8, false, 450, 1700, 2300,
                    3.8, 0.65, 2.4, 0.90, DistanceDamageFalloff(8.0, 25.0, 0.35),
                    feedType = FeedType.ROUND_BY_ROUND, perRoundFeedMs = 420, weightKg = 3.8
                ),
                SfWeaponDefinition(
                    "plasma_repeater_mk1", "Plasma Repeater Mk.I", "plasma_core_heavy",
                    listOf(FireMode.SEMI, FireMode.AUTO), 480, 3, 24, true, 500, 1800, 2450,
                    1.5, 0.40, 1.4, 0.60, DistanceDamageFalloff(24.0, 65.0, 0.60),
                    tacticalFeedMs = 1350, emptyFeedMs = 1900,
                    maxHeat = 100.0, heatPerShot = 6.5, coolPerSec = 20.0, weightKg = 4.5
                ),
                SfWeaponDefinition(
                    "rail_lance_mk1", "Precision Rail Lance Mk.I", "rail_slug_piercing",
                    listOf(FireMode.SEMI), 90, 1, 6, true, 650, 2000, 2800,
                    0.5, 0.15, 2.8, 0.30, DistanceDamageFalloff(50.0, 140.0, 0.75),
                    tacticalFeedMs = 1500, emptyFeedMs = 2200,
                    boltTimeMs = 550, unscopeOnBolt = true,
                    chargeTimeMs = 600, chargeMaxDamageMult = 1.6, chargeMaxVelocityMult = 1.35, chargeMaxPenMult = 1.5,
                    weightKg = 6.2
                ),
                SfWeaponDefinition(
                    "sonic_projector_mk1", "Sonic Resonator Projector", "sonic_resonator",
                    listOf(FireMode.SEMI, FireMode.BURST), 420, 3, 20, false, 350, 1400, 1900,
                    0.8, 0.30, 0.7, 0.25, DistanceDamageFalloff(15.0, 40.0, 0.45),
                    tacticalFeedMs = 1050, emptyFeedMs = 1450, weightKg = 2.6
                ),
                SfWeaponDefinition(
                    "exosuit_etc_rail_mk1", "Exosuit ETC Rail Muzzle", "exosuit_etc_slug",
                    listOf(FireMode.SEMI, FireMode.AUTO), 300, 3, 40, false, 300, 1600, 2200,
                    0.9, 0.35, 1.0, 0.35, DistanceDamageFalloff(35.0, 95.0, 0.65),
                    feedType = FeedType.BELT_FED_DIRECT,
                    compatibleAmmoKeys = listOf("exosuit_etc_slug", "rail_slug_piercing"),
                    velocityInheritance = 0.25, maxHeat = 100.0, heatPerShot = 12.0, coolPerSec = 18.0, weightKg = 0.0
                ),
                SfWeaponDefinition(
                    "exosuit_rotary_mk1", "Exosuit Rotary Link Muzzle", "exosuit_rotary_cell",
                    listOf(FireMode.AUTO), 1200, 3, 200, false, 250, 1000, 1000,
                    1.8, 0.55, 0.55, 0.40, DistanceDamageFalloff(22.0, 60.0, 0.50),
                    feedType = FeedType.BELT_FED_DIRECT,
                    compatibleAmmoKeys = listOf("exosuit_rotary_cell", "pulse_cell_std"),
                    velocityInheritance = 0.25, maxHeat = 100.0, heatPerShot = 4.0, coolPerSec = 22.0, weightKg = 0.0
                )
            ).associateBy { it.weaponKey }

            val attachments = listOf(
                SfAttachmentDefinition("optic_holo_2x", AttachmentSlot.OPTIC, "Holo Telemetry Optic 2x", spreadMultiplier = 0.85, recoilMultiplier = 0.95, drawTimeDeltaMs = 30, weightKg = 0.3),
                SfAttachmentDefinition("emitter_focused_lens", AttachmentSlot.EMITTER, "Focused Magnetic Emitter", spreadMultiplier = 0.80, recoilMultiplier = 1.05, velocityMultiplier = 1.15, damageMultiplier = 1.05, drawTimeDeltaMs = 40, weightKg = 0.5, armorPenMultiplier = 1.15),
                SfAttachmentDefinition("stabilizer_gyro_dampener", AttachmentSlot.STABILIZER, "Gyro Recoil Stabilizer", spreadMultiplier = 0.92, recoilMultiplier = 0.75, drawTimeDeltaMs = 25, weightKg = 0.6, heatMultiplier = 0.90),
                SfAttachmentDefinition("cell_pack_extended", AttachmentSlot.CELL_PACK, "High-Capacity Energy Cell Pack", spreadMultiplier = 1.05, magazineBonus = 12, drawTimeDeltaMs = 60, reloadTimeMultiplier = 1.12, weightKg = 0.9),
                SfAttachmentDefinition("frame_carbon_light", AttachmentSlot.FRAME, "Ultralight Alloy Frame", recoilMultiplier = 1.08, drawTimeDeltaMs = -100, reloadTimeMultiplier = 0.90, weightKg = -0.8)
            ).associateBy { it.attachmentKey }

            return Snapshot(ammo, weapons, attachments)
        }
    }
}
