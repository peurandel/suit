package prd.minecraft.suit.combat

import prd.minecraft.suit.core.persistence.SuitMetricsRegistry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free immutable registry of EULA-compliant SF weapons, ammo cores, and attachments (`ADR-014`, `ADR-020` M3).
 *
 * Preloaded from PostgreSQL `combat V1` (`flyway_history_combat`) on `Dispatchers.IO`,
 * read lock-free in O(1) on the Minecraft server thread (`INV-THR-001`).
 */
class CombatDefinitionRegistry {

    data class Snapshot(
        val ammoByKey: Map<String, SfAmmoDefinition>,
        val weaponsByKey: Map<String, SfWeaponDefinition>,
        val attachmentsByKey: Map<String, SfAttachmentDefinition>
    )

    private val ref = AtomicReference(defaultSnapshot())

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

    suspend fun refresh(handle: DatabaseHandle): Snapshot {
        val loaded = handle.readOnlyJdbc { conn ->
            val ammoMap = linkedMapOf<String, SfAmmoDefinition>()
            conn.prepareStatement("SELECT * FROM combat_ammo_definitions ORDER BY ammo_key").use { stmt ->
                stmt.executeQuery().use { rs ->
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
                            hitscan = rs.getBoolean("hitscan")
                        )
                        ammoMap[def.ammoKey] = def
                    }
                }
            }

            val weaponMap = linkedMapOf<String, SfWeaponDefinition>()
            conn.prepareStatement("SELECT * FROM combat_weapon_definitions ORDER BY weapon_key").use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val modes = rs.getString("fire_modes")
                            .split(',')
                            .mapNotNull { token ->
                                token.trim().takeIf { it.isNotEmpty() }?.let { raw ->
                                    runCatching { FireMode.valueOf(raw.uppercase()) }.getOrNull()
                                }
                            }
                            .distinct()
                            .ifEmpty { listOf(FireMode.SEMI) }
                        val def = SfWeaponDefinition(
                            weaponKey = rs.getString("weapon_key"),
                            displayName = rs.getString("display_name"),
                            defaultAmmoKey = rs.getString("default_ammo_key"),
                            supportedFireModes = modes,
                            rpm = rs.getInt("rpm"),
                            burstCount = rs.getInt("burst_count"),
                            magazineCapacity = rs.getInt("magazine_capacity"),
                            supportsChamberPlusOne = rs.getBoolean("supports_chamber_plus_one"),
                            drawTimeMs = rs.getInt("draw_time_ms").toLong(),
                            tacticalReloadMs = rs.getInt("tactical_reload_ms").toLong(),
                            emptyReloadMs = rs.getInt("empty_reload_ms").toLong(),
                            baseSpreadDeg = rs.getDouble("base_spread_deg"),
                            adsSpreadMultiplier = rs.getDouble("ads_spread_multiplier"),
                            verticalRecoilDeg = rs.getDouble("vertical_recoil_deg"),
                            horizontalRecoilDeg = rs.getDouble("horizontal_recoil_deg"),
                            falloff = DistanceDamageFalloff(
                                nearDistanceMeters = rs.getDouble("falloff_near_m"),
                                farDistanceMeters = rs.getDouble("falloff_far_m"),
                                minDamageRatio = rs.getDouble("falloff_min_ratio")
                            )
                        )
                        weaponMap[def.weaponKey] = def
                    }
                }
            }

            val attachMap = linkedMapOf<String, SfAttachmentDefinition>()
            conn.prepareStatement("SELECT * FROM combat_attachment_definitions ORDER BY attachment_key").use { stmt ->
                stmt.executeQuery().use { rs ->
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
                            reloadTimeMultiplier = rs.getDouble("reload_time_multiplier")
                        )
                        attachMap[def.attachmentKey] = def
                    }
                }
            }
            Snapshot(ammoMap, weaponMap, attachMap)
        }
        publish(loaded)
        return loaded
    }

    companion object {
        fun defaultSnapshot(): Snapshot {
            val ammo = listOf(
                SfAmmoDefinition("pulse_cell_std", "Pulse Cell (Standard)", ZoneShieldDamageKind.BALLISTIC_LIGHT, 6.5, 4.2, 0.015, 0.008, 0.25, 0.40, 1.75, 0.45, 0, false),
                SfAmmoDefinition("nano_dart_pod", "Nano-Dart Pod", ZoneShieldDamageKind.BALLISTIC_LIGHT, 4.0, 3.6, 0.025, 0.015, 0.15, 0.30, 1.50, 0.25, 0, false),
                SfAmmoDefinition("plasma_core_heavy", "Plasma Core (Heavy)", ZoneShieldDamageKind.BALLISTIC_HEAVY, 11.0, 3.8, 0.018, 0.010, 0.45, 0.60, 1.85, 0.70, 1, false),
                SfAmmoDefinition("rail_slug_piercing", "Rail Slug (Piercing)", ZoneShieldDamageKind.BALLISTIC_HEAVY, 16.0, 9.5, 0.004, 0.002, 0.70, 0.85, 2.20, 1.35, 3, false),
                SfAmmoDefinition("sonic_resonator", "Sonic Resonator Wave", ZoneShieldDamageKind.BALLISTIC_LIGHT, 7.5, 999.0, 0.0, 0.0, 0.55, 0.65, 1.50, 0.40, 1, true),
                SfAmmoDefinition("siege_charge_orbital", "Siege Plasma Charge", ZoneShieldDamageKind.SIEGE_EXPLOSION, 24.0, 2.8, 0.035, 0.012, 0.65, 0.75, 1.50, 1.50, 2, false),
                SfAmmoDefinition("exosuit_etc_slug", "Exosuit ETC Rail Slug", ZoneShieldDamageKind.SUIT_WEAPON, 14.0, 8.5, 0.006, 0.003, 0.60, 0.75, 2.00, 1.10, 2, false)
            ).associateBy { it.ammoKey }

            val weapons = listOf(
                SfWeaponDefinition(
                    "pulse_carbine_mk1", "Pulse Carbine Mk.I", "pulse_cell_std",
                    listOf(FireMode.SEMI, FireMode.BURST, FireMode.AUTO), 650, 3, 30, true, 400, 1500, 2100,
                    1.2, 0.35, 1.1, 0.45, DistanceDamageFalloff(20.0, 55.0, 0.55)
                ),
                SfWeaponDefinition(
                    "nano_scatter_mk1", "Nano-Dart Scatter Emitter", "nano_dart_pod",
                    listOf(FireMode.SEMI), 180, 1, 8, false, 450, 1700, 2300,
                    3.8, 0.65, 2.4, 0.90, DistanceDamageFalloff(8.0, 25.0, 0.35)
                ),
                SfWeaponDefinition(
                    "plasma_repeater_mk1", "Plasma Repeater Mk.I", "plasma_core_heavy",
                    listOf(FireMode.SEMI, FireMode.AUTO), 480, 3, 24, true, 500, 1800, 2450,
                    1.5, 0.40, 1.4, 0.60, DistanceDamageFalloff(24.0, 65.0, 0.60)
                ),
                SfWeaponDefinition(
                    "rail_lance_mk1", "Precision Rail Lance Mk.I", "rail_slug_piercing",
                    listOf(FireMode.SEMI), 90, 1, 6, true, 650, 2000, 2800,
                    0.5, 0.15, 2.8, 0.30, DistanceDamageFalloff(50.0, 140.0, 0.75)
                ),
                SfWeaponDefinition(
                    "sonic_projector_mk1", "Sonic Resonator Projector", "sonic_resonator",
                    listOf(FireMode.SEMI, FireMode.BURST), 420, 3, 20, false, 350, 1400, 1900,
                    0.8, 0.30, 0.7, 0.25, DistanceDamageFalloff(15.0, 40.0, 0.45)
                ),
                SfWeaponDefinition(
                    "exosuit_etc_rail_mk1", "Exosuit ETC Rail Muzzle", "exosuit_etc_slug",
                    listOf(FireMode.SEMI, FireMode.AUTO), 300, 3, 40, false, 300, 1600, 2200,
                    0.9, 0.35, 1.0, 0.35, DistanceDamageFalloff(35.0, 95.0, 0.65)
                )
            ).associateBy { it.weaponKey }

            val attachments = listOf(
                SfAttachmentDefinition("optic_holo_2x", AttachmentSlot.OPTIC, "Holo Telemetry Optic 2x", spreadMultiplier = 0.85, recoilMultiplier = 0.95, drawTimeDeltaMs = 30),
                SfAttachmentDefinition("emitter_focused_lens", AttachmentSlot.EMITTER, "Focused Magnetic Emitter", spreadMultiplier = 0.80, recoilMultiplier = 1.05, velocityMultiplier = 1.15, damageMultiplier = 1.05, drawTimeDeltaMs = 40),
                SfAttachmentDefinition("stabilizer_gyro_dampener", AttachmentSlot.STABILIZER, "Gyro Recoil Stabilizer", spreadMultiplier = 0.92, recoilMultiplier = 0.75, drawTimeDeltaMs = 25),
                SfAttachmentDefinition("cell_pack_extended", AttachmentSlot.CELL_PACK, "High-Capacity Energy Cell Pack", spreadMultiplier = 1.05, magazineBonus = 12, drawTimeDeltaMs = 60, reloadTimeMultiplier = 1.12),
                SfAttachmentDefinition("frame_carbon_light", AttachmentSlot.FRAME, "Ultralight Alloy Frame", recoilMultiplier = 1.08, drawTimeDeltaMs = -100, reloadTimeMultiplier = 0.90)
            ).associateBy { it.attachmentKey }

            return Snapshot(ammo, weapons, attachments)
        }
    }
}
