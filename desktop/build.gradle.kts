import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.1.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
    id("org.jetbrains.compose") version "1.8.2"
}

/** The phone app's version: both are built from the same developing code. */
val appVersion = Regex("versionName\\s*=\\s*\"([^\"]+)\"").find(file("../app/build.gradle.kts").readText())!!.groupValues[1]
version = appVersion

/**
 * The phone's own developing files, taken as they are from the Android app. None of them may use Android beyond the few
 * classes in src/main/kotlin/stub; the build fails if one starts to.
 */
val engine = listOf(
    "AutoExposure", "AutoWb", "Bases", "Calibration", "CamDecode", "CameraModes", "ChromaDenoise", "ComputerDevelop", "ComputerJob", "Creative",
    "DevelopStep", "Developer", "EdgeEffects", "Emulsion", "FilmBorder", "FilmHues", "FilmResponse", "FreqMerge", "HighlightGuard", "HighlightRebuild",
    "Look", "LookFolders", "LookMatch", "LookTypes", "LumaDenoise", "Lut", "LutFiles", "NegLog", "NightStack", "PhotoWb", "PreviewGrain", "RawDeveloper",
    "Recipe", "SensorColor", "Sharpen", "StockPhysics", "Stocks", "WorkFolder")
val engineDir = layout.buildDirectory.dir("engine")
val copyEngine = tasks.register<Sync>("copyEngine") {
    from("../app/src/main/java/dev/spektracam") { engine.forEach { include("$it.kt") } }
    into(engineDir)
}
val versionFile = tasks.register("versionFile") {
    val out = layout.buildDirectory.dir("version"); outputs.dir(out); inputs.property("v", appVersion)
    doLast { out.get().file("version.txt").asFile.apply { parentFile.mkdirs(); writeText(appVersion) } }
}

kotlin {
    jvmToolchain(21)
    sourceSets.main { kotlin.srcDir(copyEngine) }
}
sourceSets.main { resources.srcDir(versionFile) }
tasks.processResources {
    from("../app/src/main/assets") { include("film/**") }
    from("../app/src/main/assets/SPEKTRAFILM_LICENSE.txt")
    from("../app/src/main/res/font") { include("barlow_*.ttf"); into("font") }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    testImplementation(kotlin("test"))
}
tasks.test { maxHeapSize = "2g" }

compose.desktop.application {
    mainClass = "dev.spektracam.desktop.MainKt"
    jvmArgs("-Xmx2g")
    nativeDistributions {
        targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
        packageName = "Safelight"
        // Installers want three plain numbers, the first above 0.
        packageVersion = appVersion
        description = "Develops Safelight photos on a computer"
        vendor = "Safelight"
        windows { menu = true; shortcut = true; upgradeUuid = "5f1b7f0e-3f0b-4a51-9a53-6c3c0d3a8e21"; iconFile.set(file("icons/icon.ico")) }
        macOS { bundleID = "dev.spektracam.desktop"; iconFile.set(file("icons/icon.icns")) }
        linux { iconFile.set(file("icons/icon.png")); packageName = "safelight" }
    }
}
