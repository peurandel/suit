package prd.minecraft.suit.zone

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant

/**
 * Pure deterministic Shield Timer & siege window evaluator (`ADR-015`, `ADR-016`, `INV-ZONE-004`).
 *
 * Rules:
 * - Guild ship / planet guild outpost vulnerability windows are evaluated in UTC (`dayMask` bit 0=Mon..bit 6=Sun,
 *   `startMinuteUtc` 0..1439, `durationMinutes` 30..360), including windows that wrap past UTC midnight.
 * - Schedule edits require a 48-hour maturation delay (`pendingEffectiveAt`) and are strictly locked while the
 *   owning guild has any active `WAR` diplomacy (anti-Timer-Dodge).
 * - `BREACHED` operational state is valid ONLY under an active `DUEL_COMBAT` stake or an active `WAR` whose
 *   grace period (`warGraceHours`) has elapsed AND whose owning guild zone is inside its active Shield Timer window.
 */
object ZoneShieldEvaluator {
    val SCHEDULE_CHANGE_DELAY: Duration = Duration.ofHours(48)
    val SHIELD_REBOOT_LOCKOUT: Duration = Duration.ofSeconds(30)
    const val SHIELD_REBOOT_MIN_RATIO: Double = 0.25
    const val DEFAULT_SHIELD_MAX_HP: Long = 10_000L
    const val DEFAULT_COIN_PER_HP: Long = 10L
    const val MIN_DURATION_MINUTES: Int = 30
    const val MAX_DURATION_MINUTES: Int = 360
    const val ALL_DAYS_MASK: Int = 0x7F

    fun minRebootHp(maxHp: Long): Long {
        if (maxHp <= 0L) return 0L
        return kotlin.math.ceil(maxHp.toDouble() * SHIELD_REBOOT_MIN_RATIO).toLong().coerceIn(1L, maxHp)
    }

    fun effectiveShieldDamage(rawDamage: Double, kind: ZoneShieldDamageKind): Long {
        if (!rawDamage.isFinite() || rawDamage <= 0.0) return 0L
        val scaled = rawDamage * kind.multiplier
        if (!scaled.isFinite() || scaled <= 0.0) return 0L
        return kotlin.math.ceil(scaled).toLong().coerceAtLeast(1L)
    }

    data class EffectiveShieldWindow(
        val dayMask: Int,
        val startMinuteUtc: Int,
        val durationMinutes: Int,
        val warGraceHours: Int
    )

    fun effectiveWindowAt(schedule: ZoneShieldScheduleRecord, now: Instant): EffectiveShieldWindow {
        val pendingEffective = schedule.pendingEffectiveAt
        if (pendingEffective != null && !now.isBefore(pendingEffective) &&
            schedule.pendingDayMask != null &&
            schedule.pendingStartMinuteUtc != null &&
            schedule.pendingDurationMinutes != null
        ) {
            return EffectiveShieldWindow(
                dayMask = schedule.pendingDayMask,
                startMinuteUtc = schedule.pendingStartMinuteUtc,
                durationMinutes = schedule.pendingDurationMinutes,
                warGraceHours = schedule.warGraceHours
            )
        }
        return EffectiveShieldWindow(
            dayMask = schedule.activeDayMask,
            startMinuteUtc = schedule.activeStartMinuteUtc,
            durationMinutes = schedule.activeDurationMinutes,
            warGraceHours = schedule.warGraceHours
        )
    }

    /**
     * Returns true if [now] falls inside the guild's active Shield Timer vulnerability window,
     * properly handling windows that cross UTC midnight (e.g. 23:00..01:00) with zero allocation (`OPT-02`).
     */
    fun isInsideVulnerabilityWindow(schedule: ZoneShieldScheduleRecord, now: Instant): Boolean {
        val win = effectiveWindowAt(schedule, now)
        val epochSec = now.epochSecond
        val epochDay = Math.floorDiv(epochSec, 86_400L)
        val minuteOfDay = (Math.floorMod(epochSec, 86_400L) / 60L).toInt()
        // 1970-01-01 was Thursday (index 3 when MON=0..SUN=6).
        val todayIndex = Math.floorMod(epochDay + 3L, 7L).toInt()
        val todayBit = 1 shl todayIndex

        val endMinute = win.startMinuteUtc + win.durationMinutes
        if ((win.dayMask and todayBit) != 0) {
            if (endMinute <= 1440) {
                if (minuteOfDay in win.startMinuteUtc until endMinute) return true
            } else {
                // Window starts today and wraps into tomorrow
                if (minuteOfDay >= win.startMinuteUtc) return true
            }
        }

        // Check spillover from yesterday's window past UTC midnight
        if (endMinute > 1440) {
            val yesterdayBit = 1 shl ((todayIndex + 6) % 7)
            val spilloverEnd = endMinute - 1440
            if ((win.dayMask and yesterdayBit) != 0 && minuteOfDay < spilloverEnd) {
                return true
            }
        }

        return false
    }

    /**
     * Returns the remaining [Duration] until the currently active Shield Timer vulnerability window closes,
     * or `null` if [now] is outside the window. Guarantees finite `BREACHED` durations (`INV-ZONE-004`, `OPT-02`).
     */
    fun remainingVulnerabilityDuration(schedule: ZoneShieldScheduleRecord, now: Instant): Duration? {
        val win = effectiveWindowAt(schedule, now)
        val epochSec = now.epochSecond
        val epochDay = Math.floorDiv(epochSec, 86_400L)
        val secondsOfDay = Math.floorMod(epochSec, 86_400L)
        val todayIndex = Math.floorMod(epochDay + 3L, 7L).toInt()
        val todayBit = 1 shl todayIndex
        val startSec = win.startMinuteUtc * 60L
        val durationSec = win.durationMinutes * 60L
        val endSec = startSec + durationSec

        var maxRemainingSec = -1L

        if ((win.dayMask and todayBit) != 0) {
            if (endSec <= 86400L) {
                if (secondsOfDay in startSec until endSec) {
                    maxRemainingSec = maxOf(maxRemainingSec, endSec - secondsOfDay)
                }
            } else if (secondsOfDay >= startSec) {
                maxRemainingSec = maxOf(maxRemainingSec, endSec - secondsOfDay)
            }
        }

        if (endSec > 86400L) {
            val yesterdayBit = 1 shl ((todayIndex + 6) % 7)
            val spilloverEndSec = endSec - 86400L
            if ((win.dayMask and yesterdayBit) != 0 && secondsOfDay < spilloverEndSec) {
                maxRemainingSec = maxOf(maxRemainingSec, spilloverEndSec - secondsOfDay)
            }
        }

        return if (maxRemainingSec > 0L) Duration.ofSeconds(maxRemainingSec) else null
    }

    fun isWarPastGrace(warUpdatedAt: Instant, warGraceHours: Int, now: Instant): Boolean {
        val graceDeadline = warUpdatedAt.plus(Duration.ofHours(warGraceHours.toLong()))
        return !now.isBefore(graceDeadline)
    }

    fun dayOfWeekBit(day: DayOfWeek): Int = 1 shl (day.value - 1) // MON=1->bit0 .. SUN=7->bit6
}
