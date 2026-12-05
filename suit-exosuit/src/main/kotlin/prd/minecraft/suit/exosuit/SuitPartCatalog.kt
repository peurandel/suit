package prd.minecraft.suit.exosuit

/**
 * Beginner checklist guide preset: NEVER spawns free parts, only guides the player
 * and auto-places matching physical parts already owned in their inventory (`REQ-3A1-006`).
 */
data class SuitArmoryPreset(
    val presetId: String,
    val displayName: String,
    val description: String,
    val corePartId: String,
    val armorPartId: String,
    val propulsionPartId: String,
    val framePartId: String,
    val muzzlePartId: String,
    val tacticalPartIds: List<String>,
    val softwarePartIds: List<String> = emptyList(),
    val projectionItemId: String = "minecraft:netherite_chestplate",
    val tintRgb: Int? = null
) {
    fun requiredFunctionalPartIds(): List<String> = buildList {
        add(armorPartId)
        add(propulsionPartId)
        add(framePartId)
        add(muzzlePartId)
        addAll(tacticalPartIds)
        addAll(softwarePartIds)
    }

    fun toRecipe(): SuitLoadoutRecipe = SuitLoadoutRecipe(
        corePartId = corePartId,
        armorPartId = armorPartId,
        propulsionPartId = propulsionPartId,
        framePartId = framePartId,
        hotbarSlots = SuitPartLoadout.defaultHotbarSlots(listOf(muzzlePartId), tacticalPartIds),
        softwarePartIds = softwarePartIds
    )
}

/**
 * Facade over [SuitPartRegistry] providing well-known default part IDs and beginner checklist presets.
 * All part stats are sourced dynamically from PostgreSQL `suit_part_definitions` via [SuitPartRegistry].
 */
object SuitPartCatalog {
    const val CORE_STANDARD_MK1_ID = "core_standard_mk1"
    const val CORE_MHD_PLASMA_ID = "core_mhd_plasma"
    const val CORE_CRYO_ENDOTHERMIC_ID = "core_cryo_endothermic"
    const val CORE_NANO_MK61_ID = "core_nano_mk61"
    const val CORE_SEALED_PROTOTYPE_ID = "core_sealed_prototype"

    const val ARMOR_SPACED_HULL_ID = "armor_spaced_hull"
    const val ARMOR_ERA_CASSETTE_ID = "armor_era_cassette"
    const val ARMOR_STF_NANOMESH_ID = "armor_stf_nanomesh"

    const val PROP_REAPER_IMPULSE_ID = "prop_reaper_impulse"
    const val PROP_TVC_VECTOR_ID = "prop_tvc_vector"
    const val PROP_PD_RAMJET_ID = "prop_pd_ramjet"

    const val FRAME_STANDARD_ID = "frame_standard"
    const val FRAME_GYRO_DAMPER_ID = "frame_gyro_damper"
    const val FRAME_SERVO_STABILIZER_ID = "frame_servo_stabilizer"

    const val MUZZLE_ETC_RAIL_ID = "muzzle_etc_rail"
    const val MUZZLE_ROTARY_VENTURI_ID = "muzzle_rotary_venturi"
    const val MUZZLE_ACOUSTIC_CAVITATION_ID = "muzzle_acoustic_cavitation"
    const val MUZZLE_NANO_CORROSIVE_ID = "muzzle_nano_corrosive"

    const val TACTICAL_CORROSIVE_SHELL_ID = "tactical_corrosive_shell"
    const val TACTICAL_PHASE_BLINK_ID = "tactical_phase_blink"
    const val TACTICAL_NANO_COATING_ID = "tactical_nano_coating"
    const val TACTICAL_THERMAL_FEEDBACK_ID = "tactical_thermal_feedback"

    const val SOFTWARE_THERMAL_GOVERNOR_ID = "software_thermal_governor"
    const val SOFTWARE_BALLISTIC_COPILOT_ID = "software_ballistic_copilot"

    val PRESET_MOBILITY = SuitArmoryPreset(
        presetId = "mobility",
        displayName = "기동형 인터셉터 슈트",
        description = "STF 나노메쉬 + TVC 가변 노즐 + ETC 레일 포구 + 위상 점멸",
        corePartId = CORE_STANDARD_MK1_ID,
        armorPartId = ARMOR_STF_NANOMESH_ID,
        propulsionPartId = PROP_TVC_VECTOR_ID,
        framePartId = FRAME_SERVO_STABILIZER_ID,
        muzzlePartId = MUZZLE_ETC_RAIL_ID,
        tacticalPartIds = listOf(TACTICAL_PHASE_BLINK_ID, TACTICAL_THERMAL_FEEDBACK_ID),
        softwarePartIds = listOf(SOFTWARE_BALLISTIC_COPILOT_ID),
        projectionItemId = "minecraft:iron_chestplate"
    )

    val PRESET_HEAVY = SuitArmoryPreset(
        presetId = "heavy",
        displayName = "중장갑 돌격 슈트",
        description = "공간 장갑(Scale 1.35) + MHD 플라즈마 코어 + 자이로 댐퍼 + 로터리 포구",
        corePartId = CORE_MHD_PLASMA_ID,
        armorPartId = ARMOR_SPACED_HULL_ID,
        propulsionPartId = PROP_REAPER_IMPULSE_ID,
        framePartId = FRAME_GYRO_DAMPER_ID,
        muzzlePartId = MUZZLE_ROTARY_VENTURI_ID,
        tacticalPartIds = listOf(TACTICAL_NANO_COATING_ID, TACTICAL_CORROSIVE_SHELL_ID),
        softwarePartIds = listOf(SOFTWARE_THERMAL_GOVERNOR_ID),
        projectionItemId = "minecraft:netherite_chestplate"
    )

    val PRESET_SUPPORT = SuitArmoryPreset(
        presetId = "support",
        displayName = "공병·지원형 슈트",
        description = "크라이오 저발열 코어 + ERA 반응장갑 + 나노 용해 스트림 + 응급 코팅",
        corePartId = CORE_CRYO_ENDOTHERMIC_ID,
        armorPartId = ARMOR_ERA_CASSETTE_ID,
        propulsionPartId = PROP_REAPER_IMPULSE_ID,
        framePartId = FRAME_STANDARD_ID,
        muzzlePartId = MUZZLE_NANO_CORROSIVE_ID,
        tacticalPartIds = listOf(TACTICAL_NANO_COATING_ID, TACTICAL_CORROSIVE_SHELL_ID),
        softwarePartIds = listOf(SOFTWARE_THERMAL_GOVERNOR_ID),
        projectionItemId = "minecraft:diamond_chestplate"
    )

    val PRESETS: List<SuitArmoryPreset> = listOf(PRESET_MOBILITY, PRESET_HEAVY, PRESET_SUPPORT)
    private val presetsById: Map<String, SuitArmoryPreset> = PRESETS.associateBy { it.presetId }

    fun allParts(): List<SuitPartDefinition> = SuitPartRegistry.allActiveParts()

    fun partsBySlot(slot: SuitPartSlot): List<SuitPartDefinition> = SuitPartRegistry.activePartsBySlot(slot)

    fun findPart(partId: String): SuitPartDefinition? = SuitPartRegistry.findPart(partId)

    fun findCore(corePartId: String): SuitPartDefinition? = SuitPartRegistry.findCore(corePartId)

    fun findPreset(presetId: String): SuitArmoryPreset? = presetsById[presetId.lowercase()]
}
