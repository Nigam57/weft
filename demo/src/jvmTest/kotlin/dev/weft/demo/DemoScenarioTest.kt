package dev.weft.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.use
import androidx.room3.Room
import dev.weft.demo.ui.BoardApp
import dev.weft.engine.SyncStatus
import dev.weft.server.OpLog
import dev.weft.server.ServerConfig
import dev.weft.server.startWeftServer
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.metadata.IIOMetadataNode
import javax.imageio.stream.FileImageOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat

/**
 * The README's demo, as an executable test: two Room-backed clients and one in-memory "browser"
 * client talk to a real server, edit the same card while offline, reconnect, and converge.
 *
 * It also renders the real UI of the two Room clients side by side, off screen, and writes the
 * frames as PNGs and an animated GIF. Set `WEFT_RECORD_DEMO=1` to write them into `docs/assets`;
 * otherwise they go to the build directory.
 */
class DemoScenarioTest {
    private val width = 1680
    private val height = 860

    @Test
    fun offlineConflictingEditsConvergeOnReconnect(): Unit = runBlocking {
        val output = (if (System.getenv("WEFT_RECORD_DEMO") == "1") File(System.getProperty("weft.demo.assets")) else File("build/demo-recording")).apply { mkdirs() }
        val log = OpLog(":memory:")
        val server = startWeftServer(log, ServerConfig(setOf("dev-token")), port = 0, host = "127.0.0.1")
        val settings = ServerSettings("http://127.0.0.1:" + server.engine.resolvedConnectors().first().port)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val databases = List(2) { Room.inMemoryDatabaseBuilder<BoardDatabase>().buildBoardDatabase() }
        val phone = roomClient("Android (Room)", databases[0], settings)
        val laptop = roomClient("Desktop (Room)", databases[1], settings)
        val browser = DemoClient.inMemory("Browser (in-memory store)", settings)
        val clients = listOf(phone, laptop, browser)
        val caption = mutableStateOf("")
        val frames = ArrayList<BufferedImage>()

        suspend fun eventually(what: String, check: suspend () -> Boolean) {
            try { withTimeout(30_000) { while (!check()) delay(40) } } catch (e: Exception) { throw AssertionError("Timed out waiting for: $what", e) }
        }
        suspend fun synced() = eventually("all clients are fully synced") {
            clients.all { it.engine.state.value.isFullySynced && it.cursor() == log.head.value }
        }

        try {
            ImageComposeScene(width, height, Density(1f)) {
                Column(Modifier.fillMaxSize().background(Color(0xFF1F2128))) {
                    Text(caption.value, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f)) { BoardApp(phone, dark = false) }
                        Box(Modifier.width(4.dp).fillMaxSize().background(Color(0xFF1F2128)))
                        Box(Modifier.weight(1f)) { BoardApp(laptop, dark = false) }
                    }
                }
            }.use { scene ->
                var clock = 0L
                suspend fun frame(text: String, name: String) {
                    caption.value = text
                    // Give Room's flows and Compose a moment to deliver, then render until the picture is stable.
                    var previous: ByteArray? = null
                    repeat(40) { attempt ->
                        delay(60)
                        // Half a second of animation time per render, so switches and checkboxes finish moving.
                        clock += 500_000_000L
                        val png = scene.render(clock).encodeToData(EncodedImageFormat.PNG)!!.bytes
                        if (attempt >= 4 && previous != null && png.contentEquals(previous)) {
                            File(output, "$name.png").writeBytes(png)
                            frames += ImageIO.read(ByteArrayInputStream(png))
                            return
                        }
                        previous = png
                    }
                    File(output, "$name.png").writeBytes(previous!!)
                    frames += ImageIO.read(ByteArrayInputStream(previous))
                }

                clients.forEach { it.start(scope) }
                synced()
                eventually("the starter board is visible") { laptop.repository.cards.first().size == 3 }
                frame("1. Two devices, one board. Both are online and in sync.", "demo-1-online")

                clients.forEach { it.connectivity.setOnline(false) }
                eventually("everyone is offline") { clients.all { it.engine.state.value.status == SyncStatus.Offline } }
                frame("2. Both devices go offline.", "demo-2-offline")

                val card = "card-welcome"
                phone.repository.renameCard(card, "Ship the release notes (edited on Android)")
                phone.repository.vote(card, 2)
                phone.repository.toggleLabel(card, "urgent")
                phone.repository.moveCard(card, "list-doing", 0)
                phone.repository.setNotes(card, "Notes are collaborative text. Android added this.")
                delay(30)
                laptop.repository.renameCard(card, "Ship the release notes (edited on Desktop)")
                laptop.repository.vote(card, 3)
                laptop.repository.toggleLabel(card, "bug")
                laptop.repository.toggleAssignee(card, "Grace")
                laptop.repository.setNotes(card, "Desktop added this. Notes are collaborative text.")
                laptop.repository.addCard("list-todo", "Written offline on Desktop")
                delay(30)
                browser.repository.vote(card, 1)
                browser.repository.setDone("card-offline", true)
                eventually("edits are queued") { phone.engine.state.value.pending > 0 && laptop.engine.state.value.pending > 0 }
                frame("3. Each edits the same card offline: title, notes, votes, labels, position.", "demo-3-conflict")

                clients.forEach { it.connectivity.setOnline(true) }
                synced()
                eventually("the boards agree") { clients.map { it.repository.cards.first() }.toSet().size == 1 }
                frame("4. Back online: the edits merge and every device shows the same board.", "demo-4-converged")

                val merged = phone.repository.cards.first().single { it.id == card }
                assertEquals("Ship the release notes (edited on Desktop)", merged.title, "the later title wins")
                assertEquals(6L, merged.votes, "2 + 3 + 1: every vote counts")
                assertEquals(listOf("bug", "feature", "urgent"), merged.labels, "labels from both devices are kept")
                assertEquals(listOf("Grace"), merged.assignees)
                assertEquals("Desktop added this. Notes are collaborative text. Android added this.", merged.notes, "both edits to the notes are kept")
                assertEquals("list-doing", merged.listId, "the move made on Android survives the rename made on Desktop")
                val boards = clients.map { it.repository.cards.first() }
                assertEquals(boards[0], boards[1], "Android and Desktop agree")
                assertEquals(boards[0], boards[2], "the browser client agrees too")
                assertEquals(true, boards[0].single { it.id == "card-offline" }.done)
                assertEquals(1, boards[0].count { it.title == "Written offline on Desktop" })
            }

            // One more picture with the inspectors open, to show the op log and the merge decisions.
            ImageComposeScene(width, height, Density(1f)) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) { BoardApp(phone, dark = false, inspectorInitiallyOpen = true) }
                    Box(Modifier.width(4.dp).fillMaxSize().background(Color(0xFF1F2128)))
                    Box(Modifier.weight(1f)) { BoardApp(laptop, dark = true) }
                }
            }.use { scene ->
                var png = ByteArray(0)
                repeat(12) { i -> delay(80); png = scene.render(i * 500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes }
                File(output, "demo-5-inspector.png").writeBytes(png)
            }

            writeGif(File(output, "demo.gif"), frames, delayHundredths = 280)
            println("Demo frames written to ${output.absolutePath}")
        } finally {
            scope.cancel()
            databases.forEach { it.close() }
            server.stop(50, 200)
            log.close()
        }
    }

    private fun writeGif(file: File, frames: List<BufferedImage>, delayHundredths: Int) {
        val writer = ImageIO.getImageWritersBySuffix("gif").next()
        file.delete()
        FileImageOutputStream(file).use { stream ->
            writer.output = stream
            writer.prepareWriteSequence(null)
            for (frame in frames) {
                // Halve the size: plenty for a README and a quarter of the bytes.
                val small = BufferedImage(frame.width / 2, frame.height / 2, BufferedImage.TYPE_INT_RGB)
                small.createGraphics().apply {
                    setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    drawImage(frame, 0, 0, small.width, small.height, null)
                    dispose()
                }
                val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(small), null)
                val root = metadata.getAsTree(metadata.nativeMetadataFormatName) as IIOMetadataNode
                fun child(name: String): IIOMetadataNode {
                    for (i in 0 until root.length) if (root.item(i).nodeName == name) return root.item(i) as IIOMetadataNode
                    return IIOMetadataNode(name).also { root.appendChild(it) }
                }
                child("GraphicControlExtension").apply {
                    setAttribute("disposalMethod", "none")
                    setAttribute("userInputFlag", "FALSE")
                    setAttribute("transparentColorFlag", "FALSE")
                    setAttribute("delayTime", delayHundredths.toString())
                    setAttribute("transparentColorIndex", "0")
                }
                val loop = IIOMetadataNode("ApplicationExtension").apply {
                    setAttribute("applicationID", "NETSCAPE")
                    setAttribute("authenticationCode", "2.0")
                    userObject = byteArrayOf(1, 0, 0)
                }
                child("ApplicationExtensions").appendChild(loop)
                metadata.setFromTree(metadata.nativeMetadataFormatName, root)
                writer.writeToSequence(IIOImage(small, null, metadata), null)
            }
            writer.endWriteSequence()
        }
    }
}
