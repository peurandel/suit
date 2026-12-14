package prd.minecraft.suit.config

/**
 * Global master mode governing all Mothership public services (`ADR-028`).
 */
enum class GovernanceMasterMode {
    PER_SERVICE,
    OPERATOR
}

/**
 * Per-service governance authority mode (`ADR-028`, `INV-GOV-001`):
 * - `OPERATOR`: Administrators directly govern the service; non-operator Council proposals for it are blocked.
 * - `SUPERVISED`: Council may vote on proposals, which always enter `AWAITING_OPS_REVIEW` for final admin sign-off.
 * - `COUNCIL`: Council-governed policies and decrees execute automatically upon quorum passage
 *   (constitutional `planets.law.*` / `indemnityTiers` still always remain `OPS_MANUAL_REVIEW` per `INV-MSH-002`).
 */
enum class GovernanceMode(val koreanLabel: String) {
    OPERATOR("운영자 직할"),
    SUPERVISED("의회 발의·운영자 승인"),
    COUNCIL("의회 자치")
}

/**
 * All 8 Mothership-owned / Council-governed service domains that can be independently transitioned
 * from early-launch `OPERATOR` control to `SUPERVISED` or `COUNCIL` self-governance.
 */
enum class MothershipGovernanceService(
    val key: String,
    val displayName: String,
    val paramKey: String
) {
    BAZAAR("bazaar", "바자 정책·세율", "mothership.governance.mode.bazaar"),
    AUCTION("auction", "경매장 정책·한도", "mothership.governance.mode.auction"),
    SHOWROOM("showroom", "모선 전시장", "mothership.governance.mode.showroom"),
    TREASURY_EVENTS("treasury_events", "모선 국고·이벤트", "mothership.governance.mode.treasury_events"),
    SAFEZONE_ARMORY("safezone_armory", "안전구역·무기고·방어막", "mothership.governance.mode.safezone_armory"),
    CIVIC_SANCTIONS("civic_sanctions", "시민 사법 제재", "mothership.governance.mode.civic_sanctions"),
    NAVIGATION_SECURITY("navigation_security", "모선 항법·궤도 보안", "mothership.governance.mode.navigation_security"),
    COUNCIL_APPOINTMENTS("council_appointments", "의회·핵심인물 임명", "mothership.governance.mode.council_appointments")
}

/**
 * Lock-free 20 TPS governance mode resolver backed by [DynamicParameterRegistry.snapshot] (`INV-THR-001`, `INV-GOV-001`).
 */
object MothershipGovernanceRegistry {
    const val MASTER_PARAM_KEY: String = "mothership.governance.master_mode"

    fun masterMode(snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot()): GovernanceMasterMode {
        val raw = snapshot.rawValueOrNull(MASTER_PARAM_KEY)?.trim()?.uppercase()
            ?: return GovernanceMasterMode.PER_SERVICE
        return when (raw) {
            "PER_SERVICE" -> GovernanceMasterMode.PER_SERVICE
            else -> GovernanceMasterMode.OPERATOR
        }
    }

    fun rawMode(
        service: MothershipGovernanceService,
        snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot()
    ): GovernanceMode {
        val raw = snapshot.rawValueOrNull(service.paramKey)?.trim()?.uppercase()
            ?: return GovernanceMode.OPERATOR
        return when (raw) {
            "OPERATOR" -> GovernanceMode.OPERATOR
            "SUPERVISED" -> GovernanceMode.SUPERVISED
            "COUNCIL" -> GovernanceMode.COUNCIL
            else -> GovernanceMode.OPERATOR
        }
    }

    fun effectiveMode(
        service: MothershipGovernanceService,
        snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot()
    ): GovernanceMode {
        if (masterMode(snapshot) == GovernanceMasterMode.OPERATOR) {
            return GovernanceMode.OPERATOR
        }
        return rawMode(service, snapshot)
    }

    fun isAnyServiceOpenToCouncil(
        snapshot: SystemParameterSnapshot = DynamicParameterRegistry.snapshot()
    ): Boolean = MothershipGovernanceService.entries.any { effectiveMode(it, snapshot) != GovernanceMode.OPERATOR }

    fun findServiceOrNull(rawKey: String): MothershipGovernanceService? {
        val clean = rawKey.trim()
        if (clean.isEmpty()) return null
        return MothershipGovernanceService.entries.firstOrNull {
            it.key.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true)
        }
    }

    /**
     * Maps a `system_parameters.param_key` to its owning Mothership governance domain (`null` if not council-votable).
     */
    fun serviceForParameterKey(paramKey: String): MothershipGovernanceService? = when {
        paramKey.startsWith("bazaar.") -> MothershipGovernanceService.BAZAAR
        paramKey.startsWith("auction.") -> MothershipGovernanceService.AUCTION
        paramKey.startsWith("showroom.") -> MothershipGovernanceService.SHOWROOM
        paramKey == "mothership.safezone.enabled" ||
            paramKey == "mothership.safezone.radius" ||
            paramKey == "mothership.safezone.protect_blocks" ||
            paramKey.startsWith("suit.armory.") ||
            paramKey.startsWith("suit.death.") ||
            paramKey.startsWith("suit.legacy_") ||
            paramKey.startsWith("suit.starter_core.") ||
            paramKey.startsWith("zone.shield.") -> MothershipGovernanceService.SAFEZONE_ARMORY
        paramKey.startsWith("planets.law.") -> MothershipGovernanceService.NAVIGATION_SECURITY
        else -> null
    }

    fun validateGovernanceParamValue(paramKey: String, rawValue: String) {
        if (paramKey == MASTER_PARAM_KEY) {
            val normalized = rawValue.trim().uppercase()
            require(normalized == "PER_SERVICE" || normalized == "OPERATOR") {
                "$paramKey must be PER_SERVICE or OPERATOR, got '$rawValue'"
            }
            return
        }
        if (MothershipGovernanceService.entries.any { it.paramKey == paramKey }) {
            val normalized = rawValue.trim().uppercase()
            require(normalized == "OPERATOR" || normalized == "SUPERVISED" || normalized == "COUNCIL") {
                "$paramKey must be OPERATOR, SUPERVISED, or COUNCIL, got '$rawValue'"
            }
        }
    }
}
