package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** Rank the four hall fronts on one detached survey. Future exits are preferences, never reservations. */
internal object CivsVillageOrientation {
    private data class Choice(val hall: CivBuilding, val blockedApproach: Int, val obstructedGates: Int, val effort: Long)

    fun choose(city: Settlement, template: CivBuilding, surface: CivTerrainSurface, grid: CivTownGrid?): CivBuilding? {
        val original = city.buildings.single()
        val seed = "arccivs-village-facing/${city.id}/${city.center.x}/${city.center.z}"
        val first = UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).hashCode() and 3
        return (0..3).mapNotNull { i ->
            val rotation = (first + i) % 4 * 90
            // The marker can be far from the schematic pivot. Rotate around the surveyed centre
            // so the exact overlap check, core score and leased chunks still cover this proposal.
            val offset = CivsWorksiteLayouts.point(template.copy(rotation = rotation), template.control ?: template.entrance)
            val anchor = CivPosition(city.center.x - offset.x, city.center.y - offset.y, city.center.z - offset.z)
            val hall = CivsSettlementPlans.at(template, anchor, rotation, original.id).copy(phase = original.phase)
            val turned = city.copy(buildings = listOf(hall))
            val grade = CivsAutonomousTerraform.options(turned, listOf(CivsAutonomousCandidate(hall)), surface)
                .firstOrNull() ?: return@mapNotNull null
            rank(turned, grade, surface, grid)
        }.minWithOrNull(compareBy(Choice::blockedApproach, Choice::obstructedGates, Choice::effort))?.hall
    }

    private fun rank(city: Settlement, grade: CivTerraformOption, surface: CivTerrainSurface, grid: CivTownGrid?): Choice {
        val hall = grade.building
        val graded = city.copy(center = hall.control ?: hall.entrance, buildings = listOf(hall))
        val front = CivsAutonomousGeometry.frontage(hall)
        val exit = hall.entrance
        val court = CivsTownStreets.plan(graded, surface)?.courtY ?: exit.y
        var effort = grade.effort
        var blocked = 0
        fun ground(x: Int, z: Int) = surface.at(x, z)?.takeIf { it.loaded && it.natural && it.waterTopY == null }?.groundY
        // All streets share this three-wide lead. Respect the flat doorstep and the allowed stair to the court.
        for (step in 0..CivsTownStreets.CROSS) {
            val floor = CivsTownStreets.leadY(exit.y, court, step) - 1
            for (lane in -1..1) {
                val y = ground(exit.x + step * front.x + lane * front.z, exit.z + step * front.z - lane * front.x)
                if (y == null || abs(y - floor) > CivsTownStreets.gradeLimit(step)) blocked++
                if (y != null) effort += abs(y - floor)
            }
        }
        val frame = grid?.let { CivsTownBlocks(hall, it).frame(graded.center) } ?: CivsSettlementLayout.frame(graded)
        val obstructed = frame.gates.count { gate ->
            val apron = gate.apron(hall.rotation)
            val level = ground(gate.center.x, gate.center.z)
            var clear = level != null
            for (x in apron.min.x..apron.max.x) for (z in apron.min.z..apron.max.z) {
                val y = ground(x, z)
                if (y == null || level == null) {
                    clear = false
                    effort += CivsAutonomousTerraform.MAXIMUM_CHANGE + 1
                } else {
                    val delta = abs(y - level)
                    if (delta > CivsTownStreets.MAX_GRADING) clear = false
                    effort += delta
                }
            }
            !clear
        }
        return Choice(hall, blocked, obstructed, effort)
    }
}
