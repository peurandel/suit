package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.resources.Identifier
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.CRC32

data class SuitBlueprint(
    val blueprintId: String,
    val revision: Int = 1,
    val displayName: String,
    val purchasePrice: Long,
    val projectionItemId: String = "minecraft:netherite_chestplate",
    val tintRgb: Int? = null,
    val trimPattern: String? = null,
    val trimMaterial: String? = null,
    val bakedSpec: SuitBakedSpec = SuitBakedSpec.STANDARD_MK1,
    val active: Boolean = true
) {
    init {
        require(BLUEPRINT_ID_REGEX.matches(blueprintId)) {
            "blueprintId must match ${BLUEPRINT_ID_REGEX.pattern}: '$blueprintId'"
        }
        require(revision >= 1) { "revision must be >= 1" }
        require(displayName.isNotBlank() && displayName.length <= MAX_DISPLAY_NAME_LENGTH) {
            "displayName must be non-blank and <= $MAX_DISPLAY_NAME_LENGTH characters"
        }
        require(purchasePrice > 0L) { "purchasePrice must be positive" }
        require(projectionItemId.isNotBlank() && Identifier.tryParse(projectionItemId) != null) {
            "projectionItemId must be a valid Minecraft identifier: '$projectionItemId'"
        }
        tintRgb?.let {
            require(it in 0..0xFFFFFF) { "tintRgb must be in 0x000000..0xFFFFFF" }
        }
        if (trimPattern != null || trimMaterial != null) {
            require(
                !trimPattern.isNullOrBlank() &&
                    !trimMaterial.isNullOrBlank() &&
                    Identifier.tryParse(trimPattern) != null &&
                    Identifier.tryParse(trimMaterial) != null
            ) {
                "trimPattern and trimMaterial must both be valid Minecraft identifiers or both null"
            }
        }
    }

    fun toMk1CompatibilitySpec(): SuitMk1Spec = SuitMk1Spec(
        modelId = blueprintId,
        displayName = displayName,
        purchasePrice = purchasePrice,
        maxFuel = bakedSpec.maxFuel,
        impulseFuelCost = bakedSpec.impulseFuelCost,
        impulseHeatGain = bakedSpec.impulseHeatGain,
        maxHeat = bakedSpec.maxHeat,
        passiveCoolingPerSecond = bakedSpec.passiveCoolingPerSecond,
        maxImpulseCharges = bakedSpec.maxImpulseCharges,
        chargeRegenMs = bakedSpec.chargeRegenMs,
        alpha = bakedSpec.alpha,
        beta = bakedSpec.beta,
        baseThrustSpeed = bakedSpec.baseThrustSpeed,
        verticalLift = bakedSpec.verticalLift
    )

    companion object {
        val BLUEPRINT_ID_REGEX: Regex = Regex("^[a-z0-9_.-]{1,64}$")
        const val MAX_DISPLAY_NAME_LENGTH: Int = 128

        val STANDARD_MK1 = SuitBlueprint(
            blueprintId = "standard_mk1",
            revision = 1,
            displayName = "표준 슈트 Mk.1",
            purchasePrice = 10_000L,
            projectionItemId = "minecraft:netherite_chestplate",
            tintRgb = null,
            trimPattern = null,
            trimMaterial = null,
            bakedSpec = SuitBakedSpec.STANDARD_MK1,
            active = true
        )
    }
}

/**
 * Portable blueprint encoding codec (`SBP1:<Base64Url(4-byte CRC32 + canonical UTF-8 JSON)>`).
 */
object SuitBlueprintCodec {
    const val PREFIX: String = "SBP1:"
    const val MAX_ENCODED_LENGTH: Int = 16_384
    private val compactGson = GsonBuilder().serializeNulls().create()

    fun toSpecJson(blueprint: SuitBlueprint): String {
        val root = JsonObject()
        root.addProperty("blueprintId", blueprint.blueprintId)
        root.addProperty("revision", blueprint.revision)
        root.addProperty("displayName", blueprint.displayName)
        root.addProperty("purchasePrice", blueprint.purchasePrice)
        root.addProperty("projectionItemId", blueprint.projectionItemId)
        root.add("tintRgb", blueprint.tintRgb?.let { com.google.gson.JsonPrimitive(it) } ?: JsonNull.INSTANCE)
        root.add("trimPattern", blueprint.trimPattern?.let { com.google.gson.JsonPrimitive(it) } ?: JsonNull.INSTANCE)
        root.add("trimMaterial", blueprint.trimMaterial?.let { com.google.gson.JsonPrimitive(it) } ?: JsonNull.INSTANCE)

        val baked = JsonObject()
        baked.addProperty("maxFuel", blueprint.bakedSpec.maxFuel)
        baked.addProperty("impulseFuelCost", blueprint.bakedSpec.impulseFuelCost)
        baked.addProperty("impulseHeatGain", blueprint.bakedSpec.impulseHeatGain)
        baked.addProperty("maxHeat", blueprint.bakedSpec.maxHeat)
        baked.addProperty("passiveCoolingPerSecond", blueprint.bakedSpec.passiveCoolingPerSecond)
        baked.addProperty("maxImpulseCharges", blueprint.bakedSpec.maxImpulseCharges)
        baked.addProperty("chargeRegenMs", blueprint.bakedSpec.chargeRegenMs)
        baked.addProperty("alpha", blueprint.bakedSpec.alpha)
        baked.addProperty("beta", blueprint.bakedSpec.beta)
        baked.addProperty("baseThrustSpeed", blueprint.bakedSpec.baseThrustSpeed)
        baked.addProperty("verticalLift", blueprint.bakedSpec.verticalLift)
        root.add("bakedSpec", baked)

        return compactGson.toJson(root)
    }

    fun fromSpecJson(json: String, active: Boolean = true): SuitBlueprint {
        require(json.length <= MAX_ENCODED_LENGTH) {
            "Suit blueprint JSON exceeds maximum length ($MAX_ENCODED_LENGTH)"
        }
        val parsed = runCatching { JsonParser.parseString(json) }
            .getOrElse { throw IllegalArgumentException("Invalid suit blueprint JSON", it) }
        if (!parsed.isJsonObject) {
            throw IllegalArgumentException("Suit blueprint JSON root must be a JSON object")
        }
        val obj = parsed.asJsonObject

        val bakedElement = obj.get("bakedSpec")
        if (bakedElement == null || !bakedElement.isJsonObject) {
            throw IllegalArgumentException("Missing or non-object bakedSpec in blueprint JSON")
        }
        val bakedObj = bakedElement.asJsonObject

        val bakedSpec = SuitBakedSpec(
            maxFuel = bakedObj.requireInt("maxFuel"),
            impulseFuelCost = bakedObj.requireInt("impulseFuelCost"),
            impulseHeatGain = bakedObj.requireDouble("impulseHeatGain"),
            maxHeat = bakedObj.requireDouble("maxHeat"),
            passiveCoolingPerSecond = bakedObj.requireDouble("passiveCoolingPerSecond"),
            maxImpulseCharges = bakedObj.requireInt("maxImpulseCharges"),
            chargeRegenMs = bakedObj.requireLong("chargeRegenMs"),
            alpha = bakedObj.requireDouble("alpha"),
            beta = bakedObj.requireDouble("beta"),
            baseThrustSpeed = bakedObj.requireDouble("baseThrustSpeed"),
            verticalLift = bakedObj.requireDouble("verticalLift")
        )

        return SuitBlueprint(
            blueprintId = obj.requireString("blueprintId"),
            revision = obj.optionalInt("revision") ?: 1,
            displayName = obj.requireString("displayName"),
            purchasePrice = obj.requireLong("purchasePrice"),
            projectionItemId = obj.optionalString("projectionItemId") ?: "minecraft:netherite_chestplate",
            tintRgb = obj.optionalInt("tintRgb"),
            trimPattern = obj.optionalString("trimPattern"),
            trimMaterial = obj.optionalString("trimMaterial"),
            bakedSpec = bakedSpec,
            active = active
        )
    }

    fun encode(blueprint: SuitBlueprint): String {
        val jsonBytes = toSpecJson(blueprint).toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32().apply { update(jsonBytes) }.value.toInt()
        val payload = ByteBuffer.allocate(4 + jsonBytes.size)
            .putInt(crc)
            .put(jsonBytes)
            .array()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
    }

    fun decode(encoded: String, active: Boolean = true): SuitBlueprint {
        val trimmed = encoded.trim()
        require(trimmed.length <= MAX_ENCODED_LENGTH) {
            "Encoded blueprint exceeds maximum length ($MAX_ENCODED_LENGTH)"
        }
        require(trimmed.startsWith(PREFIX)) { "Encoded blueprint must start with '$PREFIX'" }
        val rawBytes = runCatching {
            Base64.getUrlDecoder().decode(trimmed.removePrefix(PREFIX))
        }.getOrElse { throw IllegalArgumentException("Invalid Base64Url blueprint payload", it) }

        require(rawBytes.size > 4) { "Encoded blueprint payload is truncated" }
        val buf = ByteBuffer.wrap(rawBytes)
        val expectedCrc = buf.int
        val jsonBytes = ByteArray(rawBytes.size - 4)
        buf.get(jsonBytes)

        val actualCrc = CRC32().apply { update(jsonBytes) }.value.toInt()
        require(expectedCrc == actualCrc) {
            "Blueprint CRC32 checksum mismatch (expected=$expectedCrc, actual=$actualCrc)"
        }

        val json = String(jsonBytes, StandardCharsets.UTF_8)
        return fromSpecJson(json, active = active)
    }

    private fun JsonObject.optionalElement(key: String): JsonElement? {
        val el = get(key) ?: return null
        return if (el.isJsonNull) null else el
    }

    private fun JsonObject.requireString(key: String): String =
        optionalString(key) ?: throw IllegalArgumentException("Missing required string '$key'")

    private fun JsonObject.optionalString(key: String): String? {
        val el = optionalElement(key) ?: return null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
            throw IllegalArgumentException("Expected string for '$key'")
        }
        return el.asString
    }

    private fun JsonObject.requireInt(key: String): Int =
        optionalInt(key) ?: throw IllegalArgumentException("Missing required int '$key'")

    private fun JsonObject.optionalInt(key: String): Int? {
        val el = optionalElement(key) ?: return null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            throw IllegalArgumentException("Expected integer for '$key'")
        }
        return runCatching { el.asInt }
            .getOrElse { throw IllegalArgumentException("Invalid integer for '$key'", it) }
    }

    private fun JsonObject.requireLong(key: String): Long {
        val el = optionalElement(key) ?: throw IllegalArgumentException("Missing required long '$key'")
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            throw IllegalArgumentException("Expected long for '$key'")
        }
        return runCatching { el.asLong }
            .getOrElse { throw IllegalArgumentException("Invalid long for '$key'", it) }
    }

    private fun JsonObject.requireDouble(key: String): Double {
        val el = optionalElement(key) ?: throw IllegalArgumentException("Missing required double '$key'")
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            throw IllegalArgumentException("Expected number for '$key'")
        }
        return runCatching { el.asDouble }
            .getOrElse { throw IllegalArgumentException("Invalid double for '$key'", it) }
    }
}
