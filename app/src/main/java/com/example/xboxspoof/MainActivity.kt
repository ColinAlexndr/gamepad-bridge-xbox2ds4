package com.example.xboxspoof

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.FileInputStream
import java.io.FileOutputStream

private val GREEN = Color.parseColor("#2E7D32")
private val RED = Color.parseColor("#C62828")
private val ORANGE = Color.parseColor("#E65100")
private val GREY = Color.parseColor("#455A64")

/**
 * 0.5.0 architecture: the bridge runs in a Shizuku *remote process*
 * (app_process + BridgeMain from this APK, as shell uid 2000) instead of a
 * bound UserService. On Kevin's phone the UserService process never attached
 * (peek=-1, bind timeout) even with Shizuku running and permission granted,
 * while the server itself was alive. Remote processes skip the whole
 * attachUserService handshake and give us stdout/stderr, so failures are
 * visible in the log area below instead of a silent "Connecting…" forever.
 * The old UserService class remains in the APK but is no longer used.
 */
class MainActivity : Activity() {

    private var bridge: IRemoteProcess? = null
    private var bridgeStdin: FileOutputStream? = null
    @Volatile private var bridgeGen = 0

    private var selectedName = ""
    private var bridgeRunning = false
    private var bridgeStarting = false
    private var anchorMode = false
    private var frames = 0L
    private var note = ""
    private var lastMsg = ""
    private var activeDesc = ""
    private val logBuf = StringBuilder()

    private lateinit var banner: TextView
    private lateinit var diagText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var ctrlText: TextView
    private lateinit var pickBtn: Button
    private lateinit var grantBtn: Button
    private lateinit var modeGroup: RadioGroup
    private lateinit var forwardCheck: CheckBox
    private val prefs by lazy { getSharedPreferences("gb", MODE_PRIVATE) }

    private val binderListener = Shizuku.OnBinderReceivedListener { runOnUiThread { render() } }
    private val deadListener = Shizuku.OnBinderDeadListener {
        bridge = null; bridgeRunning = false; bridgeStarting = false
        runOnUiThread { render() }
    }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { render() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        selectedName = prefs.getString("ctrl", "") ?: ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        fun add(v: View, top: Int = 12) {
            root.addView(v, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(top) })
        }
        fun button(t: String, color: Int?, f: () -> Unit) = Button(this).apply {
            text = t
            isAllCaps = false
            setOnClickListener { f() }
            if (color != null) {
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply { setColor(color); cornerRadius = dp(12).toFloat() }
            }
        }

        banner = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        add(banner, 0)

        grantBtn = button("Grant Shizuku permission", null) { askPermission() }
        add(grantBtn)

        add(TextView(this).apply { text = "Pretend to be:"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD }, 20)
        modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(RadioButton(this@MainActivity).apply { text = "Xbox One Controller"; id = 101 })
            addView(RadioButton(this@MainActivity).apply { text = "Dualshock 4 Controller"; id = 102 })
            check(if (prefs.getInt("mode", 0) == 1) 102 else 101)
        }
        add(modeGroup, 4)

        forwardCheck = CheckBox(this).apply {
            text = "Forward controller inputs to the virtual pad"
            isChecked = prefs.getBoolean("fwd", true)
            setOnCheckedChangeListener { _, b -> prefs.edit().putBoolean("fwd", b).apply(); render() }
        }
        add(forwardCheck, 16)
        add(TextView(this).apply {
            textSize = 12f
            text = "Turn this off if your game already works with your own controller once the virtual " +
                "pad exists (for example COD Mobile). Nothing is forwarded, so there is no added delay."
        }, 2)

        pickBtn = button("Choose controller", null) { chooseController() }
        add(pickBtn, 12)
        ctrlText = TextView(this).apply { textSize = 14f }
        add(ctrlText, 6)

        add(button("Start the bridging", GREEN) { startPad() }, 20)
        add(button("Stop", RED) { stopPad() }, 10)

        add(TextView(this).apply {
            textSize = 12f
            text = "How to use:\n" +
                "1. Start Shizuku (Wireless debugging), then tap Grant.\n" +
                "2. Pick Xbox One or Dualshock 4.\n" +
                "3. Forwarding on: choose your controller. Forwarding off: just start the bridge " +
                "and the game reads your controller itself.\n" +
                "4. Tap Start the bridging, then open your game.\n\n" +
                "Shizuku must be started again after every reboot. For best results set this app and " +
                "Shizuku to Unrestricted battery use."
        }, 20)

        diagText = TextView(this).apply { textSize = 11f }
        add(diagText, 16)

        add(button("Run diagnostics (id + logcat)", null) { runDiagnostics() }, 12)
        add(button("Copy log", null) { copyLog() }, 8)
        logText = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = "(log empty — start the bridge or run diagnostics)"
        }
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
            ).apply { topMargin = dp(8) }
            addView(logText)
        }
        root.addView(logScroll)

        setContentView(ScrollView(this).apply { addView(root) })

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addBinderDeadListener(deadListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        render()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeBinderDeadListener(deadListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        super.onDestroy()
    }

    // ---------------------------------------------------------- Shizuku core

    private fun granted(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
        false
    }

    private fun askPermission() {
        if (!Shizuku.pingBinder()) { toast("Start Shizuku first (Wireless debugging)"); return }
        if (granted()) render() else Shizuku.requestPermission(1)
    }

    /** IShizukuService.newProcess — the facade Shizuku class doesn't expose it in 13.1.5. */
    private fun remoteProcess(cmd: Array<String>): IRemoteProcess {
        val svc = IShizukuService.Stub.asInterface(Shizuku.getBinder())
            ?: throw IllegalStateException("Shizuku binder is null")
        return svc.newProcess(cmd, null, null)
            ?: throw IllegalStateException("newProcess returned null")
    }

    /** Run a short shell command as shell uid and return combined output. */
    private fun remoteShell(script: String, timeoutMs: Long = 15000): String {
        val p = remoteProcess(arrayOf("/system/bin/sh", "-c", script))
        val out = StringBuilder()
        val t = Thread {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(p.inputStream).bufferedReader().forEachLine {
                    synchronized(out) { out.append(it).append('\n') }
                }
            } catch (_: Exception) {}
            try {
                ParcelFileDescriptor.AutoCloseInputStream(p.errorStream).bufferedReader().forEachLine {
                    synchronized(out) { out.append(it).append('\n') }
                }
            } catch (_: Exception) {}
        }
        t.start()
        val finished = try { p.waitForTimeout(timeoutMs, "MILLISECONDS") } catch (_: Exception) { false }
        if (!finished) { try { p.destroy() } catch (_: Exception) {} }
        t.join(2000)
        return synchronized(out) { out.toString() }
    }

    private fun log(line: String) {
        synchronized(logBuf) {
            logBuf.append(line).append('\n')
            if (logBuf.length > 30000) logBuf.delete(0, logBuf.length - 30000)
        }
        runOnUiThread {
            logText.text = synchronized(logBuf) { logBuf.toString() }
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun copyLog() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Gamepad Bridge log",
            synchronized(logBuf) { logBuf.toString() }))
        toast("Log copied")
    }

    // ---------------------------------------------------------- diagnostics

    private fun runDiagnostics() {
        if (!granted()) { toast("Grant Shizuku permission first"); return }
        log("=== diagnostics ===")
        Thread {
            try {
                val sanity = remoteShell(
                    "id; ls -l /dev/uinput /system/bin/uinput; " +
                    "getprop ro.build.version.release; getprop ro.build.version.sdk; " +
                    "getprop ro.product.model; getprop ro.build.version.incremental"
                )
                log(sanity.trim())
            } catch (e: Exception) {
                log("sanity check FAILED: ${e.javaClass.simpleName}: ${e.message}")
            }
            try {
                val raw = remoteShell("logcat -d -t 600", 20000)
                val keys = listOf("xboxspoof", "Shizuku", "UserService", "app_process",
                    "AndroidRuntime", "FATAL", "uinput", "BridgeMain")
                val hits = raw.lines().filter { line -> keys.any { line.contains(it, true) } }
                log("--- logcat (filtered, ${hits.size} lines) ---")
                if (hits.isEmpty()) log("(no matching lines)") else hits.takeLast(120).forEach { log(it) }
            } catch (e: Exception) {
                log("logcat FAILED: ${e.javaClass.simpleName}: ${e.message}")
            }
            log("=== end diagnostics ===")
        }.start()
    }

    // ---------------------------------------------------------- bridge control

    private fun listDevices(): List<Pair<String, String>> {
        val text = remoteShell("/system/bin/getevent -lp")
        val out = mutableListOf<Pair<String, String>>()
        for (block in text.split("add device ").drop(1)) {
            val path = Regex("/dev/input/event\\d+").find(block)?.value ?: continue
            val name = Regex("name:\\s+\"(.*)\"").find(block)?.groupValues?.get(1) ?: path
            val gamepad = (block.contains("BTN_GAMEPAD") || block.contains("BTN_SOUTH")) && block.contains("ABS_X")
            if (gamepad && name != "Xbox Wireless Controller" && name != "Wireless Controller") {
                out.add(path to name)
            }
        }
        return out
    }

    private fun chooseController() {
        if (!granted()) { toast("Grant Shizuku permission first"); return }
        Thread {
            val list = try { listDevices() } catch (e: Exception) {
                log("listDevices failed: ${e.message}"); emptyList()
            }
            runOnUiThread {
                if (list.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("No controllers found")
                        .setMessage("Connect your controller (Bluetooth, USB or 2.4 GHz) and try again.")
                        .setPositiveButton("Try again") { _, _ -> chooseController() }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    val labels = list.map { it.second + "  (" + it.first.substringAfterLast("/") + ")" }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Controllers found")
                        .setItems(labels) { _, i ->
                            selectedName = list[i].second
                            prefs.edit().putString("ctrl", selectedName).apply()
                            render()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }.start()
    }

    private fun startPad() {
        if (!granted()) { toast("Grant Shizuku permission first"); return }
        if (bridgeRunning || bridgeStarting) { toast("Bridge already running"); return }
        val forward = forwardCheck.isChecked
        val name = selectedName
        if (forward && name.isEmpty()) { toast("Choose a controller first"); chooseController(); return }
        val mode = if (modeGroup.checkedRadioButtonId == 102) 1 else 0
        val modeName = if (mode == 1) "Dualshock 4" else "Xbox One"
        prefs.edit().putInt("mode", mode).apply()
        lastMsg = ""
        bridgeStarting = true
        render()
        val gen = ++bridgeGen
        Thread {
            try {
                val devPath: String? = if (!forward) null else {
                    listDevices().firstOrNull { it.second == name }?.first
                        ?: throw IllegalStateException("\"$name\" not found. Connect it, then choose it again.")
                }
                val apk = applicationInfo.sourceDir
                log("starting bridge: mode=$mode dev=${devPath ?: "anchor"} apk=$apk")
                val p = remoteProcess(arrayOf(
                    "/system/bin/app_process",
                    "-Djava.class.path=$apk",
                    "/system/bin",
                    "--nice-name=gamepad-bridge",
                    "com.example.xboxspoof.BridgeMain",
                    mode.toString(),
                    devPath ?: "-"
                ))
                bridge = p
                bridgeStdin = ParcelFileDescriptor.AutoCloseOutputStream(p.outputStream)
                // stdout protocol reader
                Thread {
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(p.inputStream)
                            .bufferedReader().forEachLine { line ->
                                when {
                                    line == "READY" -> runOnUiThread {
                                        if (gen == bridgeGen) {
                                            bridgeRunning = true
                                            bridgeStarting = false
                                            anchorMode = !forward
                                            frames = 0
                                            note = ""
                                            activeDesc = if (forward) "$name  →  $modeName"
                                                         else "Virtual $modeName pad only"
                                            toast("Bridge started")
                                            render()
                                        }
                                    }
                                    line.startsWith("F ") -> {
                                        frames = line.substring(2).toLongOrNull() ?: frames
                                        runOnUiThread { if (gen == bridgeGen) render() }
                                    }
                                    line.startsWith("ERR") -> {
                                        note = line.removePrefix("ERR ").trim()
                                        log(line)
                                        runOnUiThread { render() }
                                    }
                                    line.startsWith("UINPUT") -> log(line)
                                    else -> log(line)
                                }
                            }
                    } catch (_: Exception) {}
                    // stdout closed = process ended
                    if (gen == bridgeGen && (bridgeRunning || bridgeStarting)) {
                        val wasRunning = bridgeRunning
                        bridgeRunning = false
                        bridgeStarting = false
                        bridge = null
                        if (!wasRunning) {
                            lastMsg = "Bridge process exited before READY. See log below."
                            runDiagnostics()
                        } else {
                            lastMsg = "Bridge process ended. See log below."
                        }
                        runOnUiThread { render() }
                    }
                }.start()
                // stderr reader
                Thread {
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(p.errorStream)
                            .bufferedReader().forEachLine { log("stderr: $it") }
                    } catch (_: Exception) {}
                }.start()
                // READY watchdog
                Thread {
                    Thread.sleep(8000)
                    if (gen == bridgeGen && bridgeStarting && !bridgeRunning) {
                        lastMsg = "No READY from bridge in 8s. See log below."
                        bridgeStarting = false
                        runOnUiThread { render() }
                        runDiagnostics()
                    }
                }.start()
            } catch (e: Exception) {
                log("start failed: ${e.javaClass.simpleName}: ${e.message}")
                bridgeStarting = false
                lastMsg = "error: ${e.message}"
                runOnUiThread { render() }
                runDiagnostics()
            }
        }.start()
    }

    private fun stopPad() {
        val p = bridge
        bridgeGen++
        bridgeRunning = false
        bridgeStarting = false
        bridge = null
        lastMsg = ""
        activeDesc = ""
        Thread {
            try { bridgeStdin?.write("stop\n".toByteArray()); bridgeStdin?.flush() } catch (_: Exception) {}
            Thread.sleep(300)
            try { p?.destroy() } catch (_: Exception) {}
            try { bridgeStdin?.close() } catch (_: Exception) {}
            bridgeStdin = null
        }.start()
        toast("Bridge stopped")
        render()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun render() {
        val shizukuUp = try { Shizuku.pingBinder() } catch (_: Exception) { false }
        val ok = shizukuUp && granted()
        grantBtn.visibility = if (ok) View.GONE else View.VISIBLE
        val fwd = forwardCheck.isChecked
        pickBtn.visibility = if (fwd) View.VISIBLE else View.GONE
        ctrlText.visibility = if (fwd) View.VISIBLE else View.GONE
        ctrlText.text = "Controller: " + if (selectedName.isEmpty()) "none chosen yet" else selectedName

        val bg: Int
        val msg: String
        when {
            !shizukuUp -> { bg = ORANGE; msg = "Shizuku is not running.\nOpen Shizuku and start it (Wireless debugging)." }
            !ok -> { bg = ORANGE; msg = "Tap \"Grant Shizuku permission\" below." }
            bridgeRunning -> {
                bg = GREEN
                msg = "● BRIDGE IS RUNNING\n" +
                    (if (activeDesc.isNotEmpty()) "$activeDesc\n" else "") +
                    (if (anchorMode) "Anchor mode: nothing is forwarded, the game reads your controller itself."
                     else "Inputs passed through: $frames") +
                    (if (note.isNotEmpty()) "\n⚠ $note" else "")
            }
            bridgeStarting -> { bg = GREY; msg = "Starting bridge process…" }
            lastMsg.isNotEmpty() -> { bg = RED; msg = lastMsg }
            else -> { bg = GREY; msg = "Bridge is stopped. Tap \"Start the bridging\"." }
        }
        banner.setBackgroundColor(bg)
        banner.text = msg
        val perm = try { Shizuku.checkSelfPermission() } catch (_: Exception) { -99 }
        val srv = try { "${Shizuku.getVersion()}.${Shizuku.getServerPatchVersion()}" } catch (_: Exception) { "?" }
        val uid = try { Shizuku.getUid() } catch (_: Exception) { -1 }
        diagText.text = "Diagnostics: ping=$shizukuUp perm=$perm (0=granted) " +
            "shizukuApi=$srv uid=$uid bridge=${if (bridgeRunning) "running" else if (bridgeStarting) "starting" else "stopped"}"
    }
}
