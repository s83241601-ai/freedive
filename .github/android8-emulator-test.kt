package dev.freedive

import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

// Dedicated Android 8.0 emulator check: a second app, the real accessibility service and typed mark commands.
class Android8CheckTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val config = Configurator.getInstance()
    private val previous = config.uiAutomationFlags
    private lateinit var service: ControlService
    private fun main(action: () -> Unit) = inst.runOnMainSync(action)

    @Before fun open() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("android8check") == "true")
        config.uiAutomationFlags = previous or UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
        device.pressHome()
        service = device.awaitControl()
        device.waitForIdle()
        main { check(service.showHandle()) }
    }

    @After fun close() {
        if (::service.isInitialized) main { service.hide() }
        config.uiAutomationFlags = previous
    }

    private fun field(target: Any, name: String): Any? {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                return type.getDeclaredField(name).apply { isAccessible = true }.get(target)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        return null
    }

    private fun state(): String {
        val active = try {
            service.reads.submit<String> { "activeId=${service.tree.activeWindowId()}" }.get(8, TimeUnit.SECONDS)
        } catch (error: Exception) {
            "read error $error"
        }
        val windows = try {
            service.withWindows { list ->
                list.joinToString(" ; ") { window ->
                    "${window.id}:${window.type}:${if (window.isActive) "A" else "-"}:${if (window.isFocused) "F" else "-"}"
                }
            }
        } catch (error: Exception) {
            "windows error $error"
        }
        return "$active windows=[$windows]"
    }

    private fun openPanel(notes: StringBuilder): Any {
        var reason = ""
        repeat(4) {
            main {
                check(service.showHandle())
                service.open()
            }
            val end = SystemClock.elapsedRealtime() + 2500
            while (SystemClock.elapsedRealtime() < end) {
                var panel: Any? = null
                var ready = false
                main {
                    panel = field(service, "panel")
                    val root = panel?.let { field(it, "root") as? View }
                    ready = root?.findViewById<EditText>(R.id.screen_text)?.isEnabled == true
                }
                if (ready) {
                    val runner = panel?.let { field(it, "runner") }
                    if (runner != null && field(runner, "origin") != null) return checkNotNull(panel)
                    reason = "panel ready, origin pending"
                    break
                }
                SystemClock.sleep(50)
            }
            val diag = try {
                service.reads.submit<String> {
                    val id = service.tree.activeWindowId()
                    val screen = id?.let { service.tree.initialScreen(it) }
                    "activeId=$id screen=${screen?.packageName}#${screen?.windowId}(${screen?.targets?.size})"
                }.get(3, TimeUnit.SECONDS)
            } catch (error: Exception) {
                "diag error $error"
            }
            val panelNow = panelOrNull()
            val status = if (panelNow != null) panelStatus(panelNow) else ""
            notes.append("open fail: $reason; $diag; status=[$status]; ${state()}; ")
            println("ANDROID8_NOTE ${notes.toString().takeLast(1800)}")
            main { service.showHandle() }
            SystemClock.sleep(400)
        }
        error("Control panel did not open: $notes")
    }

    private fun panelOrNull(): Any? {
        var panel: Any? = null
        main {
            panel = field(service, "panel")
        }
        return panel
    }

    private fun origin(panel: Any): ControlScreen? {
        var screen: ControlScreen? = null
        main {
            val runner = field(panel, "runner")
            screen = runner?.let { field(it, "origin") as? ControlScreen }
        }
        return screen
    }

    private fun freshSnapshot(): ControlScreen? =
        service.reads.submit<ControlScreen?> { service.tree.snapshot() }.get(8, TimeUnit.SECONDS)

    private fun difference(before: ControlScreen, now: ControlScreen): String {
        val out = StringBuilder()
        if (before.packageName != now.packageName) out.append("package ${before.packageName}->${now.packageName}; ")
        if (before.windowId != now.windowId) out.append("window ${before.windowId}->${now.windowId}; ")
        if (before.visionSafe != now.visionSafe) out.append("visionSafe ${before.visionSafe}->${now.visionSafe}; ")
        if (before.needsUser != now.needsUser) out.append("needsUser; ")
        if (before.editorSizes != now.editorSizes) out.append("editorSizes ${before.editorSizes}->${now.editorSizes}; ")
        if (before.targets != now.targets) {
            val old = before.targets.associateBy { it.node }
            val new = now.targets.associateBy { it.node }
            for (key in old.keys + new.keys) {
                val a = old[key]
                val b = new[key]
                if (a == b) continue
                out.append("target ${a?.label ?: b?.label}: ")
                if (a == null || b == null) {
                    out.append("${a != null}->${b != null}; ")
                } else {
                    if (a.label != b.label) out.append("label ${a.label}->${b.label}; ")
                    if (a.left != b.left || a.top != b.top || a.right != b.right || a.bottom != b.bottom) {
                        out.append("bounds ${a.left},${a.top},${a.right},${a.bottom}->${b.left},${b.top},${b.right},${b.bottom}; ")
                    }
                    if (a.available != b.available) out.append("available ${a.available}->${b.available}; ")
                    if (a.editable != b.editable) out.append("editable ${a.editable}->${b.editable}; ")
                    if (a.clickable != b.clickable) out.append("clickable ${a.clickable}->${b.clickable}; ")
                    if (a.checked != b.checked) out.append("checked ${a.checked}->${b.checked}; ")
                    if (a.selected != b.selected) out.append("selected ${a.selected}->${b.selected}; ")
                    if (a.scrollActions != b.scrollActions) out.append("scroll; ")
                    if (a.caption != b.caption) out.append("caption; ")
                    if (a.draggable != b.draggable) out.append("draggable; ")
                }
                if (out.length > 1500) break
            }
        }
        return out.toString().take(1800)
    }

    private fun submit(panel: Any, command: String) {
        main {
            val root = field(panel, "root") as View
            root.findViewById<EditText>(R.id.screen_text).setText(command)
            val button = root.findViewById<View>(R.id.screen_submit)
            check(button != null && button.performClick()) { "Submit unavailable for $command" }
        }
    }

    private fun panelStatus(panel: Any): String {
        var text = ""
        main {
            val root = field(panel, "root") as? View
            text = root?.findViewById<TextView>(R.id.screen_progress)?.text?.toString().orEmpty()
        }
        return text
    }

    private fun artwork(panel: Any): ScreenArtwork? {
        var layer: ScreenArtwork? = null
        main {
            layer = field(panel, "artwork") as? ScreenArtwork
        }
        return layer?.takeIf { it.visibility == View.VISIBLE && it.isAttachedToWindow }
    }

    private fun awaitArtwork(panel: Any, seconds: Long): ScreenArtwork? {
        val end = SystemClock.elapsedRealtime() + seconds * 1000L
        while (SystemClock.elapsedRealtime() < end) {
            artwork(panel)?.let { return it }
            SystemClock.sleep(80)
        }
        return null
    }

    // Render the real GuideInk view to a PNG so the drawn shape can be checked visually.
    private fun render(layer: ScreenArtwork, output: File): Int {
        var changed = 0
        main {
            val ink = layer.getChildAt(0)
            val bitmap = Bitmap.createBitmap(layer.width, layer.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            ink.draw(canvas)
            var count = 0
            for (y in 0 until bitmap.height step 2) for (x in 0 until bitmap.width step 2) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) < 240 || Color.green(pixel) < 240 || Color.blue(pixel) < 240) count++
            }
            changed = count
            output.parentFile?.mkdirs()
            FileOutputStream(output).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        return changed
    }

    // Logcat cuts lines at about 4 KB, so print the PNG as numbered parts of 800 characters.
    private fun printImage(name: String, pixels: Int, file: File) {
        val data = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        println("ANDROID8_IMAGE $name $pixels $data".let { if (it.length < 900) it else "ANDROID8_IMAGE $name $pixels ${data.length}" })
        var index = 0
        var part = 0
        while (index < data.length) {
            val end = minOf(index + 800, data.length)
            println("ANDROID8_PART $name $part ${data.substring(index, end)}")
            index = end
            part++
        }
    }

    private fun targetLabel(screen: ControlScreen): String {
        val stop = Rect(
            service.area.left + service.anchorX, service.area.top + service.anchorY,
            service.area.left + service.anchorX + service.size, service.area.top + service.anchorY + service.size
        ).apply { inset(-service.size, -service.size) }
        val safe = Rect(service.area).apply { inset(service.size / 2, service.size / 2) }
        val counts = screen.targets.groupingBy { it.label.lowercase() }.eachCount()
        val usable = screen.targets.filter { target ->
            target.visibleName && !target.editor && target.label.length in 3..22 &&
                target.label.all { it.isLetterOrDigit() || it == ' ' || it == '&' || it == '-' } &&
                counts[target.label.lowercase()] == 1 &&
                !Rect.intersects(stop, Rect(target.left, target.top, target.right, target.bottom)) &&
                safe.contains(Rect(target.left, target.top, target.right, target.bottom)) &&
                screen.resolve(ControlStep.Point(target.label)) === target
        }
        val label = (usable.firstOrNull { it.label in setOf("Tide", "Reef") } ?: usable.firstOrNull())?.label
        return checkNotNull(label) {
            "No usable label in ${screen.targets.map { it.label }} area=${service.area} safe=$safe usable=${usable.size}"
        }
    }

    @Test fun circleBoxAndArrowDrawOverAnotherAppOnAndroid8() {
        device.executeShellCommand("am start -W -n dev.freedive/.MainActivity")
        var found: ControlScreen? = null
        var lastPackage: String? = null
        for (i in 0 until 20) {
            SystemClock.sleep(500)
            val screen = try {
                freshSnapshot()
            } catch (_: RuntimeException) {
                null
            }
            lastPackage = screen?.packageName
            if (screen?.packageName == "dev.freedive" && screen.targets.isNotEmpty()) {
                found = screen
                break
            }
        }
        val app = checkNotNull(found) { "Test app not readable (last package: $lastPackage) ${state()}" }
        val label = targetLabel(app)
        val output = requireNotNull(context.getExternalFilesDir(null) ?: context.filesDir)
        val notes = StringBuilder()
        for ((command, name) in listOf(
            "Circle $label" to "mark-circle", "Box $label" to "mark-box", "Arrow to $label" to "mark-arrow"
        )) {
            var layer: ScreenArtwork? = null
            var file: File? = null
            var pixels = 0
            var panel: Any? = null
            for (attempt in 1..4) {
                val current = try {
                    openPanel(notes)
                } catch (error: Exception) {
                    notes.append("$command try $attempt open error: ${error.message?.take(200)}; ")
                    println("ANDROID8_NOTE ${notes.toString().takeLast(1800)}")
                    main { service.showHandle() }
                    SystemClock.sleep(500)
                    continue
                }
                panel = current
                submit(current, command)
                val shown = awaitArtwork(current, 7)
                if (shown != null) {
                    // Let the stroke animation finish before rendering the real Android 8 view.
                    SystemClock.sleep(1400)
                    if (artwork(current) === shown) {
                        val out = File(output, "$name.png")
                        val count = render(shown, out)
                        if (count > 20) {
                            layer = shown
                            file = out
                            pixels = count
                            break
                        }
                        notes.append("$command try $attempt drew only $count pixels; ")
                    } else {
                        notes.append("$command try $attempt vanished; ")
                    }
                } else {
                    val status = panelStatus(current)
                    val before = origin(current)
                    val now = try {
                        freshSnapshot()
                    } catch (_: Exception) {
                        null
                    }
                    val cause = if (before != null && now != null && before != now) difference(before, now) else "no diff"
                    notes.append("$command try $attempt: [$status] [$cause] ${state()} ")
                }
                println("ANDROID8_NOTE ${notes.toString().takeLast(1800)}")
                main { service.showHandle() }
                val end = SystemClock.elapsedRealtime() + 3000
                while (artwork(current) != null && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50)
                SystemClock.sleep(300)
            }
            val okLayer = layer
            val okFile = file
            check(okLayer != null && okFile != null) { "No mark for '$command': $notes" }
            // Put the rendered PNG in the test log so CI can publish it without adb pull.
            printImage(name, pixels, okFile)
            main { service.showHandle() }
            val last = panel
            val end = SystemClock.elapsedRealtime() + 3000
            while (last != null && artwork(last) != null && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50)
        }
    }
}
