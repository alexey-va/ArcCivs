package ru.arc.civs

import org.bukkit.entity.Player
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.inventory.ItemStack
import org.bukkit.event.inventory.ClickType
import java.util.UUID
import java.util.concurrent.CompletableFuture

data class CivsPreviewView(
    val type: BuildingType,
    val level: Int,
    val style: String,
    val cityName: String,
    val anchor: CivPosition,
    val rotation: Int,
    val sizeX: Int,
    val sizeY: Int,
    val sizeZ: Int,
    val cost: Stock,
    val blocks: Int,
    val id: UUID,
    val worldId: UUID,
    val entrance: CivPosition,
    val bounds: CivBox,
    val movable: Boolean,
    val busy: Boolean,
    val materials: Map<String, Long> = emptyMap(),
    val control: CivPosition = anchor,
    val autonomous: Boolean = false,
)

data class CivsAutonomyView(val stage: String, val target: BuildingType? = null, val level: Int? = null,
    val reason: String? = null, val missing: Stock = Stock())

/** A derived request, fulfilled by one native inventory transfer rather than a separate quest store. */
data class CivsToolRequest(val material: org.bukkit.Material, val canGive: Boolean)

data class CivsBuildingRequest(val material: org.bukkit.Material, val amount: Long, val canGive: Boolean)

/** Coordinates from the interaction, never a second ray cast after the click. */
data class CivsGroundTarget(val worldId: UUID, val block: CivPosition)

/** Share the same bounded ground resolution between the aim marker and the clicked input. */
internal fun civsGroundSupport(hit: Block): CivPosition? {
    var block = hit
    repeat(3) { depth ->
        if (block.type.isSolid && !block.isLiquid) return CivPosition(block.x, block.y, block.z)
        // Short grass, flowers and two-block ferns resolve to their support; air and water are not ground.
        if (depth == 2 || block.type.isAir || block.isLiquid || !block.isPassable || block.y <= block.world.minHeight) return null
        block = block.getRelative(BlockFace.DOWN)
    }
    return null
}

data class CivsSelectionView(
    val id: UUID, val worldId: UUID, val type: BuildingType, val expiresAt: Long, val busy: Boolean,
)

data class CivsSupplyResult(val moved: Long, val remaining: Long, val storageFull: Boolean)

data class CivsMaterialsView(val amounts: Map<String, Long>, val complete: Boolean)
data class CivsQuarryStock(val held: Long, val target: Long)
data class CivsWorkerActivity(val status: String, val inputs: List<String> = emptyList())

/** One block relative to Bukkit yaw: 0 south, 1 west, 2 north, 3 east. */
enum class CivsPreviewMove { UP, DOWN, LEFT, RIGHT, TOWARD, AWAY }

internal fun civsMovedEntrance(point: CivPosition, direction: CivsPreviewMove, facing: Int): CivPosition {
    require(facing in 0..3)
    val (forwardX, forwardZ) = listOf(0 to 1, -1 to 0, 0 to -1, 1 to 0)[facing]
    val (x, y, z) = when (direction) {
        CivsPreviewMove.UP -> Triple(0, 1, 0)
        CivsPreviewMove.DOWN -> Triple(0, -1, 0)
        CivsPreviewMove.LEFT -> Triple(forwardZ, 0, -forwardX)
        CivsPreviewMove.RIGHT -> Triple(-forwardZ, 0, forwardX)
        CivsPreviewMove.TOWARD -> Triple(-forwardX, 0, -forwardZ)
        CivsPreviewMove.AWAY -> Triple(forwardX, 0, forwardZ)
    }
    return CivPosition(Math.addExact(point.x, x), Math.addExact(point.y, y), Math.addExact(point.z, z))
}

/** Main-thread UI port. Every mutation validates authority in its owning service. */
interface CivsUiHost {
    fun tradeView(player: Player, cityId: UUID): CivTradeView = throw CivsRejection("trade-market-unavailable")
    fun trade(player: Player, cityId: UUID, offer: CivTradeOffer): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("trade-market-unavailable"))
    fun research(player: Player, cityId: UUID): CivResearchView = throw CivsRejection("not-authorized")
    fun beginResearch(player: Player, cityId: UUID, research: CivResearchId): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun setResearchPaused(player: Player, cityId: UUID, projectId: UUID, paused: Boolean): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun industry(player: Player, cityId: UUID): CivIndustryView = throw CivsRejection("not-authorized")
    fun beginAutonomousSelection(player: Player, name: String, style: String): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun autonomyStatus(cityId: UUID): CivsAutonomyView? = null
    fun nextAutonomyGoal(cityId: UUID): CivAutonomyGoal? = null
    fun setAutonomousPaused(player: Player, cityId: UUID, paused: Boolean): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun canChangeSettlementSetting(player: Player, setting: CivSettlementSetting): Boolean = false
    fun setSettlementSetting(player: Player, setting: CivSettlementSetting, enabled: Boolean): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun ready(): Boolean
    fun unavailableReason(): String?
    fun cityBusy(player: Player): Boolean
    fun styles(): List<String>
    fun styles(type: BuildingType): List<String> = styles()
    fun parks(): List<CivBlueprintChoice> = emptyList()
    fun blueprintChoices(type: BuildingType, style: String): List<CivBlueprintChoice> = emptyList()
    fun maximumBuildingLevel(building: CivBuilding): Int = building.type.maxLevel
    fun settlements(): List<Settlement>
    fun city(player: Player): Settlement?
    fun refreshCity(player: Player): CompletableFuture<Unit>
    fun remoteCity(player: Player): CivsNetworkCity?
    fun foundingAllowed(): Boolean
    fun transferHome(player: Player): CompletableFuture<Unit>
    fun visitVillage(player: Player, cityId: UUID): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun quarryStock(city: Settlement, miners: List<CivWorker>): CivsQuarryStock? = null
    fun workerStatus(workerId: UUID): String
    fun residentGreeting(cityId: UUID, workerId: UUID, playerId: UUID): String? = null
    fun workerStatusInputs(workerId: UUID): List<String> = emptyList()
    fun workerActivity(cityId: UUID, workerId: UUID): CivsWorkerActivity {
        val status = workerStatus(workerId)
        return CivsWorkerActivity(status, if (status == "workers.status.waiting-inputs") workerStatusInputs(workerId) else emptyList())
    }
    fun buildingStatus(buildingId: UUID): String
    fun buildingStatus(cityId: UUID, buildingId: UUID): String = buildingStatus(buildingId)
    fun buildingRequest(player: Player, buildingId: UUID): CivsBuildingRequest? = null
    fun giveBuildingRequest(player: Player, buildingId: UUID, material: String): CompletableFuture<Unit>
    fun summonWorker(player: Player, buildingId: UUID): CompletableFuture<Unit>
    fun memberName(city: Settlement, memberId: UUID): String
    fun activeNpcCount(): Int
    fun preview(player: Player): CivsPreviewView?
    fun selection(player: Player): CivsSelectionView?
    fun beginFoundingSelection(player: Player, name: String, style: String): CompletableFuture<Unit>
    fun beginBuildingSelection(player: Player, type: BuildingType): CompletableFuture<Unit>
    fun beginBuildingSelection(player: Player, type: BuildingType, style: String): CompletableFuture<Unit> =
        beginBuildingSelection(player, type)
    fun beginBlueprintSelection(player: Player, type: BuildingType, style: String, entryId: String): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("blueprint-unavailable"))
    fun beginPlanBoardSelection(player: Player, cityId: UUID): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun selectGround(player: Player, selectionId: UUID, target: CivsGroundTarget): CompletableFuture<Unit>
    fun cancelSelection(player: Player, reason: String)
    fun upgradeBuilding(player: Player, buildingId: UUID): CompletableFuture<Unit>
    fun rotatePreview(player: Player, degrees: Int = 90): CompletableFuture<Unit>
    fun movePreview(player: Player): CompletableFuture<Unit>
    fun movePreview(player: Player, target: CivsGroundTarget): CompletableFuture<Unit>
    fun nudgePreview(player: Player, direction: CivsPreviewMove): CompletableFuture<Unit>
    fun confirmPreview(player: Player): CompletableFuture<Unit>
    fun cancelPreview(player: Player)
    fun recruit(player: Player): CompletableFuture<Unit>
    fun assign(player: Player, workerId: UUID, buildingId: UUID?): CompletableFuture<Unit>
    fun supplyWorker(player: Player, workerId: UUID, material: String): CompletableFuture<Unit>
    fun returnWorkerItem(player: Player, workerId: UUID, material: String): CompletableFuture<Unit>
    fun feedWorker(player: Player, workerId: UUID): CompletableFuture<Unit>
    fun toolRequest(player: Player, workerId: UUID): CivsToolRequest? = null
    fun giveRequestedTool(player: Player, workerId: UUID): CompletableFuture<Unit> = CompletableFuture.failedFuture(CivsRejection("resident-item-missing"))
    fun workerRequest(player: Player, workerId: UUID): CivsBuildingRequest? = null
    fun giveWorkerRequest(player: Player, workerId: UUID, material: String): CompletableFuture<Unit> = CompletableFuture.failedFuture(CivsRejection("resident-item-missing"))
    fun residentItems(player: Player, workerId: UUID): List<ItemStack?>
    fun inspectResident(player: Player, cityId: UUID, workerId: UUID): Settlement = throw CivsRejection("not-authorized")
    fun residentItems(player: Player, cityId: UUID, workerId: UUID): List<ItemStack?> = throw CivsRejection("not-authorized")
    fun transferResidentItem(player: Player, workerId: UUID, npcSlot: Int?, playerSlot: Int?, click: ClickType): CompletableFuture<Unit>
    fun corpseItems(player: Player, workerId: UUID): List<ItemStack?> = throw CivsRejection("worker-not-found")
    fun corpseItems(player: Player, cityId: UUID, workerId: UUID): List<ItemStack?> = corpseItems(player, workerId)
    fun transferCorpseItem(player: Player, workerId: UUID, npcSlot: Int, click: ClickType): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("worker-not-found"))
    fun transferCorpseItem(player: Player, cityId: UUID, workerId: UUID, npcSlot: Int, click: ClickType): CompletableFuture<Unit> =
        transferCorpseItem(player, workerId, npcSlot, click)
    fun addMember(player: Player, name: String): CompletableFuture<Unit>
    fun removeMember(player: Player, memberId: UUID): CompletableFuture<Unit>
    fun deleteCity(player: Player, expectedCityId: UUID, confirmationName: String): CompletableFuture<Unit>
    fun deleteBuilding(player: Player, expectedCityId: UUID, buildingId: UUID): CompletableFuture<Unit>
    fun retryConstruction(player: Player, cityId: UUID): CompletableFuture<Unit>
    fun startBuilding(player: Player, buildingId: UUID): CompletableFuture<Unit>
    fun buildingMaterials(player: Player, buildingId: UUID): CompletableFuture<Map<String, Long>>
    fun supplyConstruction(player: Player, buildingId: UUID): CompletableFuture<CivsSupplyResult>
    fun supplyConstruction(player: Player, buildingId: UUID, hutId: UUID): CompletableFuture<CivsSupplyResult> =
        supplyConstruction(player, buildingId)
    fun supplyBuilderMaterials(player: Player, workerId: UUID): CompletableFuture<CivsSupplyResult> =
        CompletableFuture.failedFuture(CivsRejection("resident-item-missing"))
    fun grantConstructionMaterials(player: Player, buildingId: UUID): CompletableFuture<CivsSupplyResult>
    fun grantConstructionMaterials(player: Player, buildingId: UUID, hutId: UUID): CompletableFuture<CivsSupplyResult> =
        grantConstructionMaterials(player, buildingId)
    fun grantBuilderMaterials(player: Player, workerId: UUID): CompletableFuture<CivsSupplyResult> =
        CompletableFuture.failedFuture(CivsRejection("resident-item-missing"))
    fun constructionAvailable(player: Player, buildingId: UUID): Map<String, Long> = emptyMap()
    fun availableMaterials(player: Player): Map<String, Long>
    fun availableMaterialsView(player: Player): CompletableFuture<CivsMaterialsView>
    fun localMaterials(player: Player, buildingId: UUID): Map<String, Long>
    fun supplyRequests(player: Player): List<CivSupplyRequest>
    fun openBuildingInventory(player: Player, buildingId: UUID): CompletableFuture<Unit>
    fun inspectBuilding(player: Player, cityId: UUID, buildingId: UUID): Settlement = throw CivsRejection("not-authorized")
    fun inspectionMaterials(player: Player, cityId: UUID, buildingId: UUID): Map<String, Long> = emptyMap()
    fun openBuildingInventory(player: Player, cityId: UUID, buildingId: UUID): CompletableFuture<Unit> =
        openBuildingInventory(player, buildingId)
    fun buildingControl(player: Player, buildingId: UUID): CompletableFuture<CivPosition>
    fun relocateControl(player: Player, buildingId: UUID, expectedTarget: CivPosition): CompletableFuture<Unit>
    fun setStorageMode(player: Player, mode: CivStorageMode): CompletableFuture<Unit>
    fun materializeStorage(player: Player): CompletableFuture<Unit>
    fun depositMaterials(player: Player, buildingId: UUID): CompletableFuture<Unit>
    fun withdrawMaterial(player: Player, buildingId: UUID, material: String): CompletableFuture<Unit>
    fun registerContainer(player: Player): CompletableFuture<Unit>
    fun unregisterContainer(player: Player, position: CivPosition): CompletableFuture<Unit>
    fun setProduction(player: Player, buildingId: UUID, material: String): CompletableFuture<Unit>
    fun setForesterSpecies(player: Player, cityId: UUID, buildingId: UUID, material: String): CompletableFuture<Unit> =
        CompletableFuture.failedFuture(CivsRejection("not-authorized"))
    fun carpentry(player: Player, buildingId: UUID): CivCarpentryView? = null
    fun reload(player: Player): CompletableFuture<Unit>
}
