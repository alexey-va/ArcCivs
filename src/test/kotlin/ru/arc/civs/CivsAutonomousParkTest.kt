package ru.arc.civs

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class CivsAutonomousParkTest : FunSpec({
    test("an unpaid garden preserves the adopted alternative to a blocked warehouse after reload") {
        val base = legacyGrowthCity()
        val prior = requireNotNull(CivsSettlementPlans.current(base))
        val city = base.copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
            research = CivResearchState(CivResearchId.entries.toSet()),
            buildings = prior.plots.map { it.building.copy(level = it.building.type.maxLevel, phase = BuildingPhase.ACTIVE) })
        CivsAutonomy.nextGoal(city)?.type shouldBe BuildingType.WAREHOUSE
        fun plot(x: Int, type: BuildingType, schematic: String): CivSettlementPlot {
            val bounds = CivBox(CivPosition(x, 64, 28), CivPosition(x + 9, 70, 38))
            val anchor = CivPosition(x + 6, 65, 39)
            return CivSettlementPlot(CivBuilding(UUID(371, x.toLong()), type, 1, anchor, 0, schematic,
                bounds, anchor.copy(y = 66), BuildingPhase.SITE), bounds)
        }
        val forester = plot(74, BuildingType.FORESTER, "fixture/FORESTER")
        val park = plot(-30, BuildingType.DECORATION, CivsParks.SMALL_PARK)
        val deferred = CivDeferredPerimeter(CivsSettlementPlans.CIVIC_PERIMETER, forester.building.id, forester.building.anchor)
        val gson = Gson()
        for (unpaid in listOf(listOf(forester), listOf(forester, park))) {
            val plan = prior.copy(plots = prior.plots + unpaid, deferredPerimeter = deferred,
                routes = prior.routes + unpaid.associate { it.building.id.toString() to listOf(it.building.entrance) })
            val adopted = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = plan))
            val loaded = gson.fromJson(gson.toJson(adopted), Settlement::class.java)
            CivsSettlementPlans.current(loaded) shouldBe plan
            CivsSettlementPlans.next(loaded, BuildingType.FORESTER) shouldBe forester
            val goal = requireNotNull(CivsAutonomy.nextGoal(loaded))
            (goal.type to CivsSettlementGrowth.covers(loaded, plan)) shouldBe (BuildingType.FORESTER to true)
            CivsAutonomy.infrastructureDue(loaded, goal) shouldBe false
        }
    }

    test("new physical towns build both reserved wings once without a matching catalog or a second layout pass") {
        serviceScenario { h ->
            var city = settlementPlanCity().copy(worldId = h.world.uid, autonomy = CivAutonomy(layoutHalfWidth = 56),
                inventory = CivInventory(CivStorageMode.PHYSICAL))
            val surface = settlementPlanSurface(city)
            val direct = Executor(Runnable::run)
            val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
                .copy(phase = BuildingPhase.CONSTRUCTING)
            val templates = settlementPlanTemplates() + (BuildingType.PLAN_BOARD to (board to board))
            val bill = mapOf("OAK_PLANKS" to 1L)
            fun blueprint(building: CivBuilding) = CompletableFuture.completedFuture(
                CivBlueprint(building, city.worldId, mockk(), emptyList(), emptyList(), byteArrayOf(1), bill))
            every { h.blueprints.autonomousSource(any(), any()) } returns null
            every { h.blueprints.prepare(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val pair = templates.getValue(arg(1))
                blueprint((if (arg<Int>(2) == 1) pair.first else pair.second).copy(id = arg(3)))
            }
            every { h.blueprints.prepareHallGarden(any(), any(), any(), any()) } answers {
                blueprint(CivsSettlementPlans.at(CivsHallGarden.template, arg(2), arg(3), arg(0)))
            }
            every { h.worldAdapter.autonomousHeightField(any(), any(), any(), any()) } returns CompletableFuture.completedFuture(surface)
            every { h.worldAdapter.captureTerraform(any(), any(), any(), any()) } answers {
                val draft = arg<CivTerraformDraft>(1)
                CompletableFuture.completedFuture(CivTerraformPlan(draft.building.bounds, emptyList(), draft.route, draft.groundY, 0, 0))
            }
            every { h.worldAdapter.autonomousRoute(any(), any(), any(), any(), any(), any()) } returns CompletableFuture.completedFuture(Unit)
            CivsAutonomousPlacement(h.blueprints, h.worldAdapter, direct).use { planner ->
                val founding = planner.plan(city).join()
                val gardens = founding.plots.filter { it.isGarden() }
                gardens.size shouldBe 2
                val hut = founding.plots.single { it.building.type == BuildingType.BUILDER_HUT }.building
                city = city.copy(buildings = city.buildings + hut.copy(phase = BuildingPhase.ACTIVE),
                    autonomy = requireNotNull(city.autonomy).copy(plan = founding))
                val next = CivsSettlementPlans.prepare(city, templates, surface, CivAutonomousAccess(),
                    profile = CivsAutonomy.baseProfile)
                next.plots.filter { it.isGarden() } shouldBe gardens
                val ready = next.plots.filterNot { it.isGarden() }.map { it.building.copy(phase = BuildingPhase.ACTIVE) }
                city = CivsRules.validate(city.copy(buildings = ready, autonomy = city.autonomy!!.copy(plan = next)))
                for (garden in gardens) {
                    CivsParks.firstGarden(city, next) shouldBe garden
                    val design = planner.reserved(city, garden).join()
                    val b = garden.building
                    design.blueprint.building shouldBe b.copy(phase = BuildingPhase.CONSTRUCTING)
                    design.terrain!!.route shouldBe founding.routes.getValue(b.id.toString())
                    val queued = CivsRules.enqueue(CivsRules.placeSite(city, city.owner, design.blueprint.building),
                        city.owner, b.id)
                    queued.constructionQueue shouldBe listOf(b.id)
                    city = CivsRules.validate(city.copy(buildings = city.buildings + b.copy(phase = BuildingPhase.ACTIVE)))
                }
                CivsParks.firstGarden(city, next) shouldBe null
                verify(exactly = 2) { h.blueprints.prepareHallGarden(any(), any(), any(), any()) }
                verify(exactly = 0) { h.blueprints.parks() }
            }
        }
    }

    test("a finished town orders its adopted garden once and pays the captured bill through ordinary construction") {
        serviceScenario { h ->
            var city = settlementPlanCity().copy(worldId = h.world.uid, autonomy = CivAutonomy(layoutHalfWidth = 56),
                inventory = CivInventory(CivStorageMode.PHYSICAL))
            val surface = settlementPlanSurface(city)
            val direct = Executor(Runnable::run)
            val park = CivBlueprintChoice(CivsParks.SMALL_PARK, "acacia", BuildingType.DECORATION,
                "smallpark", 1, listOf(10, 7, 11), "gardens")
            // A different garden leads the catalog. Only the adopted plot should win.
            val choices = listOf(park.copy(id = CivsParks.BENCH, label = "bench"), park)
            val templates = settlementPlanTemplates()
            val garden = CivBuilding(UUID(371, 2), park.type, 1, CivPosition(0, 0, 0), 0, park.id,
                CivBox(CivPosition(-6, -1, -11), CivPosition(3, 5, -1)), CivPosition(0, 1, 0), BuildingPhase.CONSTRUCTING)
            val bill = mapOf("OAK_PLANKS" to 1L)
            fun blueprint(building: CivBuilding) = CompletableFuture.completedFuture(
                CivBlueprint(building, city.worldId, mockk(), emptyList(), emptyList(), byteArrayOf(1), bill))
            every { h.blueprints.parks() } returns choices
            every { h.blueprints.smallDecorations(city.style) } returns choices
            every { h.blueprints.autonomousSource(any(), any()) } returns null
            every { h.blueprints.prepare(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val pair = templates.getValue(arg(1))
                blueprint((if (arg<Int>(2) == 1) pair.first else pair.second).copy(id = arg(3)))
            }
            every { h.blueprints.prepareEntry(park.id, any(), any(), any(), any(), any()) } answers {
                blueprint(CivsSettlementPlans.at(garden, arg(3), arg(5), arg(1)).copy(phase = BuildingPhase.CONSTRUCTING))
            }
            every { h.worldAdapter.autonomousHeightField(any(), any(), any(), any()) } returns CompletableFuture.completedFuture(surface)
            every { h.worldAdapter.captureTerraform(any(), any(), any(), any()) } answers {
                val draft = arg<CivTerraformDraft>(1)
                CompletableFuture.completedFuture(CivTerraformPlan(draft.building.bounds, emptyList(), draft.route, draft.groundY, 0, 0))
            }
            every { h.worldAdapter.autonomousRoute(any(), any(), any(), any(), any(), any()) } returns CompletableFuture.completedFuture(Unit)
            CivsAutonomousPlacement(h.blueprints, h.worldAdapter, direct).use { planner ->
                // A saved single-park town keeps its original source even after new towns gain paired gardens.
                val founding = CivsSettlementPlans.prepare(city, templates + (park.type to (garden to garden)),
                    surface, CivAutonomousAccess(), profile = listOf(BuildingType.TOWN_HALL, BuildingType.BUILDER_HUT))
                val reserved = founding.plots.single { it.building.schematicId == park.id }
                val id = reserved.building.id
                CivsSettlementLayout.centralPark(city, reserved.building) shouldBe true
                val hut = founding.plots.single { it.building.type == BuildingType.BUILDER_HUT }.building
                val builder = CivWorker(UUID(371, 1), "Builder", hut.id, nextDeliveryAt = 1,
                    items = List(CivsEquipment.SLOTS) { if (it == CivsEquipment.BAG) CivResidentItem("OAK_PLANKS", 2) else null })
                city = city.copy(buildings = city.buildings + hut.copy(phase = BuildingPhase.ACTIVE),
                    autonomy = requireNotNull(city.autonomy).copy(plan = founding))
                val plan = CivsSettlementPlans.prepare(city, templates, surface, CivAutonomousAccess(),
                    profile = CivsAutonomy.profile + List(2) { BuildingType.HOUSE })
                plan.plots.single { it.building.id == id } shouldBe reserved
                plan.routes.getValue(id.toString()) shouldBe founding.routes.getValue(id.toString())
                val built = plan.plots.filterNot { it.building.id == id }.map {
                    it.building.copy(phase = BuildingPhase.ACTIVE, level = it.building.type.maxLevel)
                }
                city = CivsRules.validate(city.copy(buildings = built, workers = listOf(builder),
                    autonomy = requireNotNull(city.autonomy).copy(plan = CivsSettlementPlans.detached(plan))))
                CivsAutonomy.nextGoal(city) shouldBe null
                city.building(id) shouldBe null

                // End infrastructure work without building a native perimeter in the fixture.
                val placement = mockk<CivsAutonomousPlacement>()
                every { placement.infrastructure(any()) } returns CompletableFuture.failedFuture(CivsRejection("autonomy-layout-complete"))
                every { placement.reserved(any(), any()) } returns
                    CompletableFuture.failedFuture<CivAutonomousDesign>(CivsRejection("world-busy")) andThenAnswer {
                        planner.reserved(firstArg(), secondArg())
                    }
                val committed = mutableListOf<CivAutonomousDesign>()
                val development = CivsAutonomousDevelopment(h.plugin, h.tasks, h.worldAdapter, h.blueprints, placement, direct,
                    { mapOf(city.id to city) }, emptySet(), emptySet(), { false }, { true }, { false },
                    { CompletableFuture.completedFuture(emptyList()) }, { true }, { _, action -> action() },
                    { _, _ -> error("unexpected mutation") }, { _, _ -> error("unexpected replan") },
                    { current, design, _ ->
                        committed += design
                        val building = design.blueprint.building
                        city = CivsRules.enqueue(CivsRules.placeSite(current, current.owner, building), current.owner, building.id)
                        CompletableFuture.completedFuture(Unit)
                    }, {}, { h.time })
                fun pulse() {
                    development.pulseAccessRepair()
                    h.tick()
                    development.pulse()
                    h.tick()
                }
                pulse()
                development.progress(city.id)?.reason shouldBe "world-busy"
                city.building(id) shouldBe null
                committed shouldBe emptyList()
                h.time += 300_001 // The completed infrastructure check is cached for five minutes.
                pulse()
                development.progress(city.id)?.stage shouldBe "queued"
                verify(exactly = 0) { h.blueprints.smallDecorations(any()) }
                city.constructionQueue shouldBe listOf(id)
                city.building(id) shouldBe reserved.building
                val accepted = committed.single()
                accepted.terrain?.route shouldBe plan.routes.getValue(id.toString())
                CivsAutonomy.cost(park.type, 1, accepted.blueprint.materials) shouldBe Stock(wood = 1)

                // A single captured plank makes both the order and the physical debit observable.
                fun journal(b: CivBuilding) = CivPlacementPlan(b.id, city.id, city.worldId,
                    b.copy(phase = BuildingPhase.CONSTRUCTING),
                    listOf(CivPlanBlock(b.bounds.min, "minecraft:air", "minecraft:oak_planks")), "a".repeat(64),
                    CivTerraformPlan(b.bounds, emptyList(), plan.routes.getValue(b.id.toString()), b.anchor.y, 0, 0))
                val entrance = reserved.building.entrance
                h.world.loadChunk(entrance.x shr 4, entrance.z shr 4)
                // Let background city updates finish while holding the order at its normal save boundary.
                every { h.store.save(match { it.construction == null }) } answers { CompletableFuture.completedFuture(firstArg()) }
                val queue = paidApproachQueue(h, city, journal(accepted.blueprint.building), journal(hut), surface)
                h.commit()
                val started = h.service.settlements().single()
                val order = requireNotNull(started.construction)
                order.id shouldBe queue.orderId
                order.buildingId shouldBe id
                order.cost shouldBe Stock()
                order.materials shouldBe bill
                order.payment shouldBe CivConstructionPayment()
                started.workers.single().items shouldBe builder.items
                val ready = started.copy(construction = order.copy(phase = ConstructionPhase.READY_TO_PLACE))
                val paid = CivsRules.payBatch(ready, ready.owner, order.id, 0, bill)
                city = CivsRules.completeBatch(paid, paid.owner, order.id)
                city.building(id)?.phase shouldBe BuildingPhase.ACTIVE
                city.workers.single().items!![CivsEquipment.BAG] shouldBe CivResidentItem("OAK_PLANKS", 1)

                val finished = city
                development.reset()
                h.time += 300_001
                pulse()
                verify(exactly = 3) { placement.infrastructure(any()) }
                verify(exactly = 2) { placement.reserved(any(), reserved) }
                verify(exactly = 0) { placement.decoration(any(), any(), any()) }
                city shouldBe finished
                development.cancel()
            }
        }
    }
})
