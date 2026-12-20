plugins {
    kotlin("jvm") version "2.3.0"
    id("com.gradleup.shadow") version "9.3.0"
    id("io.github.drownek.plugwright") version "2.0.4"
}
group = "ru.ruscrafting"
version = "0.1.431"
description = "Persistent player settlements and working citizens for RusCrafting"
val arcCorePluginVersion = "0.1.32"
java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }
kotlin { jvmToolchain(25) }
val integrationTestSourceSet = sourceSets.create("integrationTest") {
    kotlin.srcDir("src/integrationTest/kotlin")
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}
kotlin.target.compilations.getByName("integrationTest").associateWith(kotlin.target.compilations.getByName("main"))
configurations["integrationTestImplementation"].extendsFrom(configurations["testImplementation"])
configurations["integrationTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])
dependencies {
    implementation(kotlin("stdlib"))
    implementation("ru.ruscrafting.arc:arc-core:2.7.100")
    implementation("ru.ruscrafting.arc:arc-core-logging:2.7.100")
    implementation("ru.ruscrafting.arc:arc-core-menu:2.7.100")
    implementation("ru.ruscrafting.arc:arc-core-paper:2.7.100")
    implementation("ru.ruscrafting.arc:arc-core-paper-menu:2.7.100")
    implementation("ru.ruscrafting.arc:arc-core-sql:2.7.100")
    implementation("com.google.code.gson:gson:2.11.0")
    compileOnly("ru.ruscrafting.arc:arc-core-paper-api:2.7.100")
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.github.retrooper:packetevents-spigot:2.12.1") { exclude(group = "io.netty") }
    compileOnly("com.github.angeschossen:LandsAPI:6.26.18")
    compileOnly("ru.ruscrafting:trails-api:2.3.22")
    compileOnly("com.github.LoneDev6:api-itemsadder:3.6.1")
    compileOnly("net.luckperms:api:5.5")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-testing:2.7.100")
    testImplementation("ru.ruscrafting.arc:arc-core-integration-testing:2.7.100")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-api:2.7.100")
    testImplementation("ru.ruscrafting:trails-api:2.3.22")
    testImplementation("com.github.LoneDev6:api-itemsadder:3.6.1")
    testImplementation("net.luckperms:api:5.5")
    testImplementation("io.kotest:kotest-runner-junit5:6.0.7")
    testImplementation("io.kotest:kotest-assertions-core:6.0.7")
    testImplementation("io.mockk:mockk:1.14.7")
    testImplementation("com.github.retrooper:packetevents-spigot:2.12.1") { exclude(group = "io.netty") }
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
val requestedTestForks = providers.gradleProperty("civsTestForks").orElse("1").get().toInt()
require(requestedTestForks in 1..4) { "civsTestForks must be between 1 and 4" }
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    inputs.property("civsTestForks", requestedTestForks)
    // Each submitted class starts a JVM with forkEvery=1; fixtures are not suites.
    include("**/*Test.class")
    maxHeapSize = "2g"
    jvmArgs("-Djdk.attach.allowAttachSelf=true", "-XX:+EnableDynamicAgentLoading")
    maxParallelForks = requestedTestForks
    // MockBukkit/MockK retain JVM state; isolate suites without increasing the heap.
    forkEvery = 1
}
tasks.test {
    // Mixed suites can also opt into a capture or export. Re-read the files even
    // when the same path was used earlier, and keep private output out of caches.
    val privateInputs = providers.environmentVariablesPrefixedBy("CIVS_").get().isNotEmpty()
    inputs.property("civsPrivateInputs", privateInputs)
    if (privateInputs) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Private replay or preview") { true }
    }
    // Private-input tools stay compiled, but do not start empty test JVMs in CI.
    fun optionalReplay(testClass: String, vararg inputVariables: String, requireAllInputs: Boolean = true) {
        val inputs = inputVariables.associateWith { providers.environmentVariable(it).orNull }
        if (inputs.values.all { it == null }) {
            exclude("ru/arc/civs/$testClass.class")
        } else {
            val missing = inputs.filterValues { it.isNullOrBlank() && (requireAllInputs || it != null) }.keys
            require(missing.isEmpty()) {
                "$testClass is missing replay inputs: ${missing.joinToString()}"
            }
        }
    }
    val forest = arrayOf("CIVS_AUTO2_FOREST_CITY", "CIVS_AUTO2_FOREST_CITY_SHA256",
        "CIVS_AUTO2_FOREST_TERRAIN", "CIVS_AUTO2_FOREST_TERRAIN_SHA256")
    val liveMine = arrayOf("CIVS_MINE_LIVE_STATE", "CIVS_MINE_LIVE_NATIVE", "CIVS_MINE_LIVE_NATIVE_SHA256")
    val mineContinuation = listOf("CIVS_MINE_CONTINUATION_NATIVE", "CIVS_MINE_CONTINUATION_NATIVE_SHA256")
    val currentMine = arrayOf("CIVS_MINE_CURRENT_STATE", "CIVS_MINE_CURRENT_NATIVE", "CIVS_MINE_CURRENT_NATIVE_SHA256") +
        mineContinuation.takeIf { inputs -> inputs.any { providers.environmentVariable(it).isPresent } }.orEmpty()
    optionalReplay("CivsActualCatalogSelectionTest", "CIVS_ACTUAL_CATALOG_ROOT")
    optionalReplay("CivsActualGeneratorPreviewTest", "CIVS_ACTUAL_LAYOUT_FIXTURE")
    optionalReplay("CivsActualTerrainConnectorReplayTest", "CIVS_CONNECTOR_FIXTURE")
    optionalReplay("CivsAuto2ForestCaptureTest", *forest)
    optionalReplay("CivsAuto2ObservedPlantingTest", *forest)
    optionalReplay("CivsGateTerrainReplayTest", "CIVS_GATE_REPLAY_INPUT")
    optionalReplay("CivsNativeAuto1GrowthReplayTest", "CIVS_AUTO1_GROWTH_INPUT")
    optionalReplay("CivsNativeFlatSupportReplayTest", "CIVS_FLAT_SUPPORT_NATIVE_INPUT")
    optionalReplay("CivsNativeGrowthPlanReplayTest", "CIVS_NATIVE_GROWTH_INPUT")
    optionalReplay("CivsNativePaidForesterApproachTest", "CIVS_PAID_APPROACH_INPUT")
    optionalReplay("CivsRoadApronNativeReplayTest", "CIVS_APRON_NATIVE_INPUT", "CIVS_APRON_LAYOUT_INPUT", "CIVS_APRON_REPLAY_OUT")
    optionalReplay("CivsRoadJunctionNativeReplayTest", "CIVS_JUNCTION_NATIVE_INPUT")
    optionalReplay("CivsRoadPassagePreviewTest", "CIVS_ROAD_NATIVE_INPUT")
    optionalReplay("CivsTownHallNativeReplayTest", "CIVS_HALL_REPLAY_INPUT")
    optionalReplay("CivsVillageCatalogLayoutTest", "CIVS_VILLAGE_CATALOG")
    optionalReplay("scenarios/Auto2MineCoverScenarioTest", "CIVS_SCENARIO_MINE_STATE")
    optionalReplay("scenarios/Auto2MineDescentScenarioTest", *liveMine)
    optionalReplay("scenarios/Auto2MineLavaBoundaryScenarioTest", *currentMine)
    optionalReplay("scenarios/Auto2MineUnavailableScenarioTest", *liveMine)
    optionalReplay("scenarios/Auto2ResidentForestryScenarioTest", "CIVS_SCENARIO_CITY_STATE")
    optionalReplay(
        "scenarios/Auto2ResidentMiningScenarioTest",
        "CIVS_SCENARIO_MINING_CITY_STATE",
        "CIVS_SCENARIO_MINING_CURRENT_CITY_STATE",
        requireAllInputs = false,
    )
    optionalReplay("scenarios/PrivateBlueprintScenarioTest", "CIVS_SCENARIO_SCHEMATICS_ROOT")
}
tasks.register<Test>("integrationTest") {
    description = "Runs disposable MySQL network-authority tests."
    group = "verification"
    testClassesDirs = integrationTestSourceSet.output.classesDirs
    classpath = integrationTestSourceSet.runtimeClasspath
    shouldRunAfter(tasks.test)
}
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") { expand("version" to project.version) }
}
tasks.jar { archiveClassifier.set("plain") }
val verificationHost = configurations.detachedConfiguration(
    dependencies.create("ru.ruscrafting:ArcCore:$arcCorePluginVersion"),
).apply { isTransitive = false }
val prepareHostArtifact by tasks.registering(Copy::class) {
    from({ verificationHost.singleFile }) { rename { "ArcCore.jar" } }
    into(layout.buildDirectory.dir("verification"))
}
tasks.shadowJar {
    dependsOn(prepareHostArtifact)
    archiveClassifier.set("")
    mergeServiceFiles()
    relocate("com.google.gson", "ru.arc.civs.internal.gson")
    exclude("ru/arc/paper/api/**")
    exclude("ru/arc/paper/sql/PaperSqlServiceProvider*.class")
    exclude("ru/arc/paper/sql/SharedPaperSqlService*.class")
    exclude("ru/arc/paper/redis/PaperRedisServiceProvider*.class")
    exclude("ru/arc/paper/redis/SharedPaperRedisService*.class")
    exclude("ru/arc/paper/metrics/PaperArcMetricsProvider*.class")
    exclude("ru/arc/paper/packet/PaperVisualPacketRuntime*.class")
    exclude("ru/arc/paper/display/PaperDisplayPassengerServiceProvider*.class")
    exclude("ru/arc/paper/runtime/PaperNativeCleanupServiceProvider*.class")
    exclude("ru/arc/paper/scene/PaperSceneObservationServiceProvider*.class")
    exclude("ru/arc/paper/scene/PaperSceneEntityInfoServiceProvider*.class")
    exclude("ru/arc/paper/schematics/**")
    exclude("org/bukkit/**", "io/papermc/**", "net/kyori/adventure/**", "org/slf4j/**")
}

plugwright {
    minecraftVersion.set("26.3")
    runDir.set(layout.buildDirectory.dir("plugwright"))
    testsDir.set(layout.buildDirectory.dir("paper-client/e2e"))
    downloadNode.set(true)
    nodeVersion.set("22.14.0")
    acceptEula.set(true)
    jvmArgs.set(listOf("-Xms512M", "-Xmx2G", "-XX:ActiveProcessorCount=2"))
    writeFiles {
        for (plugin in listOf("ArcCore", "PacketEvents")) {
            file("plugins/$plugin.jar", rootProject.file("build/paper-e2e/$plugin.jar"))
        }
        val fixtures = projectDir.resolve("src/test/e2e/fixtures")
        file("server.properties", fixtures.resolve("server.properties"))
        file("plugins/ArcCivs/config.yml", fixtures.resolve("config.yml"))
        file("plugins/ArcCivs/schematics/civs/minecolonies/nordic/fundamentals/townhall1.schem",
            fixtures.resolve("townhall1.schem"))
    }
}

tasks.named<me.drownek.plugwright.PlugwrightTestTask>("plugwrightTest") {
    serverJarPath.set(rootProject.file("build/paper-e2e/paper.jar").absolutePath)
}
tasks.assemble { dependsOn(tasks.shadowJar) }
