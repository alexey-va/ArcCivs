package ru.arc.civs

import com.google.gson.Gson
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** The command is a small router; every mutation is re-authorized by the service. */
class CivsCommand(
    private val host: CivsUiHost,
    private val ui: CivsUi,
    private val text: CivsText,
    private val tasks: LifecycleTaskScope,
    private val debugState: (String, UUID?, UUID?) -> Map<String, Any?> = { _, _, _ -> mapOf("available" to false) },
    private val configureSetting: (UUID, CivSettlementSetting, Boolean) -> java.util.concurrent.CompletableFuture<Unit> = { _, _, _ ->
        java.util.concurrent.CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val repairStorageRacks: (UUID, UUID) -> java.util.concurrent.CompletableFuture<Map<String, Int>> = { _, _ ->
        java.util.concurrent.CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val retryConstruction: (UUID) -> java.util.concurrent.CompletableFuture<Unit> = {
        java.util.concurrent.CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val debugLayout: (UUID, Boolean) -> java.util.concurrent.CompletableFuture<Map<String, Any?>> = { _, _ ->
        java.util.concurrent.CompletableFuture.failedFuture(CivsRejection("layout-export-unavailable")) },
    private val prepareHotload: () -> Map<String, Any?> = { mapOf("state" to "failed", "failure" to "hotload-unavailable") },
    private val hotloadStatus: () -> Map<String, Any?> = { mapOf("state" to "active") },
    private val debugTerrainAt: (UUID, UUID, CivPosition) -> Map<String, Any?> = { _, _, _ ->
        mapOf("error" to "terrain-capture-unavailable") },
    private val saveTerrainCapture: (() -> Map<String, Any?>) -> CompletableFuture<Path> = {
        CompletableFuture.failedFuture(CivsRejection("terrain-file-unavailable")) },
    private val saveSettlementCapture: (UUID, () -> Settlement) -> CompletableFuture<Path> = { _, _ ->
        CompletableFuture.failedFuture(CivsRejection("settlement-file-unavailable")) },
    private val foundVillages: (UUID, Int, String, Int) -> CompletableFuture<Any> = { _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("village-search-unavailable")) },
    private val cancelVillageSearch: () -> Unit = { throw CivsRejection("village-search-unavailable") },
    private val villageSearchStatus: () -> Map<String, Any?> = { mapOf("state" to "unavailable") },
    private val refitGate: (UUID, UUID, String?) -> CompletableFuture<Map<String, Any?>> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val infillWall: (UUID, UUID, UUID, String?) -> CompletableFuture<Map<String, Any?>> = { _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val refitWarehouse: (UUID, UUID, String?) -> CompletableFuture<Map<String, Any?>> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-ready")) },
    private val foundVillageAt: (UUID, String, String, String, CivPosition) -> CompletableFuture<Any> = { _, _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("village-search-unavailable")) },
    private val refoundVillageAt: (UUID, String, String, String, CivPosition, UUID) -> CompletableFuture<Any> = { _, _, _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val labGrowth: (UUID, String) -> Map<String, Any?> = { _, _ -> throw CivsRejection("lab-growth-unavailable") },
    private val repairMineOpening: (UUID, UUID) -> CompletableFuture<Map<String, Any?>> = { _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val repairAuthoredVegetation: (UUID, UUID, CivBox) -> CompletableFuture<Map<String, Any?>> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val repairPlatformEdge: (UUID, UUID, CivPlatformEdgeWindow, String?) -> CompletableFuture<Map<String, Any?>> = { _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-authorized")) },
    private val armNavigationCapture: (UUID, UUID, Long, CivPosition) -> Pair<Map<String, Any?>, CompletableFuture<Map<String, Any?>>> = { _, _, _, _ ->
        throw CivsRejection("navigation-file-unavailable") },
    private val operatorSnapshot: () -> Map<String, Any?> = { mapOf("ready" to false) },
) : CommandExecutor, TabCompleter {
    private val streetReview = CivsStreetReview()

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        val route = args.firstOrNull()?.lowercase()
        if (route == "debug" || route == "admin") return operatorCommand(sender, args, route == "debug")
        if ((route?.startsWith("debug-") == true || route == "help" && args.getOrNull(1)?.startsWith("debug", true) == true)
            && !localConsole(sender)) return denied(sender)
        if (args.firstOrNull() == "lab-growth") {
            val cityId = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val action = args.getOrNull(2)
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 3 || cityId == null || action !in setOf("on", "off", "status") -> "invalid-lab-growth-arguments"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            val result = if (error != null) mapOf("error" to error) else runCatching {
                labGrowth(requireNotNull(cityId), requireNotNull(action))
            }.getOrElse { mapOf("error" to (CivsDiagnostics.rejection(it)?.reason ?: "lab-growth-failed")) }
            sender.sendMessage("ARCCIVS_LAB_GROWTH " + Gson().toJson(result))
            return true
        }
        if (args.firstOrNull() in setOf("found-village-at", "lab-refound-village-at")) {
            val refound = args.first() == "lab-refound-village-at"
            val epoch = args.getOrNull(8)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val source = if (refound) "lab-reset-anchor" else "explicit-bootstrap-anchor"
            val owner = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val worldName = args.getOrNull(2)
            val style = args.getOrNull(3)
            val name = args.getOrNull(4)
            val coordinates = args.drop(5).take(3).map { it.toIntOrNull() }
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != (if (refound) 9 else 8) || refound && (epoch == null || worldName != "arccivs_lab") ||
                    owner == null || worldName.isNullOrBlank() || style.isNullOrBlank() ||
                    name.isNullOrBlank() || name.length > 32 || name.any(Char::isISOControl) ||
                    coordinates.any { it == null } -> "invalid-village-search-arguments"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            fun reply(value: Any) = sender.sendMessage("ARCCIVS_VILLAGE_BOOTSTRAP " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "error" to error))
            else runCatching {
                val origin = CivPosition(requireNotNull(coordinates[0]), requireNotNull(coordinates[1]), requireNotNull(coordinates[2]))
                if (refound) refoundVillageAt(requireNotNull(owner), requireNotNull(worldName), requireNotNull(style),
                    requireNotNull(name), origin, requireNotNull(epoch))
                else foundVillageAt(requireNotNull(owner), requireNotNull(worldName), requireNotNull(style), requireNotNull(name), origin)
            }
                .onSuccess { future ->
                    reply(mapOf("state" to "accepted", "owner" to owner, "world" to worldName, "name" to name,
                        "source" to source, "requested" to 1))
                    future.whenCompleteSync(tasks) { result, failure ->
                        if (failure == null && result != null) reply(mapOf("source" to source, "result" to result))
                        else reply(mapOf("state" to "failed", "error" to
                            (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "village-search-failed")))
                    }
                }.onFailure { reply(mapOf("state" to "failed", "error" to
                    (CivsDiagnostics.rejection(it)?.reason ?: "village-search-failed"))) }
            return true
        }
        if (args.firstOrNull() in setOf("found-villages", "village-search-status", "village-search-cancel")) {
            val status = args.firstOrNull() == "village-search-status"
            val cancel = args.firstOrNull() == "village-search-cancel"
            val reference = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val count = args.getOrNull(2)?.toIntOrNull()
            val prefix = args.getOrNull(3)
            val batch = if (args.size > 4) args[4].toIntOrNull() else 0
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                (status || cancel) && args.size != 1 -> "invalid-village-search-arguments"
                !status && !cancel && (args.size !in 4..5 || reference == null || count == null || count !in 1..5 ||
                    prefix == null || prefix.isBlank() || prefix.length > 24 || batch == null || batch !in 0..CivsVillageSites.MAXIMUM_BATCH) -> "invalid-village-search-arguments"
                !cancel && (hotloadStatus()["state"] != "active" || !host.ready()) -> "not-ready"
                else -> null
            }
            fun reply(value: Any) = sender.sendMessage("ARCCIVS_VILLAGE_SEARCH " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "error" to error))
            else if (status) reply(villageSearchStatus())
            else if (cancel) runCatching {
                cancelVillageSearch()
                villageSearchStatus()
            }.onSuccess { reply(mapOf("state" to "cancel-requested", "status" to it)) }
                .onFailure { reply(mapOf("state" to "failed", "error" to
                    (CivsDiagnostics.rejection(it)?.reason ?: "village-search-cancel-failed"))) }
            else runCatching { foundVillages(requireNotNull(reference), requireNotNull(count), requireNotNull(prefix), requireNotNull(batch)) }
                .onSuccess { future ->
                    reply(mapOf("state" to "accepted", "reference" to reference, "requested" to count, "prefix" to prefix, "batch" to batch))
                    future.whenCompleteSync(tasks) { result, failure ->
                        if (failure == null && result != null) reply(result)
                        else reply(mapOf("state" to "failed", "error" to
                            (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "village-search-failed")))
                    }
                }.onFailure { reply(mapOf("state" to "failed", "error" to
                    (CivsDiagnostics.rejection(it)?.reason ?: "village-search-failed"))) }
            return true
        }
        if (args.firstOrNull() == "hotload") {
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 2 || args[1] !in setOf("prepare", "status") -> "invalid-hotload-arguments"
                else -> null
            }
            val receipt = if (error != null) mapOf("schema" to 1, "state" to "failed", "error" to error)
                else if (args[1] == "prepare") prepareHotload() else hotloadStatus()
            sender.sendMessage(hotloadLine(receipt))
            return true
        }
        if (args.firstOrNull() == "debug-navigation-file") {
            val city = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val worker = args.getOrNull(3)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val cycle = args.getOrNull(4)?.toLongOrNull()
            val coordinates = args.drop(5).map { it.toIntOrNull() }
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 8 || args.getOrNull(1) != "arm" -> "invalid-navigation-arguments"
                city == null -> "invalid-city-id"
                worker == null -> "invalid-worker-id"
                cycle == null || cycle < 0 -> "invalid-navigation-cycle"
                coordinates.any { it == null } -> "invalid-navigation-goal"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            fun reply(receipt: Map<String, Any?>) = sender.sendMessage("ARCCIVS_NAVIGATION_FILE " + Gson().toJson(receipt))
            fun failed(failure: Throwable) = reply(mapOf("schema" to 1, "state" to "failed", "error" to
                (CivsDiagnostics.rejection(failure)?.reason ?: "navigation-file-failed")))
            if (error != null) failed(CivsRejection(error))
            else runCatching {
                armNavigationCapture(requireNotNull(city), requireNotNull(worker), requireNotNull(cycle),
                    CivPosition(requireNotNull(coordinates[0]), requireNotNull(coordinates[1]), requireNotNull(coordinates[2])))
            }.onSuccess { (receipt, completion) ->
                reply(receipt)
                completion.whenCompleteSync(tasks) { result, failure ->
                    if (failure == null && result != null) reply(result) else failed(failure ?: CivsRejection("navigation-file-failed"))
                }
            }.onFailure(::failed)
            return true
        }
        if (args.firstOrNull() == "debug-settlement-file") {
            val city = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 2 -> "invalid-settlement-arguments"
                city == null -> "invalid-city-id"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            if (error != null) sender.sendMessage(settlementFileLine(failure = CivsRejection(error)))
            else runCatching {
                saveSettlementCapture(requireNotNull(city)) {
                    host.settlements().firstOrNull { it.id == city } ?: throw CivsRejection("city-not-found")
                }
            }.getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { path, failure ->
                sender.sendMessage(settlementFileLine(path, failure))
            }
            return true
        }
        if (args.firstOrNull() in setOf("debug-terrain-at", "debug-terrain-file-at")) {
            val toFile = args.firstOrNull() == "debug-terrain-file-at"
            val city = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val worker = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val coordinates = args.drop(3).map { it.toIntOrNull() }
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 6 -> "invalid-terrain-arguments"
                city == null -> "invalid-city-id"
                worker == null -> "invalid-worker-id"
                coordinates.any { it == null } -> "invalid-terrain-position"
                hotloadStatus()["state"] != "active" -> "not-ready"
                else -> null
            }
            if (toFile) {
                if (error != null) sender.sendMessage(terrainFileLine(failure = CivsRejection(error)))
                else runCatching {
                    saveTerrainCapture { debugTerrainAt(requireNotNull(city), requireNotNull(worker), CivPosition(
                        requireNotNull(coordinates[0]), requireNotNull(coordinates[1]), requireNotNull(coordinates[2]))) }
                }.getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { path, failure ->
                    CivsDiagnostics.event("terrain_file_capture", "city" to city, "worker" to worker,
                        "center" to CivPosition(requireNotNull(coordinates[0]), requireNotNull(coordinates[1]), requireNotNull(coordinates[2])),
                        "status" to if (failure == null && path != null) "saved" else "failed",
                        "reason" to if (failure == null && path != null) null else
                            (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "terrain-file-write-failed"))
                    sender.sendMessage(terrainFileLine(path, failure))
                }
                return true
            }
            val receipt = if (error != null) mapOf("error" to error) else runCatching {
                debugTerrainAt(requireNotNull(city), requireNotNull(worker), CivPosition(
                    requireNotNull(coordinates[0]), requireNotNull(coordinates[1]), requireNotNull(coordinates[2])))
            }.getOrElse { mapOf("error" to (CivsDiagnostics.rejection(it)?.reason ?: "terrain-capture-failed")) }
            sender.sendMessage("ARCCIVS_TERRAIN_CAPTURE " + Gson().toJson(
                mapOf("schema" to 1, "source" to "fresh-native-command", "focus_origin" to "operator-request") + receipt +
                    ("state" to if (receipt["error"] == null) "captured" else "failed")))
            return true
        }
        if (!sender.hasPermission("arccivs.use")) return denied(sender)
        if (hotloadStatus()["state"] != "active") {
            sender.sendMessage(text.error(sender as? Player, "reason.not-ready"))
            return true
        }
        if (args.firstOrNull() == "retry-construction") {
            if (sender is Player || !sender.hasPermission("arccivs.admin")) {
                sender.sendMessage(text.error(sender as? Player, "reason.not-authorized")); return true
            }
            val city = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (args.size != 2 || city == null) sender.sendMessage("Usage: civs retry-construction <city UUID>")
            else retryConstruction(city).whenCompleteSync(tasks) { _, failure ->
                sender.sendMessage("ARCCIVS_CONSTRUCTION_RETRY " + Gson().toJson(mapOf("city" to city,
                    "committed" to (failure == null), "failure" to failure?.let {
                        CivsDiagnostics.rejection(it)?.reason ?: it.javaClass.simpleName })))
            }
            return true
        }
        if (args.firstOrNull() == "infill-wall") {
            val mode = args.getOrNull(1)
            fun id(index: Int) = args.getOrNull(index)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val city = id(2); val gate = id(3); val wall = id(4); val proof = args.getOrNull(5)
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                mode !in setOf("preview", "apply") || city == null || gate == null || wall == null ||
                    mode == "preview" && args.size != 5 || mode == "apply" && (args.size != 6 || proof == null) -> "invalid-wall-infill-arguments"
                else -> null
            }
            fun reply(value: Map<String, Any?>) = sender.sendMessage("ARCCIVS_WALL_INFILL " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "reason" to error))
            else runCatching { infillWall(requireNotNull(city), requireNotNull(gate), requireNotNull(wall), proof) }
                .getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { value, failure ->
                    if (failure == null && value != null) reply(value)
                    else reply(mapOf("state" to "failed", "city" to city, "gate" to gate, "wall" to wall,
                        "reason" to (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "wall-infill-failed"),
                        "details" to failure?.let { CivsDiagnostics.rejection(it)?.values }))
                }
            return true
        }
        if (args.firstOrNull() == "refit-warehouse") {
            val mode = args.getOrNull(1)
            val city = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val warehouse = args.getOrNull(3)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val proof = args.getOrNull(4)
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                mode !in setOf("preview", "apply") || city == null || warehouse == null ||
                    mode == "preview" && args.size != 4 || mode == "apply" && (args.size != 5 || proof == null) -> "invalid-warehouse-refit-arguments"
                else -> null
            }
            fun reply(value: Map<String, Any?>) = sender.sendMessage("ARCCIVS_WAREHOUSE_REFIT " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "reason" to error))
            else runCatching { refitWarehouse(requireNotNull(city), requireNotNull(warehouse), proof) }
                .getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { value, failure ->
                    if (failure == null && value != null) reply(value)
                    else reply(mapOf("state" to "failed", "city" to city, "warehouse" to warehouse,
                        "reason" to (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "warehouse-refit-failed"),
                        "details" to failure?.let { CivsDiagnostics.rejection(it)?.values }))
                }
            return true
        }
        if (args.firstOrNull() == "refit-gate") {
            val mode = args.getOrNull(1)
            val city = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val gate = args.getOrNull(3)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val proof = args.getOrNull(4)
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                mode !in setOf("preview", "apply") || city == null || gate == null ||
                    mode == "preview" && args.size != 4 || mode == "apply" && (args.size != 5 || proof == null) -> "invalid-gate-refit-arguments"
                else -> null
            }
            fun reply(value: Map<String, Any?>) = sender.sendMessage("ARCCIVS_GATE_REFIT " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "reason" to error))
            else runCatching { refitGate(requireNotNull(city), requireNotNull(gate), proof) }
                .getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { value, failure ->
                    if (failure == null && value != null) reply(value)
                    else reply(mapOf("state" to "failed", "city" to city, "gate" to gate,
                        "reason" to (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "gate-refit-failed"),
                        "details" to failure?.let { CivsDiagnostics.rejection(it)?.values }))
                }
            return true
        }
        if (args.firstOrNull() == "repair-platform-edge") {
            val mode = args.getOrNull(1)
            val local = mode == "review" || mode == "confirm"
            val face = CivPlatformEdgeFace.entries.firstOrNull { it.name.equals(args.getOrNull(4), ignoreCase = true) }
            val apron = face == CivPlatformEdgeFace.APRON
            val first = if (apron) -1 else args.getOrNull(5)?.toIntOrNull()
            val last = if (apron) 1 else args.getOrNull(6)?.toIntOrNull()
            val proof = if (mode == "apply") args.lastOrNull() else null
            val windowSize = args.size - when (mode) {
                "apply", "review" -> 1
                "confirm" -> 3
                else -> 0
            }
            val number = if (local) args.getOrNull(windowSize)?.toLongOrNull() else null
            val contour = windowSize == 8 && args[7] == "contour"
            val terrace = windowSize == 8 && args[7] == "terrace"
            val slope = windowSize == 8 && args[7] == "slope"
            val snow = windowSize == 8 && args[7] == "snow" && face == CivPlatformEdgeFace.STREET
            val maxJoinStep = if (terrace) 2 else if (windowSize == 8 && !contour && !slope && !snow) args[7].toIntOrNull() else 1
            val validMode = if (local) (face == CivPlatformEdgeFace.CURB || face == CivPlatformEdgeFace.STREET) &&
                (windowSize == 7 || snow) && number != null && number > 0
            else mode in setOf("preview", "apply") && (if (apron) windowSize == 5 else windowSize in 7..8)
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                !validMode || face == null || first == null || last == null ||
                    maxJoinStep == null || maxJoinStep !in 1..3 -> "invalid-platform-edge-arguments"
                mode == "apply" && proof?.matches(CivsPlatformEdge.PROOF) != true -> "platform-edge-invalid-proof"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            var attempt: CivsStreetReview.Attempt? = null
            fun reply(value: Map<String, Any?>) {
                if (!local) return sender.sendMessage("ARCCIVS_PLATFORM_EDGE " + Gson().toJson(value))
                val counts = when {
                    value["state"] != "failed" -> runCatching { streetReview.finish(requireNotNull(attempt), value) }
                        .getOrElse { mapOf("rejected" to 1) }
                    value["reason"] in setOf("city-busy", "storage-busy", "stale-city", "platform-edge-occupied",
                        "platform-edge-busy", "platform-edge-source-changed", "platform-edge-stale-preview") ->
                        mapOf("retry" to 1)
                    else -> mapOf("rejected" to 1)
                }
                sender.sendMessage("ARCCIVS_STREET_COUNTS " + Gson().toJson(counts + ("request" to (number ?: 0L))))
            }
            if (error != null) {
                reply(mapOf("state" to "failed", "reason" to error))
                return true
            }
            val (city, building) = edgeTarget(args[2], args[3]) ?: run {
                reply(mapOf("state" to "failed", "reason" to "platform-edge-target-not-unique"))
                return true
            }
            runCatching {
                val window = CivPlatformEdgeWindow(requireNotNull(face), requireNotNull(first), requireNotNull(last),
                    requireNotNull(maxJoinStep), contour = true.takeIf { contour }, streetCut = true.takeIf { terrace },
                    slope = true.takeIf { slope }, landings = true.takeIf { face == CivPlatformEdgeFace.STREET },
                    sharedRoutes = true.takeIf { face == CivPlatformEdgeFace.STREET }, snow = true.takeIf { snow },
                    retainedOwners = true.takeIf { face == CivPlatformEdgeFace.STREET },
                    sharedEntries = true.takeIf { face == CivPlatformEdgeFace.STREET },
                    throughEntries = true.takeIf { face == CivPlatformEdgeFace.STREET })
                if (local) {
                    val counts = if (mode == "confirm") args[windowSize + 1].toInt() to args[windowSize + 2].toInt() else null
                    attempt = streetReview.begin(sender as ConsoleCommandSender, requireNotNull(number),
                        CivsStreetReview.Page(city, building, window), counts)
                }
                repairPlatformEdge(city, building, window, attempt?.proof ?: proof)
            }.getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { value, failure ->
                if (failure == null && value != null) reply(value)
                else {
                    val refusal = failure?.let(CivsDiagnostics::rejection)
                    reply(mapOf("state" to "failed", "city" to city, "building" to building,
                        "reason" to (refusal?.reason ?: "platform-edge-failed"), "details" to refusal?.values))
                }
            }
            return true
        }
        if (args.firstOrNull() == "repair-authored-vegetation") {
            val city = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val building = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val coordinates = args.drop(3).map { it.toIntOrNull() }
            val region = if (coordinates.size == 6 && coordinates.all { it != null }) CivBox(
                CivPosition(coordinates[0]!!, coordinates[1]!!, coordinates[2]!!),
                CivPosition(coordinates[3]!!, coordinates[4]!!, coordinates[5]!!)) else null
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 9 || city == null || building == null || region == null -> "invalid-vegetation-repair-arguments"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            fun reply(value: Map<String, Any?>) = sender.sendMessage("ARCCIVS_AUTHORED_VEGETATION " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "reason" to error))
            else runCatching { repairAuthoredVegetation(requireNotNull(city), requireNotNull(building), requireNotNull(region)) }
                .getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { value, failure ->
                    if (failure == null && value != null) reply(value)
                    else reply(mapOf("state" to "failed", "city" to city, "building" to building,
                        "reason" to (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "vegetation-repair-failed")))
                }
            return true
        }
        if (args.firstOrNull() == "repair-mine-opening") {
            val city = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val building = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val error = when {
                sender !is ConsoleCommandSender || !sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin") -> "not-authorized"
                args.size != 3 || city == null || building == null -> "invalid-mine-opening-arguments"
                hotloadStatus()["state"] != "active" || !host.ready() -> "not-ready"
                else -> null
            }
            fun reply(value: Map<String, Any?>) = sender.sendMessage("ARCCIVS_MINE_OPENING " + Gson().toJson(value))
            if (error != null) reply(mapOf("state" to "failed", "reason" to error))
            else runCatching { repairMineOpening(requireNotNull(city), requireNotNull(building)) }
                .getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { value, failure ->
                    if (failure == null && value != null) reply(value)
                    else reply(mapOf("state" to "failed", "city" to city, "building" to building,
                        "reason" to (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "mine-opening-failed")))
                }
            return true
        }
        if (args.firstOrNull() in setOf("repair-warehouse", "repair-storage-racks")) {
            if (sender is Player || !sender.hasPermission("arccivs.admin")) {
                sender.sendMessage(text.error(sender as? Player, "reason.not-authorized")); return true
            }
            val city = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val building = args.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (args.size != 3 || city == null || building == null) sender.sendMessage("Usage: civs repair-storage-racks <city UUID> <building UUID>")
            else repairStorageRacks(city, building).whenCompleteSync(tasks) { counts, failure ->
                sender.sendMessage("ARCCIVS_STORAGE_REPAIR " + Gson().toJson(mapOf("city" to city, "building" to building,
                    "completed" to (failure == null), "counts" to counts,
                    "failure" to failure?.let { CivsDiagnostics.rejection(it)?.reason ?: it.javaClass.simpleName })))
            }
            return true
        }
        if (args.firstOrNull() == "settings") {
            if (sender is Player || !sender.hasPermission("arccivs.admin")) {
                sender.sendMessage(text.error(sender as? Player, "reason.not-authorized"))
                return true
            }
            val cityId = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val setting = args.getOrNull(2)?.let { name -> CivSettlementSetting.entries.firstOrNull {
                it.name.lowercase().replace('_', '-') == name
            } }
            val enabled = when (args.getOrNull(3)) { "on" -> true; "off" -> false; else -> null }
            if (args.size != 4 || cityId == null || setting == null || enabled == null) {
                sender.sendMessage("Usage: civs settings <city UUID> <chunk-loading|immortal-residents|auto-construction-materials|garrison-supplies> <on|off>")
            } else configureSetting(cityId, setting, enabled).whenCompleteSync(tasks) { _, failure ->
                sender.sendMessage("ARCCIVS_SETTING " + Gson().toJson(mapOf("city" to cityId.toString(), "setting" to setting.name,
                    "enabled" to enabled, "committed" to (failure == null), "failure" to failure?.let { CivsDiagnostics.rejection(it)?.reason ?: it.javaClass.simpleName })))
            }
            return true
        }
        if (args.firstOrNull() == "status" && args.size <= 2 && sender.hasPermission("arccivs.admin")) {
            val id = args.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val city = if (args.size == 2) host.settlements().find { it.id == id } else (sender as? Player)?.let(host::city)
            sender.sendMessage(statusLine(host, city))
            return true
        }
        val player = sender as? Player
        if (player == null) {
            sender.sendMessage(text.warning(null as Player?, "common.player-only"))
            return true
        }
        if (args.firstOrNull() == "give-resurrection-scroll") {
            if (args.size != 1 || !player.hasPermission("arccivs.admin")) {
                player.sendMessage(text.error(player, "reason.not-authorized"))
            } else {
                val item = CivsResurrectionScroll.create(text, player)
                val free = (0..35).firstOrNull { player.inventory.getItem(it)?.let { stack -> stack.type.isAir || stack.amount <= 0 ||
                    stack.isSimilar(item) && stack.amount < stack.maxStackSize } != false }
                if (free == null) player.sendMessage(text.error(player, "reason.storage-full"))
                else {
                    val existing = player.inventory.getItem(free)
                    player.inventory.setItem(free, if (existing != null && existing.isSimilar(item)) existing.clone().apply { amount++ } else item)
                    player.sendMessage(text.info(player, "resurrection.given"))
                }
            }
            return true
        }
        when {
            args.isEmpty() -> ui.open(player)
            args.contentEquals(arrayOf("villages")) -> ui.openVillages(player)
            args.contentEquals(arrayOf("help")) && player.isOnline && player.hasPermission("arccivs.admin") -> {
                player.sendMessage(text.info(player, "common.command-help"))
                player.sendMessage(text.render(player, "admin.usage"))
            }
            args.firstOrNull() == "autonomous" && player.hasPermission("arccivs.admin") -> {
                if (args.size == 1) ui.openAutonomous(player)
                else if (args.size >= 3) host.beginAutonomousSelection(player, args.drop(2).joinToString(" "), args[1])
                    .whenCompleteSync(tasks) { _, failure ->
                        if (!player.isOnline) return@whenCompleteSync
                        if (failure != null) player.sendMessage(text.failure(player, failure)) else ui.resumePlacement(player)
                    }
                else player.sendMessage(text.info(player, "autonomy.command-help"))
            }
            args.contentEquals(arrayOf("preview")) -> host.movePreview(player).whenCompleteSync(tasks) { _, failure ->
                if (!player.isOnline) return@whenCompleteSync
                if (failure != null) player.sendMessage(text.failure(player, failure)) else ui.resumePlacement(player)
            }
            args.contentEquals(arrayOf("reload")) && player.hasPermission("arccivs.admin") ->
                host.reload(player).whenCompleteSync(tasks) { _, failure ->
                    if (!player.isOnline) return@whenCompleteSync
                    if (failure != null) player.sendMessage(text.failure(player, failure)) else ui.open(player)
                }
            else -> player.sendMessage(text.info(player, "common.command-help"))
        }
        return true
    }

    /** Resolve both selectors again on apply. The proof still binds the original city and building IDs. */
    private fun edgeTarget(city: String, building: String): Pair<UUID, UUID>? {
        if (!city.startsWith("name:") || !building.startsWith("type:")) {
            return runCatching { UUID.fromString(city) to UUID.fromString(building) }.getOrNull()
        }
        val name = city.removePrefix("name:").takeIf { it.isNotBlank() } ?: return null
        val kind = building.removePrefix("type:")
        val type = BuildingType.entries.firstOrNull { it.name == kind } ?: return null
        val settlement = host.settlements().singleOrNull { it.name == name } ?: return null
        val plot = settlement.buildings.singleOrNull { it.type == type } ?: return null
        return settlement.id to plot.id
    }

    private fun localConsole(sender: CommandSender) = sender is ConsoleCommandSender && sender !is RemoteConsoleCommandSender

    private fun denied(sender: CommandSender): Boolean {
        sender.sendMessage(text.error(sender as? Player, "reason.not-authorized"))
        return true
    }

    private fun operatorCommand(sender: CommandSender, args: Array<out String>, debug: Boolean): Boolean {
        val player = sender as? Player
        if (!localConsole(sender) && (debug || player?.isOnline != true)) return denied(sender)
        if (!sender.hasPermission("arccivs.use") || !sender.hasPermission("arccivs.admin")) return denied(sender)
        val layout = args.getOrNull(1).equals("layout", true)
        if (!debug && args.size > 1 && !layout) {
            sender.sendMessage(text.info(player, "admin.usage"))
            return true
        }
        val lifecycle = hotloadStatus()
        val active = lifecycle["state"] == "active"
        if (args.size == 1) {
            val state = if (active) operatorSnapshot() else mapOf(
                "version" to lifecycle["version"], "ready" to false, "hotload" to lifecycle["state"])
            if (debug) sender.sendMessage(CivsDebug.lines(emptyList()) { _, _, _ -> state }.single())
            else showAdmin(sender, player, state)
        } else if (!active) {
            sender.sendMessage(text.error(player, "reason.not-ready"))
        } else if (layout) {
            CivsLayoutDebug.request(args.drop(2), debugLayout).whenCompleteSync(tasks) { receipt, failure ->
                if (debug) sender.sendMessage(CivsLayoutDebug.line(receipt, failure))
                else if (player == null || player.isOnline) {
                    if (failure == null) sender.sendMessage(text.success(player, "admin.layout-saved"))
                    else sender.sendMessage(text.error(player, when (CivsDiagnostics.rejection(failure)?.reason) {
                        "invalid-layout-arguments", "invalid-city-id" -> "admin.layout-usage"
                        "city-not-found" -> "admin.city-missing"
                        else -> "admin.layout-failed"
                    }))
                }
            }
        } else CivsDebug.lines(args.drop(1), debugState).forEach(sender::sendMessage)
        return true
    }

    private fun showAdmin(sender: CommandSender, player: Player?, state: Map<String, Any?>) {
        if (state["ready"] == true) {
            sender.sendMessage(text.render(player, "admin.summary", "cities" to state["cities_total"],
                "residents" to state["active_npcs"]))
            val unhealthy = state["unhealthy_cities"] as? Int
            if (unhealthy != null && unhealthy > 0) sender.sendMessage(text.warning(player, "admin.unhealthy", "count" to unhealthy))
            if (player != null) {
                sender.sendMessage(text.render(player, "admin.villages-hint"))
                if (state["busy_cities"] == 0 && state["active_construction"] == 0 && state["preview_loads"] == 0)
                    sender.sendMessage(text.render(player, "admin.reload-hint"))
            } else sender.sendMessage(text.render(null, "admin.search-hint"))
            sender.sendMessage(text.render(player, "admin.layout-usage"))
        } else sender.sendMessage(text.warning(player, if (state["loading"] == true) "admin.loading" else "admin.unavailable"))
        if (player == null && state["ready"] != true) sender.sendMessage(text.render(null, "admin.hotload-hint"))
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<out String>): List<String> {
        val console = localConsole(sender)
        if (!console && (sender !is Player || !sender.isOnline || args.firstOrNull()?.startsWith("debug", true) == true))
            return emptyList()
        val choices = completions(sender.hasPermission("arccivs.use"), sender.hasPermission("arccivs.admin"), args, console)
        if (choices.isEmpty() || args.firstOrNull() == "hotload" || hotloadStatus()["state"] == "active") return choices
        if (args.size != 1) return emptyList()
        return choices.filter { it in setOf("admin", "debug", "hotload", "village-search-cancel") }
    }

    companion object {
        internal fun completions(use: Boolean, admin: Boolean, args: Array<out String>, console: Boolean = false): List<String> {
            if (!use) return emptyList()
            if (console && admin && args.size == 2 && args[0] == "hotload")
                return listOf("prepare", "status").filter { it.startsWith(args[1], true) }
            if (console && admin && args.size == 2 && args[0] == "repair-platform-edge")
                return listOf("preview", "apply", "review", "confirm").filter { it.startsWith(args[1], true) }
            if (console && admin && args.size == 2 && args[0] in setOf("refit-gate", "refit-warehouse", "infill-wall"))
                return listOf("preview", "apply").filter { it.startsWith(args[1], true) }
            if (console && admin && args.size == 5 && args[0] == "repair-platform-edge")
                return CivPlatformEdgeFace.entries.map { it.name.lowercase() }.filter { it.startsWith(args[4], true) }
            if (console && admin && args.size == 5 && args[0] == "found-villages")
                return (0..CivsVillageSites.MAXIMUM_BATCH).map { it.toString() }.filter { it.startsWith(args[4]) }
            val debug = console && args.firstOrNull().equals("debug", true)
            val manage = args.firstOrNull().equals("admin", true)
            if (admin && manage && args.size == 2) return listOf("layout").filter { it.startsWith(args[1], true) }
            if (admin && debug && args.size == 2)
                return (listOf("all") + CivsDebug.systems + CivsDebug.explicitSystems + "layout")
                    .filter { it.startsWith(args[1], true) }
            if (admin && (debug || manage) && args.size == 4 && args[1].equals("layout", true))
                return listOf("terrain").filter { it.startsWith(args[3], true) }
            if (!console && admin && args.size == 2 && args[0] == "autonomous")
                return CivsBlueprints.STYLES.filter { it.startsWith(args[1], true) }
            if (args.size != 1) return emptyList()
            val choices = buildList {
                if (!console) addAll(listOf("preview", "villages"))
                if (admin) {
                    add("admin")
                    add("status")
                    if (console) addAll(listOf("debug", "hotload", "debug-terrain-at", "debug-terrain-file-at",
                        "debug-settlement-file", "debug-navigation-file", "found-villages", "found-village-at",
                        "village-search-status", "village-search-cancel", "refit-gate", "refit-warehouse", "infill-wall", "repair-platform-edge"))
                    else addAll(listOf("reload", "autonomous", "give-resurrection-scroll"))
                }
            }
            return choices.filter { it.startsWith(args[0], true) }
        }

        private fun settlementFileLine(path: Path? = null, failure: Throwable? = null): String =
            "ARCCIVS_SETTLEMENT_FILE " + Gson().toJson(if (failure == null && path != null)
                mapOf("schema" to 1, "state" to "saved", "path" to path.toString())
            else mapOf("schema" to 1, "state" to "failed", "error" to
                (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "settlement-file-write-failed")))

        private fun terrainFileLine(path: Path? = null, failure: Throwable? = null): String =
            "ARCCIVS_TERRAIN_FILE " + Gson().toJson(if (failure == null && path != null)
                mapOf("schema" to 1, "state" to "saved", "path" to path.toString())
            else mapOf("schema" to 1, "state" to "failed", "error" to
                (failure?.let { CivsDiagnostics.rejection(it)?.reason } ?: "terrain-file-write-failed")))

        private fun hotloadLine(receipt: Map<String, Any?>): String = "ARCCIVS_HOTLOAD " + Gson().toJson(receipt)

        internal fun statusLine(host: CivsUiHost, city: Settlement?): String {
            val payload = linkedMapOf<String, Any?>(
                "ready" to host.ready(), "settlements" to host.settlements().size, "activeNpcs" to host.activeNpcCount(),
                "city" to city,
                "workerStatus" to city?.workers?.associate { it.id.toString() to host.workerStatus(it.id) },
            )
            return "ARCCIVS_STATUS " + Gson().toJson(payload)
        }
    }
}
