package com.example.xboxspoof

import java.io.BufferedReader
import java.io.EOFException
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Entry point that runs as the shell user (uid 2000) via Shizuku's remote
 * process facility:
 *
 *   app_process -Djava.class.path=<apk> /system/bin com.example.xboxspoof.BridgeMain <mode> <devPath|->
 *
 * This deliberately bypasses Shizuku's UserService bind machinery (which never
 * attaches on some phones): no attachUserService handshake, no Application /
 * Context creation, just a plain main(). stdout is a line protocol back to the
 * app: READY, ERR <msg>, F <frames>. stdin accepts "stop"; EOF also stops.
 * stderr goes to the app too, so launch failures are visible instead of silent.
 */
object BridgeMain {

    private val XBOX_MAP = mapOf(
        304 to 304, 305 to 305, 307 to 307, 308 to 308, 310 to 310, 311 to 311,
        314 to 158, 315 to 315, 316 to 316, 317 to 317, 318 to 318
    )
    private val DS4_MAP = mapOf(
        304 to 305, 305 to 306, 307 to 304, 308 to 307, 310 to 308, 311 to 309,
        312 to 310, 313 to 311, 314 to 312, 315 to 313, 316 to 316, 317 to 314, 318 to 315, 158 to 312, 172 to 316, 167 to 317
    )
    private val ABS = mapOf(
        "ABS_X" to 0, "ABS_Y" to 1, "ABS_Z" to 2, "ABS_RX" to 3, "ABS_RY" to 4, "ABS_RZ" to 5,
        "ABS_GAS" to 9, "ABS_BRAKE" to 10, "ABS_HAT0X" to 16, "ABS_HAT0Y" to 17
    )

    // View + Menu together = touchpad press. Alone, each works as normal.
    private val comboDown = HashSet<Int>()
    private var comboPending = 0
    private var comboTouch = false
    private var comboId = 0

    private fun comboKey(p: Process, code: Int, value: Int) {
        try {
            send(p.outputStream, """{"id":1,"command":"inject","events":[1,$code,$value,0,0,0]}""")
            frames++
        } catch (_: Exception) {}
    }

    private fun later(ms: Long, action: () -> Unit) {
        Thread { Thread.sleep(ms); synchronized(comboDown) { action() } }.apply { isDaemon = true }.start()
    }

    private fun combo(p: Process, code: Int, value: Int) {
        synchronized(comboDown) {
            if (value == 1) {
                comboDown.add(code)
                if (comboTouch) {
                    if (comboDown.size == 2) comboKey(p, 317, 1)
                } else if (comboPending != 0 && comboPending != code) {
                    comboPending = 0
                    comboTouch = true
                    comboKey(p, 317, 1)
                } else {
                    comboPending = code
                    val id = ++comboId
                    later(120) {
                        if (comboPending == code && comboId == id) { comboPending = 0; comboKey(p, code, 1) }
                    }
                }
            } else {
                val both = comboDown.size == 2
                comboDown.remove(code)
                if (comboTouch) {
                    if (both) comboKey(p, 317, 0)
                    if (comboDown.isEmpty()) comboTouch = false
                } else if (comboPending == code) {
                    comboPending = 0
                    comboKey(p, code, 1)
                    later(60) { comboKey(p, code, 0) }
                } else {
                    comboKey(p, code, 0)
                }
            }
        }
    }

    @Volatile private var frames = 0L
    @Volatile private var running = true
    private val lock = Any()

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.getOrNull(0)?.toIntOrNull() ?: 0
        val devPath = args.getOrNull(1)?.takeIf { it != "-" && it.isNotEmpty() }
        val ds4 = mode == 1
        try {
            println("BOOT uid=${android.os.Process.myUid()} mode=$mode dev=${devPath ?: "anchor"}")
            System.out.flush()
            val ranges = if (devPath == null) emptyMap() else readRanges(devPath)
            val p = ProcessBuilder("/system/bin/uinput", "-").redirectErrorStream(true).start()
            // Drain uinput output so it never blocks on a full pipe; forward as notes.
            Thread {
                try {
                    val b = ByteArray(1024)
                    while (true) {
                        val n = p.inputStream.read(b)
                        if (n < 0) break
                        val s = String(b, 0, n).trim()
                        if (s.isNotEmpty()) { println("UINPUT $s"); System.out.flush() }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true }.start()

            send(p.outputStream, registerJson(ds4))
            send(p.outputStream, """{"id":1,"command":"delay","duration":500}""")
            send(p.outputStream, centerJson(ds4))
            Thread.sleep(600)
            if (!p.isAlive) {
                println("ERR uinput process died immediately (exit=${p.exitValue()})")
                System.out.flush()
                return
            }
            println("READY")
            System.out.flush()

            if (devPath != null) {
                Thread { forward(devPath, p, ranges, ds4) }.apply { isDaemon = true }.start()
            }
            // Frame counter reporter
            Thread {
                var last = -1L
                while (running) {
                    Thread.sleep(500)
                    if (frames != last) { last = frames; println("F $frames"); System.out.flush() }
                }
            }.apply { isDaemon = true }.start()

            // Command loop: "stop" or EOF ends the bridge.
            val reader = BufferedReader(InputStreamReader(System.`in`))
            while (running) {
                val line = reader.readLine() ?: break
                if (line.trim() == "stop") break
            }
            running = false
            try { p.destroy() } catch (_: Exception) {}
            println("BYE")
            System.out.flush()
        } catch (e: Throwable) {
            println("ERR ${e.javaClass.simpleName}: ${e.message}")
            e.printStackTrace()
            System.out.flush()
        }
    }

    private fun sh(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val t = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return t
    }

    private fun send(o: OutputStream, s: String) {
        synchronized(lock) {
            o.write((s + "\n").toByteArray())
            o.flush()
        }
    }

    private fun readRanges(dev: String): Map<Int, IntArray> {
        val text = sh("/system/bin/getevent", "-lp", dev)
        val m = HashMap<Int, IntArray>()
        Regex("(ABS_\\w+)\\s*:\\s*value\\s+(-?\\d+),\\s*min\\s+(-?\\d+),\\s*max\\s+(-?\\d+)")
            .findAll(text).forEach {
                val code = ABS[it.groupValues[1]] ?: return@forEach
                m[code] = intArrayOf(it.groupValues[3].toInt(), it.groupValues[4].toInt())
            }
        return m
    }

    private fun ab(c: Int, lo: Int, hi: Int, fuzz: Int, flat: Int) =
        """{"code":$c,"info":{"value":0,"minimum":$lo,"maximum":$hi,"fuzz":$fuzz,"flat":$flat}}"""

    private fun registerJson(ds4: Boolean): String {
        val name: String; val vid: Int; val pid: Int
        val axes: List<Int>; val abs: List<String>
        if (ds4) {
            name = "Wireless Controller"; vid = 1356; pid = 2508
            axes = listOf(0, 1, 2, 3, 4, 5, 16, 17)
            abs = listOf(
                ab(0, 0, 255, 0, 15), ab(1, 0, 255, 0, 15), ab(2, 0, 255, 0, 15), ab(5, 0, 255, 0, 15),
                ab(3, 0, 255, 0, 0), ab(4, 0, 255, 0, 0), ab(16, -1, 1, 0, 0), ab(17, -1, 1, 0, 0)
            )
        } else {
            name = "Xbox Wireless Controller"; vid = 1118; pid = 765
            axes = listOf(0, 1, 2, 5, 9, 10, 16, 17)
            abs = listOf(
                ab(0, -32768, 32767, 16, 128), ab(1, -32768, 32767, 16, 128),
                ab(2, -32768, 32767, 16, 128), ab(5, -32768, 32767, 16, 128),
                ab(9, 0, 1023, 0, 0), ab(10, 0, 1023, 0, 0), ab(16, -1, 1, 0, 0), ab(17, -1, 1, 0, 0)
            )
        }
        val keys = (if (ds4) DS4_MAP else XBOX_MAP).values.toSortedSet().joinToString(",")
        return """{"id":1,"command":"register","name":"$name","vid":$vid,"pid":$pid,"bus":"bluetooth",""" +
            """"configuration":[{"type":100,"data":[1,3]},{"type":101,"data":[$keys]},""" +
            """{"type":103,"data":[${axes.joinToString(",")}]}],""" +
            """"abs_info":[${abs.joinToString(",")}]}"""
    }

    private fun centerJson(ds4: Boolean): String =
        if (ds4) """{"id":1,"command":"inject","events":[3,0,128,3,1,128,3,2,128,3,5,128,3,3,0,3,4,0,3,16,0,3,17,0,0,0,0]}"""
        else """{"id":1,"command":"inject","events":[3,0,0,3,1,0,3,2,0,3,5,0,3,9,0,3,10,0,3,16,0,3,17,0,0,0,0]}"""

    private fun scale(kind: Int, ds4: Boolean, v: Int, r: IntArray?): Int {
        if (kind == 2) return v.coerceIn(-1, 1)
        val lo = r?.get(0) ?: 0
        val hi = r?.get(1) ?: 255
        if (hi == lo) return 0
        val f = (v - lo).toLong()
        return when {
            ds4 -> ((f * 255L) / (hi - lo)).toInt()
            kind == 0 -> ((f * 65535L) / (hi - lo) - 32768L).toInt()
            else -> ((f * 1023L) / (hi - lo)).toInt()
        }
    }

    private fun forward(dev: String, p: Process, ranges: Map<Int, IntArray>, ds4: Boolean) {
        val size = if (android.os.Process.is64Bit()) 24 else 16
        val off = size - 8
        val keyMap = if (ds4) DS4_MAP else XBOX_MAP
        val xpad = ranges.containsKey(3) && ranges.containsKey(4)
        val realToLogical: Map<Int, Int> =
            if (xpad) mapOf(0 to 0, 1 to 1, 3 to 2, 4 to 3, 2 to 4, 5 to 5, 16 to 6, 17 to 7)
            else mapOf(0 to 0, 1 to 1, 2 to 2, 5 to 3, 10 to 4, 9 to 5, 16 to 6, 17 to 7)
        val logicalToVirtual: List<Int> =
            if (ds4) listOf(0, 1, 2, 5, 3, 4, 16, 17) else listOf(0, 1, 2, 5, 10, 9, 16, 17)

        val buf = ByteArray(size)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val frame = StringBuilder()
        try {
            FileInputStream(dev).use { fin ->
                while (running) {
                    var n = 0
                    while (n < size) {
                        val r = fin.read(buf, n, size - n)
                        if (r < 0) throw EOFException()
                        n += r
                    }
                    val type = bb.getShort(off).toInt() and 0xFFFF
                    val code = bb.getShort(off + 2).toInt() and 0xFFFF
                    val value = bb.getInt(off + 4)
                    when {
                        type == 1 && (value == 0 || value == 1) -> {
                            val vk = keyMap[code] ?: if (ds4) { if (value == 1) println("Extra button $code"); 317 } else null
                            if (ds4 && (vk == 312 || vk == 313)) combo(p, vk, value) else if (vk != null) frame.append(",1,$vk,$value")
                        }
                        type == 3 -> {
                            val l = realToLogical[code]
                            if (l != null) {
                                val kind = if (l < 4) 0 else if (l < 6) 1 else 2
                                frame.append(",3,${logicalToVirtual[l]},${scale(kind, ds4, value, ranges[code])}")
                            }
                        }
                        type == 0 && code == 0 && frame.isNotEmpty() -> {
                            send(p.outputStream, """{"id":1,"command":"inject","events":[${frame.substring(1)},0,0,0]}""")
                            frame.setLength(0)
                            frames++
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running) {
                println("ERR controller read failed: ${e.javaClass.simpleName}: ${e.message}")
                System.out.flush()
            }
        }
    }
}
