plugins {
    id("xaeronav.common")
    id("dev.architectury.loom") version "1.17.493"
}

stonecutter.properties.tags(stonecutter.current.version, "neoforge")
fun dep(key: String) = stonecutter.properties.get("deps.$key")
val minecraftVersion = dep("minecraft")
val mixinCompatibilityLevel = mixinCompatibilityLevelFor(minecraftVersion)
val packFormat = packFormatFor(minecraftVersion)
val xaeroModules = xaeroModuleCoordinates(
    "neoforge", minecraftVersion, dep("xaerolib"), dep("xaero_worldmap"), dep("xaero_minimap"))
val xaeroRuntimeMods = createXaeroRuntimeModsConfiguration()

repositories { maven("https://maven.neoforged.net/releases") }

loom {
    silentMojangMappingsLicense()
}

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")
    mappings(loom.officialMojangMappings())
    "neoForge"("net.neoforged:neoforge:${dep("neoforge")}")
    compileOnly("io.github.llamalad7:mixinextras-common:${dep("mixinextras")}")
    xaeroModules.forEach { compileOnly(it) }
    if (withXaeroProperty()) xaeroModules.forEach { xaeroRuntimeMods(it) }
}

tasks.register<Copy>("installXaeroMods") {
    from(xaeroRuntimeMods)
    into(layout.projectDirectory.dir("run/mods"))
}
tasks.named("runClient") { dependsOn("installXaeroMods") }

tasks.register<Copy>("stageRuntimeTestMods") {
    from(xaeroRuntimeMods)
    from(tasks.named("remapJar"))
    into(rootProject.layout.buildDirectory.dir("runtime-test/${stonecutter.current.project}/mods"))
}

tasks.named<ProcessResources>("processResources").configure {
    val replaceProperties = commonNodeResourceProperties(
        minecraftVersion, dep("xaero_worldmap_min"), dep("xaero_minimap_min"), mixinCompatibilityLevel, packFormat) + mapOf(
        "icon_key" to "logoFile",
        "required_dependency" to "mandatory=true",
        "optional_dependency" to "mandatory=false",
        "neoforge_loader_version_range" to dep("neoforge_loader_range"),
        "neoforge_version_range" to dep("neoforge_range"),
    )
    inputs.properties(replaceProperties)
    exclude("fabric.mod.json", "xaeronav.accesswidener", "META-INF/mods.toml", "META-INF/accesstransformer.cfg")
    filesMatching(listOf("META-INF/neoforge.mods.toml", "xaeronav-xaero.mixins.json", "pack.mcmeta")) {
        expand(replaceProperties)
    }
    rename("neoforge.mods.toml", "mods.toml")
}
