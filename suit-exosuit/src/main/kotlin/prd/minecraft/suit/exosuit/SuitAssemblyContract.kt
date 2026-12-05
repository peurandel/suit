package prd.minecraft.suit.exosuit

/**
 * Single Source of Truth (SSOT) separating **Code-Driven Structural Rules** from
 * **Data-Driven PostgreSQL Definitions** (`suit_part_definitions`, `system_parameters`).
 *
 * - Data-Driven (zero code changes): part stats, weapon numbers, armor constraints,
 *   detach/mutability policies, and core variable slot counts within [SuitSlotLimits].
 * - Code-Driven (requires deployment): mandatory 5-slot archetype, GUI/Hotbar capacity ceilings,
 *   physics composition formula & safety clamps ([SuitAssemblyPolicy]), and registered
 *   `behavior_key` handlers ([SuitBehaviorRegistry]).
 */
object SuitSlotLimits {
    /** Maximum variable tactical active slots supported simultaneously by DB CHECK, Armory GUI, Combat Hotbar, and commands. */
    const val MAX_TACTICAL_SLOTS: Int = 6

    /** Maximum variable software/passive chip slots supported simultaneously by DB CHECK and Armory GUI. */
    const val MAX_SOFTWARE_SLOTS: Int = 4

    /** Default tactical slot count when no core is inserted in the workbench. */
    const val DEFAULT_TACTICAL_SLOTS: Int = 2

    /** Default software slot count when no core is inserted in the workbench. */
    const val DEFAULT_SOFTWARE_SLOTS: Int = 1

    /** Core 5 mandatory functional slots required to assemble any suit. */
    val REQUIRED_FUNCTIONAL_SLOTS: List<SuitPartSlot> = listOf(
        SuitPartSlot.CORE,
        SuitPartSlot.ARMOR,
        SuitPartSlot.PROPULSION,
        SuitPartSlot.FRAME,
        SuitPartSlot.MUZZLE
    )
}

/**
 * Code-driven physics composition baselines and hard safety bounds enforced by [SuitAssemblyComposer].
 */
object SuitAssemblyPolicy {
    val BASE_SPEC: SuitBakedSpec = SuitBakedSpec.STANDARD_MK1

    const val MIN_MAX_FUEL: Int = 200
    const val MIN_MAX_HEAT: Double = 40.0
    const val MIN_IMPULSE_FUEL_COST: Int = 5
    const val MIN_IMPULSE_HEAT_GAIN: Double = 1.0
    const val MIN_PASSIVE_COOLING_PER_SEC: Double = 1.0

    const val MIN_BASE_THRUST: Double = 0.45
    const val MAX_BASE_THRUST: Double = 3.0
    const val MIN_VERTICAL_LIFT: Double = 0.25
    const val MAX_VERTICAL_LIFT: Double = 2.0

    const val MIN_SCALE_MODIFIER: Double = 0.5
    const val MAX_SCALE_MODIFIER: Double = 2.0
    const val MAX_BALLISTIC_MITIGATION: Double = 0.85
    const val MAX_EXPLOSION_MITIGATION: Double = 0.85
    const val MAX_RECOIL_REDUCTION: Double = 0.95
}

/**
 * Registry of code-implemented `behavior_key` execution handlers.
 * Any data-driven part in PostgreSQL `suit_part_definitions` that specifies a `behavior_key`
 * should bind to one of these registered keys so typos fail loudly on import/load.
 */
object SuitBehaviorRegistry {
    val MUZZLE_BEHAVIORS: Set<String> = setOf(
        SuitWeaponController.BEHAVIOR_RAYCAST_RAIL,
        SuitWeaponController.BEHAVIOR_RAYCAST_ROTARY,
        SuitWeaponController.BEHAVIOR_ACOUSTIC_PULSE,
        SuitWeaponController.BEHAVIOR_NANO_CORROSIVE_BEAM,
        SuitUtilityController.BEHAVIOR_UTILITY_MINING_LASER
    )

    val TACTICAL_BEHAVIORS: Set<String> = setOf(
        SuitWeaponController.BEHAVIOR_CORROSIVE_AOE,
        SuitWeaponController.BEHAVIOR_PHASE_BLINK,
        SuitWeaponController.BEHAVIOR_NANO_COATING,
        SuitWeaponController.BEHAVIOR_THERMAL_FEEDBACK,
        SuitUtilityController.BEHAVIOR_UTILITY_ORE_SCANNER,
        SuitUtilityController.BEHAVIOR_UTILITY_PRECISION_HOVER,
        SuitUtilityController.BEHAVIOR_UTILITY_REPAIR_BEAM
    )

    val SOFTWARE_BEHAVIORS: Set<String> = setOf(
        "PASSIVE_COOLING",
        "PASSIVE_STABILIZER"
    )

    val ALL_REGISTERED_BEHAVIORS: Set<String> =
        MUZZLE_BEHAVIORS + TACTICAL_BEHAVIORS + SOFTWARE_BEHAVIORS

    /**
     * Combat behaviors that deal direct hostile damage and must be blocked inside Mothership Safezone
     * even if legacy JSON omitted `weapon_offensive: true` (`ADR-012` multi-purpose tool separation).
     */
    val DEFAULT_OFFENSIVE_BEHAVIORS: Set<String> = setOf(
        SuitWeaponController.BEHAVIOR_RAYCAST_RAIL,
        SuitWeaponController.BEHAVIOR_RAYCAST_ROTARY,
        SuitWeaponController.BEHAVIOR_ACOUSTIC_PULSE,
        SuitWeaponController.BEHAVIOR_NANO_CORROSIVE_BEAM,
        SuitWeaponController.BEHAVIOR_CORROSIVE_AOE,
        SuitWeaponController.BEHAVIOR_THERMAL_FEEDBACK
    )

    fun isRegisteredBehavior(behaviorKey: String?): Boolean {
        if (behaviorKey.isNullOrBlank()) return true
        return behaviorKey.uppercase() in ALL_REGISTERED_BEHAVIORS
    }

    fun isOffensivePart(part: SuitPartDefinition): Boolean {
        if (part.weaponOffensive) return true
        val key = part.behaviorKey?.uppercase() ?: return part.slot == SuitPartSlot.MUZZLE && part.weaponDamage > 0.0f
        return key in DEFAULT_OFFENSIVE_BEHAVIORS
    }
}
