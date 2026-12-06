package prd.minecraft.suit.ops

import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Read-only player ledger/inventory inspection snapshot (`REQ-OPS-003`, `INV-CONS-001`).
 * Never mutates or mints coins or items.
 */
data class ReadOnlyPlayerSnapshot(
    val playerUuid: UUID,
    val playerName: String,
    val balance: Long?,
    val mainInventorySummary: List<String>,
    val armorSummary: List<String>,
    val activeSanctionCount: Int
)

/**
 * Staff field tools: Vanish isolation (with combat/interaction safety guard) and read-only inspector (`REQ-OPS-003`).
 */
object OpsStaffTools {
    private val vanishedStaff = ConcurrentHashMap.newKeySet<UUID>()

    // shortcut: server-side combat/interaction blocking is wired, while entity/tablist packet hiding is deferred until client packet layer is added.
    fun toggleVanish(staffUuid: UUID, bypassAuthForConsole: Boolean = false): OpsActionResult<Boolean> {
        if (!bypassAuthForConsole && !SuitAuthzEngine.check(AuthzSubject.user(staffUuid), "server", "global", "staff_moderator")) {
            return OpsActionResult.fail("Vanish 모드는 staff_moderator 이상만 사용할 수 있습니다.")
        }
        val nowVanished = if (vanishedStaff.contains(staffUuid)) {
            vanishedStaff.remove(staffUuid)
            false
        } else {
            vanishedStaff.add(staffUuid)
            true
        }
        return OpsActionResult.ok(
            if (nowVanished) "스태프 은신(Vanish)이 활성화되었습니다 (전투·상호작용 자동 차단)." else "스태프 은신이 해제되었습니다.",
            nowVanished
        )
    }

    fun isVanished(playerUuid: UUID): Boolean = vanishedStaff.contains(playerUuid)

    /**
     * Prevents vanished staff from engaging in PvP or world-mutating interactions while hidden (`REQ-OPS-003`).
     */
    fun shouldBlockCombatOrInteraction(actorUuid: UUID): Boolean = isVanished(actorUuid)

    fun clearOnDisconnect(playerUuid: UUID) {
        vanishedStaff.remove(playerUuid)
    }

    fun clearAll() {
        vanishedStaff.clear()
    }

    fun captureReadOnlyInventory(player: ServerPlayer, balance: Long?, activeSanctionCount: Int): ReadOnlyPlayerSnapshot {
        val mainItems = ArrayList<String>()
        for (slot in 0 until 36) {
            val stack = player.inventory.getItem(slot)
            if (!stack.isEmpty) {
                mainItems.add("[$slot] ${stack.hoverName.string} x${stack.count}")
            }
        }
        val armorItems = listOf(
            net.minecraft.world.entity.EquipmentSlot.HEAD,
            net.minecraft.world.entity.EquipmentSlot.CHEST,
            net.minecraft.world.entity.EquipmentSlot.LEGS,
            net.minecraft.world.entity.EquipmentSlot.FEET
        ).map { slot ->
            val stack = player.getItemBySlot(slot)
            "${slot.name}: ${if (stack.isEmpty) "-" else stack.hoverName.string}"
        }
        return ReadOnlyPlayerSnapshot(
            playerUuid = player.uuid,
            playerName = player.name.string,
            balance = balance,
            mainInventorySummary = mainItems,
            armorSummary = armorItems,
            activeSanctionCount = activeSanctionCount
        )
    }
}
