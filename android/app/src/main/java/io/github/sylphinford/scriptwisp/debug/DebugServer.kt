package io.github.sylphinford.scriptwisp.debug

import android.content.Context
import io.github.sylphinford.scriptwisp.ScriptStore
import io.github.sylphinford.scriptwisp.engine.RunCoordinator
import io.github.sylphinford.scriptwisp.overlay.FloatingOverlay
import io.github.sylphinford.scriptwisp.service.AutoAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 仅监听 127.0.0.1:8765 的调试端口，PC 端通过 `adb forward tcp:8765 tcp:8765` 访问。
 * 接口：GET /capabilities、/status、/scripts、/logs；POST /run、/cancel。
 */
object DebugServer {
    const val PORT = 8765

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var running: Boolean = false
        private set

    fun start(context: Context) {
        if (running) return
        val app = context.applicationContext
        val thread = Thread({
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("127.0.0.1", PORT))
                serverSocket = ss
                running = true
                while (!ss.isClosed) {
                    val socket = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    Thread({ handle(app, socket) }, "swisp-http-client").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (e: Exception) {
                running = false
            }
        }, "swisp-http-accept")
        thread.isDaemon = true
        thread.start()
    }

    // ------------------------------------------------------------------ http core

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun handle(app: Context, socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 8000
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()
                val requestLine = readLine(input) ?: return
                var contentLength = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.lowercase().startsWith("content-length:")) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val body = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n < 0) break
                        read += n
                    }
                    String(buf, 0, read, Charsets.UTF_8)
                } else {
                    ""
                }
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: "GET"
                val path = (parts.getOrNull(1) ?: "/").substringBefore('?')
                val (code, payload) = route(app, method, path, body)
                writeResponse(output, code, payload)
            }
        } catch (_: Exception) {
        }
    }

    private fun writeResponse(output: OutputStream, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            else -> "Error"
        }
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun err(message: String): String = JSONObject().put("error", message).toString()

    // --------------------------------------------------------------------- routes

    private fun route(app: Context, method: String, path: String, body: String): Pair<Int, String> {
        return try {
            when {
                path == "/capabilities" && method == "GET" ->
                    200 to app.assets.open("capabilities.json").bufferedReader(Charsets.UTF_8).use { it.readText() }

                path == "/status" && method == "GET" -> 200 to JSONObject()
                    .put("app", "scriptwisp")
                    .put("version", "0.3.4")
                    .put("accessibilityEnabled", AutoAccessibilityService.instance != null)
                    .put("debugPort", PORT)
                    .put("scriptsDir", ScriptStore.scriptsDir(app).absolutePath)
                    .put("state", RunCoordinator.state?.name ?: "IDLE")
                    .put("running", RunCoordinator.isRunning)
                    .put("paused", RunCoordinator.paused)
                    .put("overlay", FloatingOverlay.isActive())
                    .put("script", RunCoordinator.currentScriptId ?: JSONObject.NULL)
                    .toString()

                path == "/scripts" && method == "GET" -> 200 to scriptsJson(app)

                path == "/logs" && method == "GET" -> 200 to RunCoordinator.snapshotJson()

                path == "/run" && method == "POST" -> 200 to runScript(app, body)

                path == "/run" -> 405 to err("只支持 POST")

                path == "/cancel" && method == "POST" -> {
                    RunCoordinator.cancel()
                    200 to JSONObject().put("ok", true).toString()
                }

                else -> 404 to err("未知接口: $path")
            }
        } catch (e: NoSuchElementException) {
            404 to err(e.message ?: "脚本不存在")
        } catch (e: IllegalStateException) {
            409 to err(e.message ?: "冲突")
        } catch (e: IllegalArgumentException) {
            400 to err(e.message ?: "参数错误")
        } catch (e: Exception) {
            500 to err(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun scriptsJson(app: Context): String {
        val arr = JSONArray()
        ScriptStore.loadAll(app).forEach { loaded ->
            val o = JSONObject()
            o.put("file", loaded.file.name)
            val script = loaded.script
            if (script != null) {
                o.put("id", script.id)
                o.put("name", script.name)
                o.put("category", script.category)
                o.put("valid", true)
                if (script.targetPackage != null) o.put("targetPackage", script.targetPackage)
                val settings = JSONArray()
                script.settings.forEach { s ->
                    settings.put(
                        JSONObject()
                            .put("key", s.key)
                            .put("label", s.label)
                            .put("type", s.type)
                            .put("required", s.required)
                            .put("advanced", s.advanced)
                    )
                }
                o.put("settings", settings)
            } else {
                o.put("valid", false)
                o.put("error", loaded.error ?: "解析失败")
            }
            arr.put(o)
        }
        return JSONObject()
            .put("dir", ScriptStore.scriptsDir(app).absolutePath)
            .put("scripts", arr)
            .toString()
    }

    private fun runScript(app: Context, body: String): String {
        val req = if (body.isBlank()) JSONObject() else JSONObject(body)
        val id = req.optString("script")
        if (id.isEmpty()) throw IllegalArgumentException("缺少 script 字段（脚本 id）")
        val loaded = ScriptStore.findById(app, id) ?: throw NoSuchElementException("脚本不存在: $id")
        val script = loaded.script ?: throw IllegalArgumentException("脚本解析失败: ${loaded.error}")

        val overrides = HashMap<String, Any?>()
        req.optJSONObject("settings")?.let { obj ->
            for (key in obj.keys()) overrides[key] = obj.opt(key)
        }

        // 按 setting schema 合并默认值并做类型收敛（命令行传进来的可能是字符串）
        val vars = LinkedHashMap<String, Any?>()
        script.settings.forEach { s ->
            val raw = if (overrides.containsKey(s.key)) overrides[s.key] else s.defaultValue
            vars[s.key] = coerce(s.type, raw)
        }
        overrides.forEach { (k, v) -> if (!vars.containsKey(k)) vars[k] = v }

        if (!RunCoordinator.start(app, script, vars)) {
            throw IllegalStateException("已有脚本在运行，先等待结束或调用 /cancel")
        }
        return JSONObject().put("ok", true).put("script", script.id).put("steps", script.steps.length()).toString()
    }

    private fun coerce(type: String, raw: Any?): Any? = when (type) {
        "switch" -> when (raw) {
            is Boolean -> raw
            is String -> raw.equals("true", true) || raw == "1"
            is Number -> raw.toInt() != 0
            else -> false
        }

        "number" -> when (raw) {
            is Number -> raw
            is String -> raw.trim().toDoubleOrNull()?.let { if (it == Math.rint(it)) it.toLong() else it } ?: raw
            else -> raw
        }

        else -> raw?.toString()
    }
}
