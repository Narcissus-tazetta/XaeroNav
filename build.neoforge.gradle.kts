plugins {
    id("xaeronav.common")
    id("net.neoforged.moddev") version "2.0.148"
}

stonecutter.properties.tags(stonecutter.current.version, "neoforge")

fun dep(key: String) = stonecutter.properties.get("deps.$key")

val minecraftVersion = dep("minecraft")

// xaeronav.common.gradle.ktsのtoolchain分岐と同じ境界線
val mixinCompatibilityLevel = mixinCompatibilityLevelFor(minecraftVersion)
val packFormat = packFormatFor(minecraftVersion)

// MC版の異なるXaero jarを同じmodsへ混在させない。1.21.1だけは最初のノードとして使ってきたrun/直下
// （ワールド・設定・Xaeroの地図データがある）をそのまま使う
val runDir = rootProject.layout.projectDirectory.dir(
    if (stonecutter.current.project == "1.21.1-neoforge") "run" else "run/${stonecutter.current.project}")

// 開発クライアントにだけ載せる計測道具（devmod/）。別のMODとして読み込むので配布jar（mainの出力）には入らない。
// Stonecutterに書き換えられないようsrc/の外に置き、書いてある版（1.21.1）のノードでだけ組む
val devSourceSet = if (stonecutter.current.project == "1.21.1-neoforge") {
    sourceSets.create("dev") {
        java.setSrcDirs(listOf(rootProject.file("devmod/java")))
        resources.setSrcDirs(listOf(rootProject.file("devmod/resources")))
        compileClasspath += sourceSets["main"].output
        runtimeClasspath += sourceSets["main"].output
    }
} else {
    null
}

// `-Pwith_aeronautics=true`でCreate Aeronautics（とSable・Create）を開発実行へ載せる（devmodのAeronauticsCheck）。
// Sable 2.0.6はNeoForge 21.1.247以上を要るので、そのときだけ開発実行のNeoForgeを上げる。配布jarの下限は変えない
val withAeronautics = stonecutter.current.project == "1.21.1-neoforge" &&
    (findProperty("with_aeronautics") as String?).toBoolean()

repositories {
    // Sable Companion（MIT）だけをここから取る
    exclusiveContent {
        forRepository { maven("https://maven.ryanhcode.dev/releases") { name = "ryanhcode" } }
        filter { includeGroup("dev.ryanhcode.sable-companion") }
    }
}

neoForge {
    version = if (withAeronautics) "21.1.247" else dep("neoforge")

    mods {
        create(modProperty("mod_id")) {
            sourceSet(sourceSets["main"])
        }
        devSourceSet?.let { dev ->
            create("xaeronavdev") {
                sourceSet(dev)
            }
        }
    }
    devSourceSet?.let { addModdingDependenciesTo(it) }

    // 単体テストからMinecraftの素の値型（BlockPos・Vec3・Mth）を使えるようにする。
    // これが無いとtestCompileClasspathにMinecraftが載らず、経路探索コアのテストは
    // 1行も書けない（既存テストがHeuristic等のMinecraft非依存クラスに限られていたのはこのため）。
    // なお、ここで載るのはクラスパスだけで、Blocks/BuiltInRegistriesに触るにはBootstrapが要る。
    // テストはレジストリを起動しなくても動く範囲に留めること。
    addModdingDependenciesTo(sourceSets["test"])

    // クライアント専用MOD（@Mod(dist = Dist.CLIENT)）なので、専用サーバーの実行設定は用意しない
    runs {
        create("client") {
            client()
            gameDirectory = runDir
            // `-Pxaeronav.quickPlay=<ワールド名>`でタイトル画面を飛ばして既存のワールドへ入る（手元の確認用）
            providers.gradleProperty("xaeronav.quickPlay").orNull?.let { programArguments.addAll("--quickPlaySingleplayer", it) }
            // `-Pxaeronav.quickPlayServer=<host:port>`で手元のサーバーへ直接つなぐ
            providers.gradleProperty("xaeronav.quickPlayServer").orNull?.let { programArguments.addAll("--quickPlayMultiplayer", it) }
            providers.gradleProperty("xaeronav.mtrOrigin").orNull?.let { systemProperty("xaeronav.mtrOrigin", it) }
            // `-Pxaeronav.autopilot=dx,dz`で経路をなぞって歩かせる（devmodのAutopilot、計測用）
            providers.gradleProperty("xaeronav.autopilot").orNull?.let { systemProperty("xaeronav.autopilot", it) }
            providers.gradleProperty("xaeronav.autopilotMinutes").orNull?.let { systemProperty("xaeronav.autopilotMinutes", it) }
            // `-Pxaeronav.hopCheck=<名前>`で地上⇄ネザーの目的地の持ち越しを通しで確かめる（devmodのHopCheck）
            providers.gradleProperty("xaeronav.hopCheck").orNull?.let { systemProperty("xaeronav.hopCheck", it) }
            // `-Pxaeronav.chatCheck=<名前>`でチャットの座標リンクを通しで確かめる（devmodのChatCheck）
            providers.gradleProperty("xaeronav.chatCheck").orNull?.let { systemProperty("xaeronav.chatCheck", it) }
            // `-Pxaeronav.netherHintCheck=<名前>`でHUDのネザー換算距離の行を場面ごとに撮る（devmodのNetherHintCheck）
            providers.gradleProperty("xaeronav.netherHintCheck").orNull?.let { systemProperty("xaeronav.netherHintCheck", it) }
            // `-Pxaeronav.dioramaCheck=<名前> -Pwith_diorama=true`でDiorama連携を通しで確かめる（devmodのDioramaCheck）
            providers.gradleProperty("xaeronav.dioramaCheck").orNull?.let { systemProperty("xaeronav.dioramaCheck", it) }
            // `-Pxaeronav.escalatorCheck=<名前> -Pwith_mtr=true`でMTRのエスカレーターの速さと判定を測る（devmodのEscalatorCheck）
            providers.gradleProperty("xaeronav.escalatorCheck").orNull?.let { systemProperty("xaeronav.escalatorCheck", it) }
            // `-Pxaeronav.mtrDirectionsCheck=<名前> -Pwith_mtr=true`でMTRに試験の路線を登録し、乗り換え案内を引けるか測る（devmodのMtrDirectionsCheck）
            providers.gradleProperty("xaeronav.mtrDirectionsCheck").orNull?.let { systemProperty("xaeronav.mtrDirectionsCheck", it) }
            // `-Pxaeronav.crnDirectionsCheck=<名前> -Pwith_create=true`でCreateの試験路線を組み、CRNの経路検索を引けるか測る（devmodのCrnDirectionsCheck）
            providers.gradleProperty("xaeronav.crnDirectionsCheck").orNull?.let { systemProperty("xaeronav.crnDirectionsCheck", it) }
            // `-Pxaeronav.aeronauticsCheck=<名前> -Pwith_aeronautics=true`でSableの車と浮いた台を組み、乗ったときの値を測る（devmodのAeronauticsCheck）
            providers.gradleProperty("xaeronav.aeronauticsCheck").orNull?.let { systemProperty("xaeronav.aeronauticsCheck", it) }
            // `-Pxaeronav.configShot=<名前>`で設定画面を開いてスクリーンショットを撮る（devmodのConfigShot）
            providers.gradleProperty("xaeronav.configShot").orNull?.let { systemProperty("xaeronav.configShot", it) }
            // 既定のINFOだと生成されるlog4j設定のRootがINFOになり、配布版のNeoForgeなら debug.log に出る
            // XaeroNavのDEBUGが開発クライアントではどこにも出ない。latest.logはINFOのままなので配布版と同じ出方になる
            logLevel = org.slf4j.event.Level.DEBUG
            // 既定のヒープは実機のメモリの1/4で、開発機では6GBになる。ランチャー既定の2GBで起きることは
            // `-Pxaeronav.clientHeap=2G` で上限を絞らないと再現しない
            providers.gradleProperty("xaeronav.clientHeap").orNull?.let { jvmArgument("-Xmx$it") }
            // 公式ランチャーはG1の調整フラグを付けて起動するので、GCが絡む重さはそれを渡さないと本番と同じ条件で測れない
            providers.gradleProperty("xaeronav.clientJvmArgs").orNull?.split(" ")?.filter { it.isNotBlank() }
                ?.forEach { jvmArgument(it) }
            providers.gradleProperty("xaeronav.jfr").orNull?.let {
                jvmArgument("-XX:StartFlightRecording=settings=$it,filename=${rootProject.projectDir}/run/xaeronav.jfr,dumponexit=true")
            }

            // ModDevGradleが生成するIDE実行構成はモジュール束縛を持たない。単一ローダーなら
            // 「プロジェクト全体のクラスパス」＝そのローダーぶんだけで済むが、Stonecutterで
            // fabricノードが並ぶとIntelliJが全モジュールのクラスパスを渡し、NeoForgeとFabricの
            // Minecraftが同居してFMLが起動前に落ちる（Found multiple copies of MinecraftServer.class）。
            // IDEからはneoforgeノードの runClient タスクで起動する。
            disableIdeRun()
        }
    }
}

// artifactIdは "-forge-" ではなく "-neoforge-"。chocolateminecraft.comのmavenには両方存在し、
// "-forge-"版はNeoForge実行時に「Forge用/古いNeoForge用のため読み込めません」で無視される。
val xaeroModules = xaeroModuleCoordinates(
    "neoforge", minecraftVersion, dep("xaerolib"), dep("xaero_worldmap"), dep("xaero_minimap"))

// Xaeroを開発実行（runClient）へ載せるか。`./gradlew runClient -Pwith_xaero=false` で外せる。
// このMODはXaero未導入でもワールド内描画だけで動く設計なので、その前提を実際に確かめる手段を残す
// （xaeronav-xaero.mixins.jsonはrequired=falseなので、Xaeroが無ければ地図連携だけが黙って無効になる）。
val withXaero = withXaeroProperty()

// XaeroはMODとして読み込ませる必要があるので、実行時クラスパスではなくrun/modsへ置く。
// additionalRuntimeClasspathに載せるとクラスパスには現れるがFMLがMODとして検出せず、
// Xaeroのクラスだけが「Minecraftのクラスを解決できないレイヤー」に置かれる。すると
// ModList上は未導入なのにClass.forNameは成功するという食い違いが生まれ、触った瞬間に
// NoClassDefFoundErrorでゲームごと落ちる。
val xaeroRuntimeMods: Configuration = createXaeroRuntimeModsConfiguration()

dependencies {
    annotationProcessor("org.spongepowered:mixin:0.8.7:processor")

    // Xaeroはmods.toml上optionalな連携先。コンパイルにだけ必要で、配布物にも実行時依存にも含めない。
    // implementationにするとruntimeClasspathへ載り、「Xaeroが無くても動く」が一度も検証されないまま
    // 開発が進んでしまう。
    xaeroModules.forEach { compileOnly(it) }
    if (withXaero) {
        xaeroModules.forEach { xaeroRuntimeMods(it) }
    }
    dioramaCoordinate("neoforge", minecraftVersion)?.let { diorama ->
        compileOnly(diorama)
        devSourceSet?.let { add(it.compileOnlyConfigurationName, diorama) }
        if (withDioramaProperty()) {
            xaeroRuntimeMods(diorama)
        }
    }
    // `-Pwith_mtr=true`でMTRを開発実行へ載せる（エスカレーターの計測用、devmodのEscalatorCheck）。連携はIDとブロックの状態の
    // 名前だけで行うので、本体のコンパイルには要らない
    val mtr = "maven.modrinth:minecraft-transit-railway:NEOFORGE-4.1.0-beta.2+1.21.1"
    // devmodのMtrDirectionsCheckだけがMTRのクラス（データ登録・中継パケット）を直接呼ぶ
    devSourceSet?.let { add(it.compileOnlyConfigurationName, mtr) }
    if (minecraftVersion == "1.21.1" && (findProperty("with_mtr") as String?).toBoolean()) {
        xaeroRuntimeMods(mtr)
    }
    // `-Pwith_create=true`でCreate＋CRN（Create Railways Navigator）を開発実行へ載せる。devmodのCrnDirectionsCheckだけが
    // Createのクラス（線路・駅・列車の組み立て）を直接呼ぶ。CRNへの問い合わせはリフレクションで行う
    val createMods = listOf(
        "maven.modrinth:create:6.0.10+mc1.21.1",
        "maven.modrinth:create-railways-navigator:1.21.1-beta-0.10.0-C6",
        // 版番号はFabric版と同じ文字列なので、NeoForge版をバージョンIDで指す
        "maven.modrinth:dragonlib:x376YU9w",
    )
    devSourceSet?.let { dev ->
        add(dev.compileOnlyConfigurationName, createMods[0])
        // Createの型の親（Registrate・Ponder・Catnip）はCreateのjarの中（jar-in-jar）にしか無く、コンパイルには取り出して渡す
        val createJar = configurations.detachedConfiguration(dependencies.create(createMods[0])).apply { isTransitive = false }
        val extractCreateLibs = tasks.register<Copy>("extractCreateLibs") {
            from({ zipTree(createJar.singleFile) }) {
                include("META-INF/jarjar/*.jar")
                eachFile { path = name }
            }
            into(layout.buildDirectory.dir("create-libs"))
            includeEmptyDirs = false
        }
        add(dev.compileOnlyConfigurationName,
            fileTree(layout.buildDirectory.dir("create-libs")) { include("*.jar") }.builtBy(extractCreateLibs))
    }
    if (minecraftVersion == "1.21.1" && (findProperty("with_create") as String?).toBoolean()) {
        createMods.forEach { xaeroRuntimeMods(it) }
    }
    // Sableの乗り物の検出はCompanion（MIT）のAPIだけで行う。Companionの実体はSableのjarに同梱されていて、
    // Sableが無い環境ではクラスに触れない（SablePresence）ので、配布jarにも実行時依存にも含めない
    if (stonecutter.current.project == "1.21.1-neoforge") {
        val companion = "dev.ryanhcode.sable-companion:sable-companion-common-1.21.1:1.6.0"
        compileOnly(companion)
        devSourceSet?.let { add(it.compileOnlyConfigurationName, companion) }
    }
    if (withAeronautics) {
        xaeroRuntimeMods(createMods[0])
        xaeroRuntimeMods("maven.modrinth:sable:fg9dTRz9")
        xaeroRuntimeMods("maven.modrinth:create-aeronautics:demX2roU")
    }
}

// Syncではなくコピーにして、手で入れた他のMODを消さない。バージョンを上げたときに古いjarが
// 残るが、mods以下を消して入れ直せば済む。
val installXaeroMods = tasks.register<Copy>("installXaeroMods") {
    from(xaeroRuntimeMods)
    into(runDir.dir("mods"))
}

tasks.matching { it.name == "runClient" }.configureEach {
    dependsOn(installXaeroMods, "prepareClientRun")
}

if (stonecutter.current.project == "26.3-neoforge") {
    val root = rootProject.layout.projectDirectory.dir("neoforge-26.3")
    val main = sourceSets["main"]
    main.java.srcDir(root.dir("java"))
    main.java.exclude("**/GuiMapMixin.java", "**/GuiMapKeyMixin.java", "**/GuiMapRightClickMixin.java")

    // FMLがMOD本体より先にServiceLoaderで読むため、processorだけ独立したLIBRARYにする。
    val processor = sourceSets.create("guiMapProcessor") {
        java.setSrcDirs(listOf(root.dir("processor/java")))
        resources.setSrcDirs(listOf(root.dir("processor/resources")))
        compileClasspath = main.compileClasspath
    }
    val library = tasks.register<Jar>("guiMapProcessorJar") {
        from(processor.output)
        archiveFileName.set("xaeronav-guimap.jar")
        destinationDirectory.set(layout.buildDirectory.dir("processor"))
        manifest.attributes("FMLModType" to "LIBRARY", "Automatic-Module-Name" to "net.prason.xaeronav.guimap")
    }
    dependencies.add("jarJar", files(library))
    installXaeroMods.configure { from(library) }
}

// CIの起動スモークテスト（mc-runtime-test）へ渡す一式。配布jarとXaeroを1箇所へ集める
val stageRuntimeTestMods = tasks.register<Copy>("stageRuntimeTestMods") {
    from(xaeroRuntimeMods)
    from(tasks.named("jar"))
    into(rootProject.layout.buildDirectory.dir("runtime-test/${stonecutter.current.project}/mods"))
}

tasks.named<ProcessResources>("processResources").configure {
    val replaceProperties = commonNodeResourceProperties(
        minecraftVersion, dep("xaero_worldmap_min"), dep("xaero_minimap_min"), mixinCompatibilityLevel, packFormat) + mapOf(
        "icon_key" to if (stonecutter.eval(minecraftVersion, ">=26.3")) "iconFile" else "logoFile",
        "required_dependency" to "type=\"required\"",
        "optional_dependency" to "type=\"optional\"",
        "neoforge_loader_version_range" to dep("neoforge_loader_range"),
        "neoforge_version_range" to dep("neoforge_range"),
    ) + if (packFormat >= 65) {
        // NeoForgeもForgeと同じく、MODのpack.mcmetaをデータパックとしても検証する（packFormatFields参照）
        mapOf("pack_format_fields" to packFormatFields(packFormat, dataPackFormatFor(minecraftVersion)))
    } else {
        emptyMap()
    }

    inputs.properties(replaceProperties)

    // Fabric/Forge側のMOD定義はNeoForgeのjarには要らない
    exclude("fabric.mod.json")
    exclude("xaeronav.accesswidener")
    exclude("META-INF/mods.toml")
    // Forge専用のAT（NavRenderTypes.javaのコメント参照）。NeoForgeは元々RenderStateShardの
    // 定数群を開放済みなので不要
    exclude("META-INF/accesstransformer.cfg")

    filesMatching("META-INF/neoforge.mods.toml") {
        expand(replaceProperties)
    }
    // NeoForge 20.4のFMLはMOD定義をMETA-INF/mods.tomlからしか読まない（neoforge.mods.tomlは20.5から）。
    // 名前が違うとXaeroNavが丸ごと読み込まれない。
    // renameはGradleの入力に数えられないので、明示しないとUP-TO-DATE扱いで古い出力が残る
    if (stonecutter.eval(minecraftVersion, "<1.20.5")) {
        rename("neoforge.mods.toml", "mods.toml")
        inputs.property("modsTomlName", "mods.toml")
    }
    filesMatching("xaeronav-xaero.mixins.json") {
        expand(replaceProperties)
    }
    filesMatching("pack.mcmeta") {
        expand(replaceProperties)
    }
}

tasks.named("createMinecraftArtifacts") {
    dependsOn(tasks.named("stonecutterGenerate"))
}
