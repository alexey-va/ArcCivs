package ru.arc.civs

/** The same horizontal reservations apply to the detached page and the final world check.
 * Mines, active forestry, region rights and foreign settlements are still checked at commit. */
internal fun civsPlatformReservations(city: Settlement, columns: List<CivPosition>, hit: (CivPosition) -> Unit) {
    if (columns.isEmpty()) return
    fun point(p: CivPosition) {
        for (c in columns) if (p.x == c.x && p.z == c.z) hit(c)
    }
    fun area(box: CivBox?, rim: Int = 0) {
        if (box == null) return
        val x0 = box.min.x.toLong() - rim
        val z0 = box.min.z.toLong() - rim
        val x1 = box.max.x.toLong() + rim
        val z1 = box.max.z.toLong() + rim
        for (c in columns) if (c.x.toLong() in x0..x1 && c.z.toLong() in z0..z1) hit(c)
    }
    city.inventory?.containers.orEmpty().forEach(::point)
    for (control in city.pendingControls.orEmpty()) {
        point(control.position)
        control.retire?.position?.let(::point)
        control.approach.orEmpty().forEach { point(it.position) }
    }
    for (b in civsProtectedBuildings(city)) {
        b.control?.let(::point)
        area(CivsAutonomousGeometry.futureBounds(city, b))
        if (b.type == BuildingType.FARM) {
            area(CivsWorksiteLayouts.fieldBounds(b), 1)
            area(CivsFarmFields.bounds(b), 1)
        }
    }
    val plan = city.autonomy?.plan ?: return
    for (plot in plan.plots) area(plot.envelope)
    for (wall in plan.walls) area(wall)
    for (gate in plan.gates) area(gate)
}
