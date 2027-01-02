package dev.spektracam.desktop

import androidx.compose.ui.graphics.toPainter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.io.File
import javax.imageio.ImageIO

fun version(): String = Model::class.java.getResource("/version.txt")!!.readText().trim()

private fun home(): File {
    val user = File(System.getProperty("user.home")); val os = System.getProperty("os.name").lowercase()
    return when {
        "win" in os && "darwin" !in os -> File(System.getenv("APPDATA") ?: user.path, "Safelight")
        "mac" in os -> File(user, "Library/Application Support/Safelight")
        else -> File(System.getenv("XDG_CONFIG_HOME")?.let { File(it) } ?: File(user, ".config"), "safelight")
    }
}

/** `--once <folder>`: develops everything that waits in the folder, without a window, and ends. */
private fun once(folder: File) {
    val s = Station(folder, "once", { Model::class.java.getResourceAsStream("/$it") ?: error("$it is missing") })
    check(s.ready()) { "can't use $folder" }
    s.onFinished = { println("${it.stamp}: ${it.error ?: "developed"}") }
    kotlinx.coroutines.runBlocking { while (s.developNext()) Unit }
}

fun main(args: Array<String>) {
    if (args.size == 2 && args[0] == "--once") return once(File(args[1]))
    val model = Model(home(), version()).also { it.start() }
    val icon = ImageIO.read(Model::class.java.getResource("/icon.png")).toPainter()
    application {
        Window(onCloseRequest = { model.close(); exitApplication() }, title = "Safelight", icon = icon, state = rememberWindowState(width = 1200.dp, height = 790.dp)) {
            window.minimumSize = java.awt.Dimension(720, 480)
            LightTable(model, onFolder = { pickFolder(window, model.folder)?.let { model.choose(it) } })
        }
    }
}

private fun pickFolder(parent: java.awt.Component, now: File?): File? {
    try { javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName()) } catch (e: Exception) {}
    val c = javax.swing.JFileChooser(now).apply { fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY; dialogTitle = "The Safelight folder on your NAS" }
    return if (c.showOpenDialog(parent) == javax.swing.JFileChooser.APPROVE_OPTION) c.selectedFile else null
}
