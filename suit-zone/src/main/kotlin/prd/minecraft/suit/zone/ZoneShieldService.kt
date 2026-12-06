package prd.minecraft.suit.zone

import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.fetchDbNow
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.social.CanonicalUuidPair
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Protoss Plasma Shield scheduling, operational state transitions, battery recharge, and checkpoint
 * persistence operations extracted from [ZoneService] (`ADR-020` M1).
 */
internal class ZoneShieldService(
    private val db: DatabaseHandle,
    private val snapshotCache: ZoneSnapshotCache,
    private val shieldCombatEngine: ZoneShieldCombatEngine?,
    private val duelVerifier: ZoneDuelVerifier
) {

    /**
     * Schedules a Shield Timer vulnerability window update with a mandatory 48-hour maturation delay (`ADR-016`).
     * Strictly rejected if the owning guild currently has any active `WAR` diplomacy (anti-Timer-Dodge).
     */
    suspend fun scheduleShieldWindow(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        dayMask: Int,
        startMinuteUtc: Int,
        durationMinutes: Int
    ): ZoneActionResult<ZoneShieldScheduleRecord> {
        if (dayMask !in 1..ZoneShieldEvaluator.ALL_DAYS_MASK) {
            return ZoneActionResult.fail("요일 마스크는 1~127 사이여야 합니다.")
        }
        if (startMinuteUtc !in 0..1439) {
            return ZoneActionResult.fail("시작 시각(UTC 분)은 0~1439 사이여야 합니다.")
        }
        if (durationMinutes !in ZoneShieldEvaluator.MIN_DURATION_MINUTES..ZoneShieldEvaluator.MAX_DURATION_MINUTES) {
            return ZoneActionResult.fail("취약 시간대 지속 시간은 ${ZoneShieldEvaluator.MIN_DURATION_MINUTES}~${ZoneShieldEvaluator.MAX_DURATION_MINUTES}분이어야 합니다.")
        }

        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-17: Global lock DAG users -> guilds -> zones
            SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!zone.zoneType.isSiegeableGuildRoot() || zone.ownerGuildId == null) {
                return@dbQuery ZoneActionResult.fail("방어막 취약 시간대는 길드 함선/행성 거점에만 설정할 수 있습니다.")
            }
            if (!ZoneSqlSupport.canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("방어막 시간대를 변경할 권한(ZONE_MANAGE)이 없습니다.")
            }

            // Anti-Timer-Dodge: forbid changing Shield Timer while guild has any active WAR
            if (!isAdmin && ZoneSqlSupport.hasAnyActiveWar(jdbc, zone.ownerGuildId)) {
                return@dbQuery ZoneActionResult.fail("전쟁(WAR) 진행 중에는 방어막 취약 시간대를 변경할 수 없습니다 (INV-ZONE-004).")
            }

            val updated = jdbc.prepareStatement(
                """
                INSERT INTO zone_shield_schedules
                    (zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes,
                     pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                     war_grace_hours, shield_max_hp, shield_hp, shield_invulnerable, updated_by, updated_at)
                VALUES (?, 127, 720, 120, ?, ?, ?, NOW() + INTERVAL '48 hours', 24, ?, ?, FALSE, ?, NOW())
                ON CONFLICT (zone_id) DO UPDATE
                    SET active_day_mask = CASE
                            WHEN zone_shield_schedules.pending_effective_at IS NOT NULL AND zone_shield_schedules.pending_effective_at <= NOW()
                            THEN zone_shield_schedules.pending_day_mask
                            ELSE zone_shield_schedules.active_day_mask
                        END,
                        active_start_minute_utc = CASE
                            WHEN zone_shield_schedules.pending_effective_at IS NOT NULL AND zone_shield_schedules.pending_effective_at <= NOW()
                            THEN zone_shield_schedules.pending_start_minute_utc
                            ELSE zone_shield_schedules.active_start_minute_utc
                        END,
                        active_duration_minutes = CASE
                            WHEN zone_shield_schedules.pending_effective_at IS NOT NULL AND zone_shield_schedules.pending_effective_at <= NOW()
                            THEN zone_shield_schedules.pending_duration_minutes
                            ELSE zone_shield_schedules.active_duration_minutes
                        END,
                        pending_day_mask = EXCLUDED.pending_day_mask,
                        pending_start_minute_utc = EXCLUDED.pending_start_minute_utc,
                        pending_duration_minutes = EXCLUDED.pending_duration_minutes,
                        pending_effective_at = NOW() + INTERVAL '48 hours',
                        updated_by = EXCLUDED.updated_by,
                        updated_at = NOW()
                RETURNING active_day_mask, active_start_minute_utc, active_duration_minutes,
                          pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                          war_grace_hours, shield_max_hp, shield_hp, shield_epoch, shield_reboot_locked_until, shield_invulnerable
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.setInt(2, dayMask)
                stmt.setInt(3, startMinuteUtc)
                stmt.setInt(4, durationMinutes)
                stmt.setLong(5, ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP)
                stmt.setLong(6, ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP)
                stmt.setObject(7, actorUuid)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    ZoneShieldScheduleRecord(
                        zoneId = zoneId,
                        activeDayMask = rs.getInt("active_day_mask"),
                        activeStartMinuteUtc = rs.getInt("active_start_minute_utc"),
                        activeDurationMinutes = rs.getInt("active_duration_minutes"),
                        pendingDayMask = rs.getInt("pending_day_mask"),
                        pendingStartMinuteUtc = rs.getInt("pending_start_minute_utc"),
                        pendingDurationMinutes = rs.getInt("pending_duration_minutes"),
                        pendingEffectiveAt = rs.getTimestamp("pending_effective_at").toInstant(),
                        warGraceHours = rs.getInt("war_grace_hours"),
                        shieldMaxHp = rs.getLong("shield_max_hp"),
                        shieldHp = rs.getLong("shield_hp"),
                        shieldEpoch = rs.getLong("shield_epoch"),
                        shieldRebootLockedUntil = rs.getTimestamp("shield_reboot_locked_until")?.toInstant(),
                        shieldInvulnerable = rs.getBoolean("shield_invulnerable")
                    )
                }
            }
            ZoneSqlSupport.recordAudit(jdbc, zoneId, "SHIELD_SCHEDULE_PENDING", actorUuid, null, """{"dayMask":$dayMask,"startMin":$startMinuteUtc,"durationMin":$durationMinutes}""")
            ZoneActionResult.ok("방어막 취약 시간대 변경이 예약되었습니다 (48시간 후 자동 발효).", updated)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Transitions a zone's [ZoneOperationalState] while strictly enforcing `INV-ZONE-004` & Protoss Plasma Shield rules:
     * - For ANY guild zone (`GUILD_SHIP`, `GUILD_OUTPOST`, `GUILD_SUBZONE`), non-admin `MANUAL` transition to
     *   `SHIELD_ENGAGED` or `BREACHED` is strictly forbidden (subzones inherit parent state; blocks landlord cabin rugpull).
     * - Under `WAR_SHIELD_TIMER`, an enemy warring guild member opens siege into `SHIELD_ENGAGED` (if `shield_hp > 0`)
     *   or `BREACHED` (only once `shield_hp == 0`), always bounded by `remainingVulnerabilityDuration`.
     * - Defenders cannot cancel active `SHIELD_ENGAGED`, `BREACHED`, or `DUEL_COMBAT` early via `MANUAL`.
     */
    suspend fun transitionOperationalState(
        actorUuid: UUID?,
        isAdmin: Boolean,
        zoneId: UUID,
        targetState: ZoneOperationalState,
        reason: ZoneStateReason,
        duration: Duration? = null,
        evaluationNow: Instant? = null
    ): ZoneActionResult<ZoneOperationalState> {
        if (duration != null && (duration < ZoneService.MIN_DURATION || duration > ZoneService.MAX_STATE_DURATION)) {
            return ZoneActionResult.fail("상태 지속 시간이 유효하지 않습니다.")
        }
        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            val now = evaluationNow ?: jdbc.fetchDbNow()
            val currentEffectiveState = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
                ZoneOperationalState.SAFE_HARBOR
            } else {
                zone.operationalState
            }

            if (reason == ZoneStateReason.ADMIN_OVERRIDE && !isAdmin) {
                return@dbQuery ZoneActionResult.fail("관리자만 ADMIN_OVERRIDE를 사용할 수 있습니다.")
            }
            val isAdminOverride = isAdmin && reason == ZoneStateReason.ADMIN_OVERRIDE

            // Audit C-05 / INV-ZONE-004: Protect active SHIELD_ENGAGED, BREACHED, and DUEL_COMBAT from early cancel,
            // reason overwrite, OR same-state expiry shortening (e.g., 60s siege abortion via `SHIELD_ENGAGED DUEL 1`).
            // Only exceptions for non-admins:
            // (1) Active WAR already ended for a WAR_SHIELD_TIMER siege, or
            // (2) Valid hostile WAR_SHIELD_TIMER -> SHIELD_ENGAGED preempting an active DUEL_COMBAT.
            if ((currentEffectiveState == ZoneOperationalState.SHIELD_ENGAGED ||
                    currentEffectiveState == ZoneOperationalState.BREACHED ||
                    currentEffectiveState == ZoneOperationalState.DUEL_COMBAT) &&
                !isAdminOverride
            ) {
                val warAlreadyEnded = (currentEffectiveState == ZoneOperationalState.BREACHED ||
                        currentEffectiveState == ZoneOperationalState.SHIELD_ENGAGED) &&
                    zone.stateReason == ZoneStateReason.WAR_SHIELD_TIMER &&
                    zone.ownerGuildId != null &&
                    !ZoneSqlSupport.hasAnyActiveWar(jdbc, zone.ownerGuildId) &&
                    targetState != currentEffectiveState
                val warPreemptingDuel = currentEffectiveState == ZoneOperationalState.DUEL_COMBAT &&
                    targetState == ZoneOperationalState.SHIELD_ENGAGED &&
                    reason == ZoneStateReason.WAR_SHIELD_TIMER
                if (!warAlreadyEnded && !warPreemptingDuel) {
                    return@dbQuery ZoneActionResult.fail(
                        "진행 중인 ${currentEffectiveState.name} 상태는 종료 시각 이전에 수동 해제·덮어쓰기·단축할 수 없습니다 (INV-ZONE-004)."
                    )
                }
            }

            // Subzones inherit siege/combat states from their parent root; forbid non-admin direct siege/duel transitions on subzones!
            if (zone.zoneType == ZoneType.GUILD_SUBZONE &&
                (targetState == ZoneOperationalState.BREACHED ||
                        targetState == ZoneOperationalState.SHIELD_ENGAGED ||
                        targetState == ZoneOperationalState.DUEL_COMBAT) &&
                !isAdminOverride
            ) {
                return@dbQuery ZoneActionResult.fail(
                    "하위 구역(GUILD_SUBZONE)은 직접 ${targetState.name} 상태로 전환할 수 없으며 부모 구역의 상태를 상속합니다 (INV-ZONE-005)."
                )
            }

            var effectiveDuration: Duration? = duration

            val isSiegeTarget = targetState == ZoneOperationalState.BREACHED || targetState == ZoneOperationalState.SHIELD_ENGAGED
            if (isSiegeTarget && zone.zoneType.isSiegeableGuildRoot()) {
                when (reason) {
                    ZoneStateReason.ADMIN_OVERRIDE -> {
                        if (!isAdmin) return@dbQuery ZoneActionResult.fail("관리자만 ADMIN_OVERRIDE를 사용할 수 있습니다.")
                    }
                    ZoneStateReason.DUEL -> {
                        // Audit C-05: DUEL can NEVER directly set BREACHED or SHIELD_ENGAGED (prevents landlord tenant-loot rugpull & siege bypass).
                        return@dbQuery ZoneActionResult.fail(
                            "결투(DUEL) 사유로는 ${targetState.name} 상태를 직접 설정할 수 없습니다. 결투는 검증된 DUEL_COMBAT만 허용됩니다 (INV-ZONE-004, INV-ZONE-005)."
                        )
                    }
                    ZoneStateReason.WAR_SHIELD_TIMER -> {
                        val ownerGuildId = zone.ownerGuildId
                            ?: return@dbQuery ZoneActionResult.fail("길드 소유 구역이 아닙니다.")
                        val schedule = ZoneSqlSupport.loadShieldSchedule(jdbc, zoneId)
                            ?: return@dbQuery ZoneActionResult.fail("방어막 취약 시간대 스케줄이 설정되지 않았습니다.")
                        val relevantWarUpdatedAt = if (isAdmin) {
                            ZoneSqlSupport.findOldestActiveWarUpdatedAt(jdbc, ownerGuildId)
                                ?: return@dbQuery ZoneActionResult.fail("활성 전쟁(WAR)이 없어 공성을 개시할 수 없습니다 (INV-ZONE-004).")
                        } else {
                            val caller = actorUuid
                                ?: return@dbQuery ZoneActionResult.fail("전쟁 공성 전환에는 인증된 공격측 길드원 신원이 필요합니다.")
                            ZoneSqlSupport.findActiveWarUpdatedAtForActor(jdbc, caller, ownerGuildId)
                                ?: return@dbQuery ZoneActionResult.fail("대상 길드와 활성 전쟁(WAR) 중인 적대 길드원만 공성을 개시할 수 있습니다 (INV-ZONE-004).")
                        }
                        if (!ZoneShieldEvaluator.isWarPastGrace(relevantWarUpdatedAt, schedule.warGraceHours, now)) {
                            return@dbQuery ZoneActionResult.fail("전쟁 유예 시간(${schedule.warGraceHours}시간)이 아직 종료되지 않았습니다 (INV-ZONE-004).")
                        }
                        val remainingWindow = ZoneShieldEvaluator.remainingVulnerabilityDuration(schedule, now)
                            ?: return@dbQuery ZoneActionResult.fail("현재 시각은 방어측 방어막 취약 시간대(Shield Timer)가 아닙니다 (INV-ZONE-004).")

                        // Protoss Plasma Shield invariant: cannot jump straight to BREACHED while Shield HP > 0!
                        if (targetState == ZoneOperationalState.BREACHED && !schedule.shieldInvulnerable && schedule.shieldHp > 0L) {
                            return@dbQuery ZoneActionResult.fail(
                                "방어막 잔여 체력(${schedule.shieldHp}/${schedule.shieldMaxHp})이 남아 있습니다. 먼저 SHIELD_ENGAGED로 공성을 개시해 방어막을 파괴하세요!"
                            )
                        }
                        if (schedule.shieldInvulnerable) {
                            return@dbQuery ZoneActionResult.fail("영구 과충전(무적) 방어막 구역은 공성으로 전환할 수 없습니다.")
                        }

                        // Strictly bound siege duration to the remaining Shield Timer window (never permanent NULL!)
                        effectiveDuration = if (duration == null) {
                            remainingWindow
                        } else if (duration > remainingWindow) {
                            remainingWindow
                        } else {
                            duration
                        }
                    }
                    ZoneStateReason.MANUAL -> {
                        return@dbQuery ZoneActionResult.fail("길드 함선/거점은 수동으로 ${targetState.name} 전환할 수 없습니다 (INV-ZONE-004).")
                    }
                }
            } else if (targetState == ZoneOperationalState.DUEL_COMBAT && !isAdminOverride) {
                // Audit C-05: Non-admin DUEL_COMBAT requires DUEL reason, verified mutual-duel SPI, no active WAR, and bounded duration.
                if (reason != ZoneStateReason.DUEL) {
                    return@dbQuery ZoneActionResult.fail(
                        "DUEL_COMBAT 상태는 수동(MANUAL)으로 설정할 수 없으며 상호 합의된 결투(DUEL)를 통해서만 진입할 수 있습니다 (INV-ZONE-004)."
                    )
                }
                if (actorUuid == null || !ZoneSqlSupport.canManageZone(jdbc, actorUuid, false, zone, leaderUuid)) {
                    return@dbQuery ZoneActionResult.fail("결투 상태 전환 권한이 없습니다.")
                }
                if (zone.ownerGuildId != null && ZoneSqlSupport.hasAnyActiveWar(jdbc, zone.ownerGuildId)) {
                    return@dbQuery ZoneActionResult.fail("활성 전쟁(WAR) 중인 길드 구역은 결투(DUEL_COMBAT)를 개시할 수 없습니다 (INV-ZONE-004).")
                }
                if (!duelVerifier.isMutualDuelAuthorized(zoneId, actorUuid, now)) {
                    return@dbQuery ZoneActionResult.fail("상호 합의된 유효 결투 계약이 확인되지 않아 DUEL_COMBAT으로 전환할 수 없습니다 (INV-ZONE-004).")
                }
                val requestedDuelDuration = duration ?: ZoneService.DEFAULT_DUEL_DURATION
                if (requestedDuelDuration > ZoneService.MAX_DUEL_DURATION) {
                    return@dbQuery ZoneActionResult.fail(
                        "결투(DUEL_COMBAT) 지속 시간은 최대 ${ZoneService.MAX_DUEL_DURATION.toMinutes()}분 이하여야 합니다 (INV-ZONE-004)."
                    )
                }
                effectiveDuration = requestedDuelDuration
            } else {
                if (!isAdmin && (actorUuid == null || !ZoneSqlSupport.canManageZone(jdbc, actorUuid, false, zone, leaderUuid))) {
                    return@dbQuery ZoneActionResult.fail("구역 운용 상태를 변경할 권한이 없습니다.")
                }
            }

            if (effectiveDuration == null) {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?, state_reason = ?, state_expires_at = NULL, updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, targetState.name)
                    stmt.setString(2, reason.name)
                    stmt.setObject(3, zoneId)
                    stmt.executeUpdate()
                }
            } else if (evaluationNow != null) {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?, state_reason = ?, state_expires_at = ?, updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, targetState.name)
                    stmt.setString(2, reason.name)
                    stmt.setTimestamp(3, Timestamp.from(evaluationNow.plus(effectiveDuration)))
                    stmt.setObject(4, zoneId)
                    stmt.executeUpdate()
                }
            } else {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?, state_reason = ?, state_expires_at = NOW() + (? * INTERVAL '1 millisecond'), updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, targetState.name)
                    stmt.setString(2, reason.name)
                    stmt.setLong(3, effectiveDuration.toMillis())
                    stmt.setObject(4, zoneId)
                    stmt.executeUpdate()
                }
            }

            ZoneSqlSupport.recordAudit(jdbc, zoneId, "STATE_CHANGED", actorUuid, null, """{"state":"${targetState.name}","reason":"${reason.name}"}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}'의 상태를 ${targetState.name}(으)로 전환했습니다.", targetState)
        }
        if (result.success) {
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Protoss Plasma Shield HP Persistence, Collapse & Resource-Powered Battery
    // -------------------------------------------------------------------------

    /**
     * Asynchronously checkpoints in-memory shield HP to PostgreSQL (`C-08`).
     * When [expectedEpoch] is provided, enforces BOTH `shield_epoch = ?` AND monotonic downward `shield_hp > ?`
     * so a stale async checkpoint can NEVER overwrite a newer paid Shield Battery recharge or admin config!
     */
    suspend fun persistShieldHpCheckpoint(
        zoneId: UUID,
        currentHp: Long,
        expectedEpoch: Long? = null
    ): Boolean = db.dbQuery {
        val jdbc = jdbcConnection()
        val clampedHp = currentHp.coerceAtLeast(0L)
        if (expectedEpoch != null) {
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                  AND shield_epoch = ?
                  AND shield_hp > LEAST(shield_max_hp, GREATEST(0, ?))
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, clampedHp)
                stmt.setObject(2, zoneId)
                stmt.setLong(3, expectedEpoch)
                stmt.setLong(4, clampedHp)
                stmt.executeUpdate() > 0
            }
        } else {
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                  AND shield_hp > LEAST(shield_max_hp, GREATEST(0, ?))
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, clampedHp)
                stmt.setObject(2, zoneId)
                stmt.setLong(3, clampedHp)
                stmt.executeUpdate() > 0
            }
        }
    }

    /**
     * Persists multiple dirty shield HP checkpoints in a single PostgreSQL transaction using JDBC batching (`O-09`),
     * ordered deterministically by `zone_id` to prevent lock-order inversions.
     */
    suspend fun persistShieldHpCheckpointsBatch(
        checkpoints: Map<UUID, ShieldCheckpoint>
    ): Int {
        if (checkpoints.isEmpty()) return 0
        return db.dbQuery {
            val jdbc = jdbcConnection()
            val ordered = checkpoints.entries.sortedWith { a, b -> CanonicalUuidPair.compareUnsigned(a.key, b.key) }
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                  AND shield_epoch = ?
                  AND shield_hp > LEAST(shield_max_hp, GREATEST(0, ?))
                """.trimIndent()
            ).use { stmt ->
                for ((zoneId, cp) in ordered) {
                    val clampedHp = cp.hp.coerceAtLeast(0L)
                    stmt.setLong(1, clampedHp)
                    stmt.setObject(2, zoneId)
                    stmt.setLong(3, cp.epoch)
                    stmt.setLong(4, clampedHp)
                    stmt.addBatch()
                }
                stmt.executeBatch().count { it > 0 }
            }
        }
    }

    /**
     * Atomically collapses a `SHIELD_ENGAGED` (or `DUEL_COMBAT`) zone to `BREACHED` when Protoss Shield HP reaches 0,
     * setting a 30-second overload reboot lockout (`shield_reboot_locked_until`) and advancing `shield_epoch` (`C-08`).
     */
    suspend fun collapseShieldToBreached(
        zoneId: UUID,
        nowOverride: Instant? = null
    ): ZoneActionResult<ZoneOperationalState> {
        var committedEpoch: Long? = null
        val result: ZoneActionResult<ZoneOperationalState> = db.dbQuery {
            val jdbc = jdbcConnection()
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId)
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            val schedule = ZoneSqlSupport.loadShieldScheduleForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("방어막 스케줄이 존재하지 않습니다.")
            if (schedule.shieldInvulnerable) {
                return@dbQuery ZoneActionResult.fail("무적 방어막 구역은 붕괴되지 않습니다.")
            }

            val now = nowOverride ?: jdbc.fetchDbNow()
            val effectiveState = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
                ZoneOperationalState.SAFE_HARBOR
            } else {
                zone.operationalState
            }
            if (effectiveState != ZoneOperationalState.SHIELD_ENGAGED && effectiveState != ZoneOperationalState.DUEL_COMBAT) {
                return@dbQuery ZoneActionResult.fail("현재 방어막 교전 상태가 아닙니다 (${effectiveState.name}).")
            }

            val lockoutUntil = now.plus(ZoneShieldEvaluator.SHIELD_REBOOT_LOCKOUT)
            committedEpoch = jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = 0,
                    shield_epoch = shield_epoch + 1,
                    shield_reboot_locked_until = ?,
                    updated_at = NOW()
                WHERE zone_id = ?
                RETURNING shield_epoch
                """.trimIndent()
            ).use { stmt ->
                stmt.setTimestamp(1, Timestamp.from(lockoutUntil))
                stmt.setObject(2, zoneId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong("shield_epoch") else schedule.shieldEpoch + 1L
                }
            }

            jdbc.prepareStatement(
                """
                UPDATE zones
                SET operational_state = 'BREACHED',
                    updated_at = NOW()
                WHERE zone_id = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.executeUpdate()
            }

            ZoneSqlSupport.recordAudit(jdbc, zoneId, "SHIELD_COLLAPSED", null, null, """{"lockoutSeconds":${ZoneShieldEvaluator.SHIELD_REBOOT_LOCKOUT.seconds}}""")
            val collapsedEpoch: Long = committedEpoch
            shieldCombatEngine?.let { engine ->
                engine.recordEpochDamageWatermark(zoneId, collapsedEpoch, engine.currentTotalDamage(zoneId))
            }
            ZoneActionResult.ok("구역 '${zone.zoneKey}'의 프로토스 방어막이 붕괴되어 BREACHED 상태에 진입했습니다!", ZoneOperationalState.BREACHED)
        }
        if (result.success) {
            shieldCombatEngine?.applyAuthoritativeHp(
                zoneId = zoneId,
                newHp = 0L,
                maxHp = shieldCombatEngine.maxHp(zoneId).coerceAtLeast(1L),
                invulnerable = false,
                newEpoch = committedEpoch
            )
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Resource-powered Protoss Shield Battery recharge (`ADR-016`, `INV-CNC-002`, `C-08`):
     * - No free auto-regen; defenders spend atomic `users.balance` coins (or future Phase 3B battery cells via [costProvider]).
     * - Global lock DAG strictly preserved: `users` -> `guilds` -> `zones` -> `zone_shield_schedules`.
     * - Advances `shield_epoch = shield_epoch + 1` so stale async checkpoints can never clobber paid HP, and applies
     *   an additive delta to live combat memory so concurrent hits during the DB TX are never erased.
     */
    suspend fun rechargeShieldBattery(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        requestedHp: Long,
        costProvider: ShieldBatteryCostProvider = ShieldBatteryCostProvider.DEFAULT,
        nowOverride: Instant? = null
    ): ZoneActionResult<ShieldRechargeResult> {
        if (requestedHp <= 0L || requestedHp > ZoneService.MAX_SHIELD_HP) {
            return ZoneActionResult.fail("충전할 실드 HP는 1 이상 ${ZoneService.MAX_SHIELD_HP} 이하여야 합니다.")
        }

        var committedCapturedDamage = 0L
        val result: ZoneActionResult<ShieldRechargeResult> = db.dbQuery {
            val jdbc = jdbcConnection()
            // Global lock order: 1. users -> 2. guilds -> 3. zones -> 4. zone_shield_schedules
            val currentBalance = ZoneSqlSupport.lockUserBalanceForUpdate(jdbc, actorUuid)
                ?: return@dbQuery ZoneActionResult.fail("플레이어 계정을 찾을 수 없습니다.")

            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId) else null
            val zone = ZoneSqlSupport.lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            val authorized = isAdmin ||
                ZoneSqlSupport.canManageZone(jdbc, actorUuid, false, zone, leaderUuid) ||
                (zone.ownerGuildId != null && ZoneSqlSupport.isMemberOfGuild(jdbc, actorUuid, zone.ownerGuildId))
            if (!authorized) {
                return@dbQuery ZoneActionResult.fail("이 구역의 실드 배터리를 충전할 권한이 없습니다.")
            }

            val schedule = ZoneSqlSupport.loadShieldScheduleForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("방어막 스케줄이 존재하지 않는 구역입니다.")
            if (schedule.shieldInvulnerable || schedule.shieldMaxHp <= 0L) {
                return@dbQuery ZoneActionResult.fail("영구 과충전(무적) 방어막은 별도 충전이 필요하지 않습니다.")
            }

            // Capture consistent (hp, epoch, totalDamageDealt) once from live combat engine so damage already
            // incorporated into this recharge tx is never double-subtracted on epoch advance.
            val engine = shieldCombatEngine
            val liveState = engine?.readLiveState(zoneId)
            val effectiveCurrentHp: Long
            val capturedDamage: Long
            if (liveState != null && liveState.epoch == schedule.shieldEpoch) {
                effectiveCurrentHp = liveState.hp.coerceIn(0L, schedule.shieldHp)
                capturedDamage = liveState.totalDamageDealt
            } else if (liveState != null && liveState.epoch < schedule.shieldEpoch) {
                val prevWatermark = engine.damageWatermarkForEpoch(zoneId, schedule.shieldEpoch)
                if (prevWatermark != null) {
                    val extraDamage = (liveState.totalDamageDealt - prevWatermark).coerceAtLeast(0L)
                    effectiveCurrentHp = (schedule.shieldHp - extraDamage).coerceIn(0L, schedule.shieldHp)
                    capturedDamage = liveState.totalDamageDealt
                } else {
                    effectiveCurrentHp = schedule.shieldHp
                    capturedDamage = liveState.totalDamageDealt
                }
            } else {
                effectiveCurrentHp = schedule.shieldHp
                capturedDamage = liveState?.totalDamageDealt ?: 0L
            }
            val missingHp = (schedule.shieldMaxHp - effectiveCurrentHp).coerceAtLeast(0L)
            if (missingHp <= 0L) {
                return@dbQuery ZoneActionResult.fail("방어막이 이미 최대치(${schedule.shieldMaxHp} HP)입니다.")
            }
            val hpToAdd = requestedHp.coerceAtMost(missingHp)
            val nextHp = effectiveCurrentHp + hpToAdd

            val now = nowOverride ?: jdbc.fetchDbNow()
            val isWindowStillActive = zone.stateExpiresAt == null || now.isBefore(zone.stateExpiresAt)
            val currentEffectiveState = if (!isWindowStillActive) ZoneOperationalState.SAFE_HARBOR else zone.operationalState

            var rebootedState: ZoneOperationalState? = null
            if (currentEffectiveState == ZoneOperationalState.BREACHED) {
                val lockedUntil = schedule.shieldRebootLockedUntil
                if (!isAdmin && lockedUntil != null && now.isBefore(lockedUntil)) {
                    val remainingSec = Duration.between(now, lockedUntil).seconds.coerceAtLeast(1L)
                    return@dbQuery ZoneActionResult.fail(
                        "방어막 붕괴 과부하 락아웃 중입니다 (${remainingSec}초 후 배터리 재가동 가능)."
                    )
                }
                val minReboot = ZoneShieldEvaluator.minRebootHp(schedule.shieldMaxHp)
                if (nextHp < minReboot) {
                    return@dbQuery ZoneActionResult.fail(
                        "붕괴된 방어막을 재가동하려면 최소 ${minReboot} HP(최대 실드의 25%) 이상 일괄 충전해야 합니다."
                    )
                }
                rebootedState = when {
                    isWindowStillActive && zone.stateReason == ZoneStateReason.WAR_SHIELD_TIMER ->
                        ZoneOperationalState.SHIELD_ENGAGED
                    isWindowStillActive && zone.stateReason == ZoneStateReason.DUEL ->
                        ZoneOperationalState.DUEL_COMBAT
                    else ->
                        ZoneOperationalState.SAFE_HARBOR
                }
            }

            val coinCost = if (isAdmin) {
                0L
            } else {
                try {
                    costProvider.calculateCoinCost(zone, hpToAdd)
                } catch (_: ArithmeticException) {
                    return@dbQuery ZoneActionResult.fail("실드 배터리 비용 계산 범위를 초과했습니다.")
                }
            }
            if (coinCost < 0L) {
                return@dbQuery ZoneActionResult.fail("실드 배터리 비용이 유효하지 않습니다.")
            }
            if (coinCost > 0L) {
                if (currentBalance < coinCost) {
                    return@dbQuery ZoneActionResult.fail("잔고가 부족합니다 (필요: ${coinCost} 코인, 보유: ${currentBalance} 코인).")
                }
                jdbc.prepareStatement("UPDATE users SET balance = balance - ? WHERE uuid = ? AND balance >= ?").use { stmt ->
                    stmt.setLong(1, coinCost)
                    stmt.setObject(2, actorUuid)
                    stmt.setLong(3, coinCost)
                    val debited = stmt.executeUpdate()
                    if (debited == 0) {
                        return@dbQuery ZoneActionResult.fail("잔고 차감에 실패했습니다.")
                    }
                }
            }

            val nextEpoch = jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = ?,
                    shield_epoch = shield_epoch + 1,
                    shield_reboot_locked_until = CASE WHEN ? THEN NULL ELSE shield_reboot_locked_until END,
                    updated_by = ?,
                    updated_at = NOW()
                WHERE zone_id = ?
                RETURNING shield_epoch
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, nextHp)
                stmt.setBoolean(2, rebootedState != null)
                stmt.setObject(3, actorUuid)
                stmt.setObject(4, zoneId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong("shield_epoch") else schedule.shieldEpoch + 1L
                }
            }

            if (rebootedState != null) {
                jdbc.prepareStatement(
                    """
                    UPDATE zones
                    SET operational_state = ?,
                        updated_at = NOW()
                    WHERE zone_id = ?
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, rebootedState.name)
                    stmt.setObject(2, zoneId)
                    stmt.executeUpdate()
                }
            }

            val eventType = if (rebootedState != null) "SHIELD_REBOOTED" else "SHIELD_RECHARGED"
            ZoneSqlSupport.recordAudit(
                jdbc,
                zoneId,
                eventType,
                actorUuid,
                null,
                """{"addedHp":$hpToAdd,"currentHp":$nextHp,"maxHp":${schedule.shieldMaxHp},"cost":$coinCost,"epoch":$nextEpoch,"rebooted":"${rebootedState?.name ?: ""}"}"""
            )
            committedCapturedDamage = capturedDamage
            shieldCombatEngine?.recordEpochDamageWatermark(zoneId, nextEpoch, capturedDamage)

            val msg = if (rebootedState != null) {
                "실드 배터리 ${hpToAdd} HP 충전(${coinCost} 코인)! 방어막이 ${rebootedState.name} 상태로 재가동되었습니다 (${nextHp}/${schedule.shieldMaxHp} HP)."
            } else {
                "실드 배터리 ${hpToAdd} HP 충전 완료(${coinCost} 코인): ${nextHp}/${schedule.shieldMaxHp} HP"
            }
            ZoneActionResult.ok(
                msg,
                ShieldRechargeResult(
                    zoneId = zoneId,
                    previousHp = effectiveCurrentHp,
                    currentHp = nextHp,
                    maxHp = schedule.shieldMaxHp,
                    costPaid = coinCost,
                    rebootedState = rebootedState,
                    addedHp = hpToAdd,
                    shieldEpoch = nextEpoch
                )
            )
        }

        if (result.success && result.data != null) {
            val d = result.data
            // Audit C-08 / AUD-01: Pass committedDbHp alongside additive delta for out-of-order concurrent recharges.
            shieldCombatEngine?.applyRechargeDelta(
                zoneId = zoneId,
                addedHp = d.addedHp,
                maxHp = d.maxHp,
                newEpoch = d.shieldEpoch,
                invulnerable = false,
                committedDbHp = d.currentHp,
                capturedDamage = committedCapturedDamage
            )
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }

    /**
     * Admin configuration for Protoss Plasma Shield capacity/invulnerability (also enables `ADR-012` Mothership Cataclysm defense events).
     */
    suspend fun configureShieldParams(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        maxHp: Long,
        currentHp: Long = maxHp,
        invulnerable: Boolean = false
    ): ZoneActionResult<ZoneShieldScheduleRecord> {
        if (!isAdmin) return ZoneActionResult.fail("방어막 용량 및 무적 모드는 관리자만 구성할 수 있습니다.")
        if (maxHp !in 0L..ZoneService.MAX_SHIELD_HP) {
            return ZoneActionResult.fail("최대 실드 HP는 0~${ZoneService.MAX_SHIELD_HP} 사이여야 합니다.")
        }
        val clampedHp = currentHp.coerceIn(0L, maxHp)

        val result = db.dbQuery {
            val jdbc = jdbcConnection()
            // H-17: Global lock DAG users -> guilds -> zones
            SuitEconomyApi.ensureUserRow(jdbc, actorUuid)
            SuitEconomyApi.lockUserForNoKeyUpdate(jdbc, actorUuid)
            val preGuildId = ZoneSqlSupport.findZoneOwnerGuildId(jdbc, zoneId)
            if (preGuildId != null) ZoneSqlSupport.lockGuildLeader(jdbc, preGuildId)
            val zone = ZoneSqlSupport.lockZoneForNoKeyUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            val updated = jdbc.prepareStatement(
                """
                INSERT INTO zone_shield_schedules
                    (zone_id, active_day_mask, active_start_minute_utc, active_duration_minutes,
                     war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable, shield_epoch, updated_by, updated_at)
                VALUES (?, 127, 720, 120, 24, ?, ?, NULL, ?, 1, ?, NOW())
                ON CONFLICT (zone_id) DO UPDATE
                    SET shield_max_hp = EXCLUDED.shield_max_hp,
                        shield_hp = EXCLUDED.shield_hp,
                        shield_reboot_locked_until = NULL,
                        shield_invulnerable = EXCLUDED.shield_invulnerable,
                        shield_epoch = zone_shield_schedules.shield_epoch + 1,
                        updated_by = EXCLUDED.updated_by,
                        updated_at = NOW()
                RETURNING active_day_mask, active_start_minute_utc, active_duration_minutes,
                          pending_day_mask, pending_start_minute_utc, pending_duration_minutes, pending_effective_at,
                          war_grace_hours, shield_max_hp, shield_hp, shield_reboot_locked_until, shield_invulnerable, shield_epoch
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.setLong(2, maxHp)
                stmt.setLong(3, clampedHp)
                stmt.setBoolean(4, invulnerable)
                stmt.setObject(5, actorUuid)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    ZoneShieldScheduleRecord(
                        zoneId = zoneId,
                        activeDayMask = rs.getInt("active_day_mask"),
                        activeStartMinuteUtc = rs.getInt("active_start_minute_utc"),
                        activeDurationMinutes = rs.getInt("active_duration_minutes"),
                        pendingDayMask = rs.getObject("pending_day_mask")?.let { (it as Number).toInt() },
                        pendingStartMinuteUtc = rs.getObject("pending_start_minute_utc")?.let { (it as Number).toInt() },
                        pendingDurationMinutes = rs.getObject("pending_duration_minutes")?.let { (it as Number).toInt() },
                        pendingEffectiveAt = rs.getTimestamp("pending_effective_at")?.toInstant(),
                        warGraceHours = rs.getInt("war_grace_hours"),
                        shieldMaxHp = rs.getLong("shield_max_hp"),
                        shieldHp = rs.getLong("shield_hp"),
                        shieldRebootLockedUntil = rs.getTimestamp("shield_reboot_locked_until")?.toInstant(),
                        shieldInvulnerable = rs.getBoolean("shield_invulnerable"),
                        shieldEpoch = rs.getLong("shield_epoch")
                    )
                }
            }
            ZoneSqlSupport.recordAudit(jdbc, zoneId, "SHIELD_CONFIGURED", actorUuid, null, """{"maxHp":$maxHp,"hp":$clampedHp,"invulnerable":$invulnerable,"epoch":${updated.shieldEpoch}}""")
            shieldCombatEngine?.let { engine ->
                engine.recordEpochDamageWatermark(zoneId, updated.shieldEpoch, engine.currentTotalDamage(zoneId))
            }
            ZoneActionResult.ok("구역 '${zone.zoneKey}' 방어막 설정 완료 (${clampedHp}/${maxHp} HP, invulnerable=$invulnerable).", updated)
        }
        if (result.success && result.data != null) {
            shieldCombatEngine?.applyAuthoritativeHp(
                zoneId = zoneId,
                newHp = result.data.shieldHp,
                maxHp = result.data.shieldMaxHp,
                invulnerable = result.data.shieldInvulnerable,
                newEpoch = result.data.shieldEpoch
            )
            snapshotCache.refreshBestEffort(db)
        }
        return result
    }
}
