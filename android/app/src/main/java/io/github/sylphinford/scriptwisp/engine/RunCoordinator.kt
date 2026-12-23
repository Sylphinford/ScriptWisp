package io.github.sylphinford.scriptwisp.engine

import android.content.Context
import io.github.sylphinford.scriptwisp.alerts.RunAlerts
import io.github.sylphinford.scriptwisp.model.ScriptMeta
import io.github.sylphinford.scriptwisp.overlay.FloatingOverlay
import io.github.sylphinford.scriptwisp.service.RunService
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** 某个脚本最近一次运行的落盘记录（悬浮窗里查历史日志用）。 */
data class SavedRun(
    val state: String,
    val summary: String,
    val time: Long,
    val scriptName: String,
    val logs: List<RunLog>,
)

/** 全局运行协调器：UI 与调试端口共用同一份运行状态与日志。 */
object RunCoordinator {
    private const val LOG_PREFS = "scriptwisp_runlogs"
    private val lock = Any()

    @Volatile
    var state: RunState? = null
        private set

    @Volatile
    var paused: Boolean = false
        private set

    @Volatile
    var currentScriptId: String? = null
        private set

    @Volatile
    var currentScriptName: String? = null
        private set

    private val _logs = CopyOnWriteArrayList<RunLog>()
    private var engine: ScriptEngine? = null
    private var appContext: Context? = null

    val logs: List<RunLog> get() = _logs
    val isRunning: Boolean get() = engine != null

    fun start(context: Context, script: ScriptMeta, vars: Map<String, Any?>): Boolean {
        synchronized(lock) {
            if (engine != null) return false
            val app = context.applicationContext
            appContext = app
            _logs.clear()
            state = RunState.RUNNING
            paused = false
            currentScriptId = script.id
            currentScriptName = script.name
            engine = ScriptEngine(
                context = context.applicationContext,
                script = script,
                vars = vars,
                listener = object : EngineListener {
                    override fun onLog(entry: RunLog) {
                        _logs.add(entry)
                    }

                    override fun onFinished(state: RunState, summary: String) {
                        var finishedId: String? = null
                        var finishedName = ""
                        synchronized(lock) {
                            this@RunCoordinator.state = state
                            this@RunCoordinator.paused = false
                            finishedId = this@RunCoordinator.currentScriptId
                            finishedName = this@RunCoordinator.currentScriptName.orEmpty()
                            engine = null
                        }
                        val id = finishedId
                        if (id != null) appContext?.let { ctx -> persistLogs(ctx, id, state, summary, finishedName) }
                        FloatingOverlay.onRunFinished()
                        // 完成 / 中断（失败、停止）时按偏好震动或播放通知音
                        appContext?.let { ctx ->
                            try {
                                RunAlerts.onRunFinished(ctx, state, finishedName, summary)
                            } catch (_: Exception) {
                            }
                        }
                        appContext?.let { ctx ->
                            try {
                                if (FloatingOverlay.isActive()) {
                                    // 悬浮条待命：保留前台服务保活，通知切回“待命”
                                    RunService.startStandby(ctx)
                                } else {
                                    RunService.stop(ctx)
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                },
            )
        }
        try {
            appContext?.let { RunService.start(it, script.name) }
        } catch (e: Exception) {
            // Android 12+ 从后台启动前台服务可能被拒；保活通知失败不影响脚本执行
            _logs.add(RunLog("run", "WARN", "前台服务未启动（${e.javaClass.simpleName}），脚本继续执行"))
        }
        try {
            appContext?.let { FloatingOverlay.noteLastScript(it, script.id) }
        } catch (_: Exception) {
        }
        FloatingOverlay.onRunStarted(script.id, script.name)
        engine?.start()
        return true
    }

    fun cancel() {
        engine?.cancel()
    }

    /** 暂停：当前步骤仍在收尾/等待时，下一步开始前阻塞；循环/等待/休眠都会原地停住。 */
    fun pause() {
        val e = engine ?: return
        if (paused) return
        paused = true
        e.pause()
        _logs.add(RunLog("run", "INFO", "已暂停（在悬浮条点「继续」恢复）"))
        FloatingOverlay.onPausedChanged(true)
    }

    fun resume() {
        val e = engine ?: return
        if (!paused) return
        paused = false
        e.resume()
        _logs.add(RunLog("run", "INFO", "已继续执行"))
        FloatingOverlay.onPausedChanged(false)
    }

    /** 悬浮条「暂停/继续」按钮：返回切换后的暂停状态。 */
    fun togglePause(): Boolean {
        if (paused) resume() else pause()
        return paused
    }

    /** 把最近一次运行的日志与结果按脚本 id 存下来（最多保留 300 条），供悬浮窗查看。 */
    private fun persistLogs(context: Context, scriptId: String, state: RunState, summary: String, scriptName: String) {
        try {
            val root = JSONObject()
                .put("state", state.name)
                .put("summary", summary)
                .put("time", System.currentTimeMillis())
                .put("scriptName", scriptName)
            val arr = JSONArray()
            _logs.takeLast(300).forEach { e ->
                arr.put(
                    JSONObject()
                        .put("step", e.step)
                        .put("level", e.level)
                        .put("message", e.message)
                        .put("time", e.time)
                )
            }
            root.put("logs", arr)
            context.applicationContext.getSharedPreferences(LOG_PREFS, Context.MODE_PRIVATE)
                .edit().putString(scriptId, root.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun loadSavedLogs(context: Context, scriptId: String): SavedRun? = try {
        val raw = context.applicationContext.getSharedPreferences(LOG_PREFS, Context.MODE_PRIVATE)
            .getString(scriptId, null) ?: return null
        val root = JSONObject(raw)
        val arr = root.optJSONArray("logs") ?: JSONArray()
        val list = ArrayList<RunLog>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(RunLog(o.optString("step"), o.optString("level"), o.optString("message"), o.optLong("time")))
        }
        SavedRun(
            state = root.optString("state"),
            summary = root.optString("summary"),
            time = root.optLong("time"),
            scriptName = root.optString("scriptName"),
            logs = list,
        )
    } catch (e: Exception) {
        null
    }

    fun snapshotJson(): String {
        val obj = JSONObject()
        obj.put("state", state?.name ?: "IDLE")
        obj.put("running", isRunning)
        obj.put("script", currentScriptId ?: JSONObject.NULL)
        obj.put("scriptName", currentScriptName ?: JSONObject.NULL)
        val arr = JSONArray()
        _logs.forEach { e ->
            arr.put(
                JSONObject()
                    .put("step", e.step)
                    .put("level", e.level)
                    .put("message", e.message)
                    .put("time", e.time)
            )
        }
        obj.put("logs", arr)
        return obj.toString()
    }
}
