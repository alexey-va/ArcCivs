package ru.arc.civs

import kotlin.math.abs

/** A single dry step can rest between the two signed fills of a raised doorway. */
internal fun civsDoorstepFill(building: CivBuilding, route: List<CivPosition>, p: CivPosition,
    signedFill: (CivPosition, String) -> Boolean): Boolean {
    val door = building.entrance
    if (building.type != BuildingType.BUILDER_HUT || building.level != 1 || p.y != building.anchor.y - 1 ||
        door.y != p.y + 2 || route.lastOrNull() != door || route.size < 2) return false
    val approach = route[route.lastIndex - 1]
    val dx = approach.x - door.x
    val dz = approach.z - door.z
    if (approach.y != door.y || abs(dx) + abs(dz) != 1 ||
        !(dx == 0 && door.z == p.z && abs(door.x.toLong() - p.x) == 2L ||
            dz == 0 && door.x == p.x && abs(door.z.toLong() - p.z) == 2L)) return false
    val pad = p.copy(x = p.x - dx, z = p.z - dz)
    val lane = p.copy(x = p.x + (door.x - p.x) / 2, z = p.z + (door.z - p.z) / 2)
    if (!CivsAutonomousGeometry.horizontalContains(building.bounds, pad) ||
        CivsAutonomousGeometry.horizontalContains(building.bounds, p) ||
        !CivsAutonomousTerraform.roadProfileContains(route, lane.copy(y = p.y + 1))) return false
    return signedFill(pad, "minecraft:dirt") && signedFill(pad.copy(y = p.y + 1), "minecraft:coarse_dirt") &&
        signedFill(lane, "minecraft:dirt") && signedFill(lane.copy(y = p.y + 1), "minecraft:dirt_path")
}
