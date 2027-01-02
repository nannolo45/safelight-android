package dev.spektracam.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spektracam.WorkFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

// The phone app's Leica M6 theme.
private val Ink = Color(0xFF151515); private val Card = Color(0xFF1C1C1D); private val Chip = Color(0xFF262627); private val Line = Color(0xFF3A3A3B)
private val Paper = Color(0xFFEDECE8); private val Soft = Color(0xFFB5B4AF); private val Red = Color(0xFFD7262E); private val Green = Color(0xFF7FB58A)
private val Barlow = FontFamily(Font("font/barlow_regular.ttf", FontWeight.Normal), Font("font/barlow_medium.ttf", FontWeight.Medium))
private val R4 = RoundedCornerShape(4.dp)

@Composable private fun T(s: String, size: TextUnit = 15.sp, color: Color = Paper, medium: Boolean = false, modifier: Modifier = Modifier, lines: Int = 1) =
    BasicText(s, modifier, TextStyle(color, size, if (medium) FontWeight.Medium else FontWeight.Normal, fontFamily = Barlow), maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable private fun Button(s: String, modifier: Modifier = Modifier, main: Boolean = false, onClick: () -> Unit) =
    Box(modifier.height(44.dp).clip(R4).background(if (main) Red else Chip).border(1.dp, if (main) Red else Line, R4).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp), Alignment.Center) { T(s, medium = main) }

private fun time(t: Long) = if (t <= 0) "" else SimpleDateFormat("HH:mm").format(Date(t))

@Composable fun LightTable(m: Model, onFolder: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Ink)) {
        val folder = m.folder
        Row(Modifier.fillMaxWidth().padding(24.dp, 16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            T("Safelight", 20.sp, medium = true)
            if (folder != null) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(8.dp, Alignment.End), Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (m.online) Green else Red))
                    T(if (m.online) folder.path else "Can’t reach ${folder.path}", color = Soft)
                }
                Button(if (m.paused) "Resume" else "Pause", Modifier.width(112.dp)) { m.pause(!m.paused) }
                Button("Change folder", onClick = onFolder)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF2E2E2F)))
        if (folder == null) Welcome(onFolder) else Table(m, folder)
    }
}

@Composable private fun Welcome(onFolder: () -> Unit) = Box(Modifier.fillMaxSize(), Alignment.Center) {
    Column(Modifier.width(440.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
        T("Choose the Safelight folder on your NAS", 20.sp, medium = true)
        T("It is the folder you set in Safelight on your phone. Photos that arrive there are developed on this computer and go back to the phone.", color = Soft, lines = 4)
        Button("Choose the folder", main = true, onClick = onFolder)
    }
}

@Composable private fun Table(m: Model, folder: File) = LazyVerticalGrid(GridCells.Adaptive(124.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp, 20.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    val all: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
    val n = m.items.size
    item(span = all) { Heading("To develop", when { !m.online -> "Waiting for the folder"; n == 0 -> "Nothing is waiting"; n == 1 -> "1 photo from your phone"; else -> "$n photos from your phone" }) }
    items(m.items, key = { it.stamp + it.by }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { Tile(it, m.current?.takeIf { c -> c.stamp == it.stamp }, m.paused) }
    item(span = all) {
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Heading("Developed today", if (m.finished.isEmpty()) "Nothing yet" else "${m.finished.size} on this computer") }
            Button("Open the folder") { try { java.awt.Desktop.getDesktop().open(File(folder, WorkFolder.PHOTOS).takeIf { it.isDirectory } ?: folder) } catch (e: Exception) {} }
        }
    }
    items(m.finished, key = { "f${it.at}" }) { Finished(it) }
}

@Composable private fun Heading(a: String, b: String) = Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) { T(a, 18.sp, medium = true); T(b, color = Soft) }

@Composable private fun Tile(i: Station.Item, now: Station.Item?, paused: Boolean) {
    val pic by produceState<ImageBitmap?>(null, i.dir) {
        value = withContext(Dispatchers.IO) { listOf(WorkFolder.QUICK, WorkFolder.JPEG).map { File(i.dir, it) }.firstOrNull { it.exists() }?.let { Pictures.thumb(it, 300) }?.toComposeImageBitmap() } ?: value
    }
    Column(Modifier.clip(R4).background(Card).border(1.dp, if (now != null) Red else Color(0xFF2E2E2F), R4)) {
        Box(Modifier.fillMaxWidth().height(190.dp).background(Chip)) { pic?.let { Image(it, i.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } }
        Box(Modifier.fillMaxWidth().height(4.dp).background(if (now != null) Line else Card)) { if (now != null) Box(Modifier.fillMaxWidth(now.done.coerceIn(0f, 1f)).height(4.dp).background(Red)) }
        Column(Modifier.padding(12.dp, 10.dp), Arrangement.spacedBy(2.dp)) {
            Row { T(i.title, medium = true, modifier = Modifier.weight(1f)); T(time(i.takenAt), color = Soft) }
            T(when {
                now != null -> now.step?.label ?: "Developing"
                i.by != null -> "On ${i.by.substringBeforeLast('-')}"
                i.state == Station.State.COPYING -> "Still copying from the phone"
                i.state == Station.State.UPDATE -> "Needs a newer Safelight here"
                paused -> "Paused"
                i.state == Station.State.NEXT -> "Next"
                else -> "Waiting"
            }, 14.sp, Soft)
        }
    }
}

@Composable private fun Finished(d: Model.Done) {
    val pic = remember(d.at) { d.thumb?.toComposeImageBitmap() }
    Box(Modifier.height(128.dp).clip(R4).background(Chip)) {
        if (pic != null) Image(pic, d.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Column(Modifier.padding(10.dp)) { T("Not developed", 14.sp, medium = true); T(d.error ?: "", 13.sp, Soft, lines = 4) }
    }
}
