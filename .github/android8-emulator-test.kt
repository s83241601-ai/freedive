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
            service.reads.submit<String> {
                val id = service.tree.activeWindowId()
                val snap = service.tree.snapshot()?.let { "${it.packageName}#${it.windowId}(${it.targets.size})" } ?: "null"
                "activeId=$id snap=$snap"
            }.get(8, TimeUnit.SECONDS)
        } catch (error: Exception) {
            "read error $error"
        }
        val focus = try {
            device.executeShellCommand("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'").trim().replace("\n", " / ")
        } catch (error: Exception) {
            "focus error $error"
        }
        val windows = try {
            service.withWindows { list ->
                list.joinToString(" ; ") { window ->
                    val pkg = try {
                        window.root?.packageName
                    } catch (_: RuntimeException) {
                        null
                    }
                    "${window.id}:${window.type}:${if (window.isActive) "A" else "-"}:${if (window.isFocused) "F" else "-"}:$pkg"
                }
            }
        } catch (error: Exception) {
            "windows error $error"
        }
        return "$active focus=[$focus] windows=[$windows]"
    }

    private fun openPanel(): Any {
        var reason = ""
        repeat(6) {
            main {
                check(service.showHandle())
                service.open()
            }
            val end = SystemClock.elapsedRealtime() + 5000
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
                    reason = "runner has no readable app"
                    break
                }
                SystemClock.sleep(50)
            }
            main { service.showHandle() }
            SystemClock.sleep(400)
        }
        error("Control panel did not open: $reason ${state()}")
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

    private fun awaitArtwork(panel: Any, command: String): ScreenArtwork {
        val end = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < end) {
            artwork(panel)?.let { return it }
            SystemClock.sleep(80)
        }
        error("No mark for '$command' (status: ${panelStatus(panel)}) ${state()}")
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
                service.reads.submit<ControlScreen?> { service.tree.snapshot() }.get(8, TimeUnit.SECONDS)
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
        for ((command, name) in listOf(
            "Circle $label" to "mark-circle", "Box $label" to "mark-box", "Arrow to $label" to "mark-arrow"
        )) {
            val panel = openPanel()
            submit(panel, command)
            val layer = awaitArtwork(panel, command)
            // Let the stroke animation finish before rendering the real Android 8 view.
            SystemClock.sleep(1400)
            assertTrue("$command vanished before it stayed up", artwork(panel) === layer)
            val file = File(output, "$name.png")
            val pixels = render(layer, file)
            assertTrue("$command drew almost nothing ($pixels pixels)", pixels > 20)
            // Put the rendered PNG in the test log so CI can publish it without adb pull.
            println("ANDROID8_IMAGE $name $pixels " + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
            main { service.showHandle() }
            val end = SystemClock.elapsedRealtime() + 5000
            while (artwork(panel) != null && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50)
        }
    }
}
