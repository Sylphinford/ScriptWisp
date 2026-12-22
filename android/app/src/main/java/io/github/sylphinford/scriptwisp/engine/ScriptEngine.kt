package io.github.sylphinford.scriptwisp.engine

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import io.github.sylphinford.scriptwisp.ScriptStore
import io.github.sylphinford.scriptwisp.overlay.FloatingOverlay
import io.github.sylphinford.scriptwisp.model.ScriptMeta
import io.github.sylphinford.scriptwisp.service.AutoAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

class StepException(message: String) : Exception(message)

/** 目标控件/目标界面缺失，或前台应用不是 targetPackage：可由脚本级 recovery 自检恢复后重试。 */
class TargetMissingException(message: String, val wantShot: Boolean = false) : Exception(message)

class CancelledException : Exception("已请求停止")

enum class RunState { RUNNING, SUCCESS, FAILED, CANCELLED }

data class RunLog(val step: String, val level: String, val message: String, val time: Long = System.currentTimeMillis())

interface EngineListener {
    fun onLog(entry: RunLog)
    fun onFinished(state: RunState, summary: String)
}

/** JSON 流程 DSL 执行引擎。所有 op 在一个后台线程按步骤顺序执行。 */
class ScriptEngine(
    private val context: Context,
    private val script: ScriptMeta,
    private val vars: Map<String, Any?>,
    private val listener: EngineListener,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val startedAt = SystemClock.elapsedRealtime()
    private val targetPackage: String? = script.targetPackage

    private data class RecoveryHandler(val screen: JSONObject, val steps: JSONArray)

    private data class RecoveryConfig(
        val maxAttempts: Int,
        val settleMs: Long,
        val handlers: List<RecoveryHandler>,
        val fallback: JSONArray?,
    )

    private val recovery: RecoveryConfig? = script.recovery?.let { parseRecovery(it) }
    private var inRecovery = false

    private fun parseRecovery(obj: JSONObject): RecoveryConfig? {
        val maxAttempts = obj.optInt("maxAttempts", 2).coerceIn(0, 5)
        if (maxAttempts <= 0) return null
        val settleMs = obj.optLong("settleMs", 600).coerceIn(0, 5000)
        val handlers = ArrayList<RecoveryHandler>()
        obj.optJSONArray("handlers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val h = arr.optJSONObject(i) ?: continue
                val screen = h.optJSONObject("screen") ?: continue
                val steps = h.optJSONArray("steps") ?: continue
                if (steps.length() > 0) handlers.add(RecoveryHandler(screen, steps))
            }
        }
        val fallback = obj.optJSONArray("fallback")?.takeIf { it.length() > 0 }
        if (handlers.isEmpty() && fallback == null) return null
        return RecoveryConfig(maxAttempts, settleMs, handlers, fallback)
    }

    fun cancel() {
        cancelled.set(true)
    }

    fun pause() {
        paused.set(true)
    }

    fun resume() {
        paused.set(false)
    }

    fun start() {
        Thread({ runInternal() }, "scriptwisp-engine").start()
    }

    // ------------------------------------------------------------------ lifecycle

    private fun log(step: String, level: String, message: String) {
        val entry = RunLog(step, level, message)
        mainHandler.post { listener.onLog(entry) }
    }

    private fun runInternal() {
        var state = RunState.SUCCESS
        var summary = "完成"
        try {
            if (AutoAccessibilityService.instance == null) {
                throw StepException("无障碍服务未开启：请回到首页点「去开启」")
            }
            log("run", "INFO", "开始执行「${script.name}」")
            val runtimeVars = LinkedHashMap<String, Any?>(vars)
            execSteps(script.steps, runtimeVars, "")
            val cost = SystemClock.elapsedRealtime() - startedAt
            summary = "执行成功，用时 ${cost / 1000.0} 秒"
        } catch (e: CancelledException) {
            state = RunState.CANCELLED
            summary = "已停止"
        } catch (e: StepException) {
            state = RunState.FAILED
            summary = e.message ?: "执行失败"
        } catch (e: EvalException) {
            state = RunState.FAILED
            summary = "脚本错误: ${e.message}"
        } catch (e: Exception) {
            state = RunState.FAILED
            summary = "异常: ${e.message ?: e.javaClass.simpleName}"
        }
        val level = if (state == RunState.SUCCESS) "INFO" else "ERROR"
        log("run", level, summary)
        mainHandler.post { listener.onFinished(state, summary) }
    }

    // ---------------------------------------------------------------------- steps

    private fun execSteps(steps: JSONArray, vars: Map<String, Any?>, prefix: String) {
        for (i in 0 until steps.length()) {
            checkControl()
            val raw = steps.optJSONObject(i) ?: throw StepException("${prefix}${i + 1}: 步骤不是 JSON 对象")
            val op = raw.optString("op")
            val label = "$prefix${i + 1} $op"
            val childPrefix = "$prefix${i + 1}."
            try {
                execStep(op, raw, vars, label, childPrefix)
            } catch (e: CancelledException) {
                throw e
            } catch (e: TargetMissingException) {
                if (inRecovery || recovery == null) failTargetMissing(label, e)
                recoverAndRetry(label, op, raw, vars, childPrefix, e)
            } catch (e: StepException) {
                throw StepException("$label：${e.message}")
            } catch (e: EvalException) {
                throw StepException("$label：${e.message}")
            }
        }
    }

    /**
     * 错误自检：目标缺失/前台应用不符时，读取当前界面 → 按 recovery.handlers 或 recovery.fallback
     * 执行恢复动作 → 等待 settleMs → 重试原步骤；最多 recovery.maxAttempts 次，全部失败才报错停止。
     */
    private fun recoverAndRetry(
        label: String,
        op: String,
        step: JSONObject,
        vars: Map<String, Any?>,
        childPrefix: String,
        first: TargetMissingException,
    ) {
        val cfg = recovery ?: failTargetMissing(label, first)
        val svc = AutoAccessibilityService.instance ?: failTargetMissing(label, first)
        var lastErr = first
        for (attempt in 1..cfg.maxAttempts) {
            checkControl()
            log(label, "WARN", "未找到目标（${lastErr.message}）；自检恢复 $attempt/${cfg.maxAttempts}：${describeScreen(svc)}")
            inRecovery = true
            val acted = try {
                runRecoveryAttempt(cfg, attempt, svc, vars)
            } finally {
                inRecovery = false
            }
            if (!acted) {
                log(label, "WARN", "当前界面没有可用的恢复规则，自检结束")
                failTargetMissing(label, lastErr)
            }
            sleepChecked(cfg.settleMs)
            checkControl()
            try {
                execStep(op, step, vars, label, childPrefix)
                log(label, "INFO", "自检恢复成功（第 $attempt 次），已回到目标界面并完成该步骤")
                return
            } catch (e: CancelledException) {
                throw e
            } catch (e: TargetMissingException) {
                lastErr = e
            } catch (e: StepException) {
                throw StepException("$label：${e.message}")
            } catch (e: EvalException) {
                throw StepException("$label：${e.message}")
            }
        }
        log(label, "ERROR", "自检恢复 ${cfg.maxAttempts} 次仍失败（${lastErr.message}）；${describeScreen(svc)}")
        failTargetMissing(label, lastErr)
    }

    /** 执行一次恢复动作：返回是否真的执行了某个 handler 或 fallback（false 表示当前界面无法处理）。 */
    private fun runRecoveryAttempt(cfg: RecoveryConfig, attempt: Int, svc: AutoAccessibilityService, vars: Map<String, Any?>): Boolean {
        for ((idx, handler) in cfg.handlers.withIndex()) {
            val sel = try {
                parseSelector(handler.screen, vars)
            } catch (_: Exception) {
                continue
            }
            if (!selectorPresent(svc, sel)) continue
            log("recovery", "INFO", "命中界面规则 #${idx + 1}（${sel.desc()}），执行恢复动作")
            try {
                execSteps(handler.steps, vars, "r$attempt.h${idx + 1}.")
            } catch (e: CancelledException) {
                throw e
            } catch (e: StepException) {
                log("recovery", "WARN", "恢复动作执行失败：${e.message}")
            }
            return true
        }
        val fb = cfg.fallback
        if (fb != null) {
            log("recovery", "INFO", "当前界面未命中任何规则，执行兜底恢复动作")
            try {
                execSteps(fb, vars, "r$attempt.fb.")
            } catch (e: CancelledException) {
                throw e
            } catch (e: StepException) {
                log("recovery", "WARN", "兜底恢复动作执行失败：${e.message}")
            }
            return true
        }
        return false
    }

    private fun setVar(vars: Map<String, Any?>, name: String, value: Any) {
        (vars as? MutableMap<String, Any?>)?.set(name, value)
            ?: throw StepException("内部错误：运行时变量表不可写")
    }

    /** 只判断当前界面是否存在匹配控件，不抛“目标缺失”（供 loop.whileExists 使用）。 */
    private fun existsQuietly(svc: AutoAccessibilityService, sel: Sel, timeoutMs: Long): Boolean = try {
        findNode(svc, sel, timeoutMs, null) != null
    } catch (_: TargetMissingException) {
        false
    }

    private fun selectorPresent(svc: AutoAccessibilityService, sel: Sel): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        if (sel.packageName != null && root.packageName?.toString() != sel.packageName) return false
        val matches = ArrayList<AccessibilityNodeInfo>()
        collectMatches(root, sel, matches)
        return matches.size > sel.index
    }

    /** 自检诊断：当前前台包名 + 可见文本摘要，写入日志便于定位“现在在哪个界面”。 */
    private fun describeScreen(svc: AutoAccessibilityService): String {
        return try {
            val root = svc.rootInActiveWindow
            val pkg = root?.packageName?.toString() ?: "未知"
            val texts = LinkedHashSet<String>()
            if (root != null) collectVisibleTexts(root, texts, 8)
            val shown = if (texts.isEmpty()) "无可读文本" else texts.joinToString("、") {
                if (it.length > 22) it.take(21) + "…" else it
            }
            "当前界面：$pkg｜$shown"
        } catch (e: Exception) {
            "当前界面：读取失败（${e.javaClass.simpleName}）"
        }
    }

    private fun collectVisibleTexts(node: AccessibilityNodeInfo, out: MutableSet<String>, limit: Int) {
        if (out.size >= limit) return
        for (txt in listOf(node.text?.toString()?.trim().orEmpty(), node.contentDescription?.toString()?.trim().orEmpty())) {
            if (txt.isNotEmpty() && txt.length <= 60) {
                out.add(txt)
                if (out.size >= limit) return
            }
        }
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            collectVisibleTexts(child, out, limit)
            if (out.size >= limit) return
        }
    }

    private fun failTargetMissing(label: String, e: TargetMissingException): Nothing {
        if (e.wantShot) {
            try {
                val shot = takeShot("assert_fail")
                log(label, "INFO", "失败截图: ${shot.absolutePath}")
            } catch (_: Exception) {
            }
        }
        throw StepException("$label：${e.message}")
    }

    private fun execStep(op: String, step: JSONObject, vars: Map<String, Any?>, label: String, childPrefix: String) {
        val svc = requireService()
        when (op) {
            "launch" -> {
                val pkg = TemplateEval.renderString(step.opt("package"), vars)
                val waitMs = TemplateEval.renderLong(step.opt("waitMs") ?: 1500, vars, "launch.waitMs")
                val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                    ?: throw StepException("找不到应用 $pkg（未安装或没有启动入口）")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                log(label, "INFO", "启动 $pkg")
                sleepChecked(waitMs)
            }

            "waitFor" -> {
                val sel = parseSelector(step.optJSONObject("selector"), vars)
                val timeout = TemplateEval.renderLong(step.opt("timeout") ?: 8000, vars, "waitFor.timeout")
                findNode(svc, sel, timeout, targetPackage) ?: throw TargetMissingException("等待超时(${timeout}ms)：未找到 ${sel.desc()}")
                log(label, "INFO", "已找到 ${sel.desc()}")
            }

            "tap" -> {
                val duration = TemplateEval.renderLong(step.opt("duration") ?: 80, vars, "tap.duration")
                val jitter = TemplateEval.renderLong(step.opt("jitter") ?: 0, vars, "tap.jitter").toInt().coerceIn(0, 500)
                val durJitter = TemplateEval.renderLong(step.opt("durationJitter") ?: 0, vars, "tap.durationJitter").toInt().coerceIn(0, 1000)
                val pressMs = (duration + jitterDelta(durJitter)).coerceIn(30L, 5000L)
                val jitterNote = if (jitter > 0 || durJitter > 0) " · 偏移 ±${jitter}px / 时长 ±${durJitter}ms → ${pressMs}ms" else ""
                val selectorObj = step.optJSONObject("selector")
                if (selectorObj != null) {
                    val sel = parseSelector(selectorObj, vars)
                    val timeout = TemplateEval.renderLong(step.opt("timeout") ?: 5000, vars, "tap.timeout")
                    val node = findNode(svc, sel, timeout, targetPackage) ?: throw TargetMissingException("未找到控件 ${sel.desc()}")
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.width() <= 0 || rect.height() <= 0) {
                        // 当作目标缺失交给 recovery（可在 settle 后重新查找）；正常匹配阶段已过滤零尺寸节点
                        throw TargetMissingException("控件 ${sel.desc()} 没有可见区域")
                    }
                    // 随机偏移后仍限制在控件可见范围内，避免偏出控件点到旁边
                    val maxX = (rect.right - 1).coerceAtLeast(rect.left).toFloat()
                    val maxY = (rect.bottom - 1).coerceAtLeast(rect.top).toFloat()
                    val x = (rect.exactCenterX() + jitterDelta(jitter)).coerceIn(rect.left.toFloat(), maxX)
                    val y = (rect.exactCenterY() + jitterDelta(jitter)).coerceIn(rect.top.toFloat(), maxY)
                    val ok = avoidingOverlay({ FloatingOverlay.coversPoint(x, y) }) { svc.tapAt(x, y, pressMs) }
                    if (!ok) throw StepException("系统未接受点击手势")
                    log(label, "INFO", "点击 ${sel.desc()} @ (${x.toInt()}, ${y.toInt()})$jitterNote")
                } else {
                    ensureForeground(svc)
                    val bx = TemplateEval.renderDouble(step.opt("x"), vars, "tap.x").toFloat()
                    val by = TemplateEval.renderDouble(step.opt("y"), vars, "tap.y").toFloat()
                    val x = (bx + jitterDelta(jitter)).coerceIn(0f, (screenW() - 1).coerceAtLeast(0).toFloat())
                    val y = (by + jitterDelta(jitter)).coerceIn(0f, (screenH() - 1).coerceAtLeast(0).toFloat())
                    val ok = avoidingOverlay({ FloatingOverlay.coversPoint(x, y) }) { svc.tapAt(x, y, pressMs) }
                    if (!ok) throw StepException("系统未接受点击手势")
                    log(label, "INFO", "点击坐标 (${x.toInt()}, ${y.toInt()})$jitterNote")
                }
            }

            "input" -> {
                val sel = parseSelector(step.optJSONObject("selector"), vars)
                val text = TemplateEval.renderString(step.opt("text"), vars)
                val clear = step.optBoolean("clear", true)
                val node = findNode(svc, sel, 5000, targetPackage) ?: throw TargetMissingException("未找到输入框 ${sel.desc()}")
                inputText(svc, node, text, clear)
                log(label, "INFO", "已输入 ${text.length} 个字符 → ${sel.desc()}")
            }

            "swipe" -> {
                ensureForeground(svc)
                val jitter = TemplateEval.renderLong(step.opt("jitter") ?: 0, vars, "swipe.jitter").toInt().coerceIn(0, 500)
                val maxX = (screenW() - 1).coerceAtLeast(0).toDouble()
                val maxY = (screenH() - 1).coerceAtLeast(0).toDouble()
                val x1 = (TemplateEval.renderDouble(step.opt("x1"), vars, "swipe.x1") + jitterDelta(jitter)).coerceIn(0.0, maxX).toFloat()
                val y1 = (TemplateEval.renderDouble(step.opt("y1"), vars, "swipe.y1") + jitterDelta(jitter)).coerceIn(0.0, maxY).toFloat()
                val x2 = (TemplateEval.renderDouble(step.opt("x2"), vars, "swipe.x2") + jitterDelta(jitter)).coerceIn(0.0, maxX).toFloat()
                val y2 = (TemplateEval.renderDouble(step.opt("y2"), vars, "swipe.y2") + jitterDelta(jitter)).coerceIn(0.0, maxY).toFloat()
                val duration = TemplateEval.renderLong(step.opt("duration") ?: 300, vars, "swipe.duration")
                val ok = avoidingOverlay({ FloatingOverlay.crossesSegment(x1, y1, x2, y2) }) {
                    svc.swipe(x1, y1, x2, y2, duration)
                }
                if (!ok) throw StepException("系统未接受滑动手势")
                log(label, "INFO", "滑动 (${x1.toInt()}, ${y1.toInt()}) → (${x2.toInt()}, ${y2.toInt()})" + if (jitter > 0) " · 偏移 ±${jitter}px" else "")
            }

            "assert" -> {
                val sel = parseSelector(step.optJSONObject("selector"), vars)
                val timeout = TemplateEval.renderLong(step.opt("timeout") ?: 5000, vars, "assert.timeout")
                val onFail = step.optString("onFail", "stop")
                if (findNode(svc, sel, timeout, targetPackage) == null) {
                    // 失败截图延后到「自检恢复耗尽/未启用」的最终失败时再拍，避免重试过程中产生多余截图
                    throw TargetMissingException("断言失败：页面上没有 ${sel.desc()}", wantShot = onFail == "screenshot")
                }
                log(label, "INFO", "断言通过 ${sel.desc()}")
            }

            "sleep" -> {
                val ms = TemplateEval.renderLong(step.opt("ms"), vars, "sleep.ms")
                sleepChecked(ms)
                log(label, "INFO", "等待 ${ms}ms")
            }

            "back" -> {
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                log(label, "INFO", "返回键")
                sleepChecked(350)
            }

            "home" -> {
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                log(label, "INFO", "回到桌面")
                sleepChecked(350)
            }

            "if" -> {
                val whenRaw = TemplateEval.renderString(step.opt("when"), vars)
                val matched = TemplateEval.evaluateCondition(whenRaw, vars)
                log(label, "INFO", "条件 ${if (matched) "成立" else "不成立"}")
                if (matched) {
                    step.optJSONArray("then")?.let { execSteps(it, vars, childPrefix) }
                } else {
                    step.optJSONArray("else")?.let { execSteps(it, vars, childPrefix) }
                }
            }

            "loop" -> {
                val times = TemplateEval.renderLong(step.opt("times"), vars, "loop.times")
                if (times < 1 || times > 500) throw StepException("loop.times 需在 1~500，实际 $times")
                val body = step.optJSONArray("steps") ?: throw StepException("loop 缺少 steps")
                val untilSel = step.optJSONObject("until")?.let { parseSelector(it, vars) }
                val whileWhen = step.opt("whileWhen")?.takeIf { it != JSONObject.NULL && it.toString().isNotBlank() }?.toString()
                for (round in 1..times) {
                    checkControl()
                    if (whileWhen != null && !TemplateEval.evaluateCondition(whileWhen, vars)) {
                        log(label, "INFO", "whileWhen 不成立（$whileWhen），第 $round 轮前结束循环")
                        break
                    }
                    val whileSel = step.optJSONObject("whileExists")?.let { parseSelector(it, vars) }
                    if (whileSel != null && !existsQuietly(svc, whileSel, 250)) {
                        log(label, "INFO", "whileExists ${whileSel.desc()} 已不存在，第 $round 轮前结束循环")
                        break
                    }
                    log(label, "INFO", "第 $round/$times 轮")
                    execSteps(body, vars, "$childPrefix$round.")
                    if (untilSel != null && findNode(svc, untilSel, 1200) != null) {
                        log(label, "INFO", "满足 until ${untilSel.desc()}，第 $round 轮后提前结束循环")
                        break
                    }
                }
            }

            "waitAny" -> {
                val timeout = TemplateEval.renderLong(step.opt("timeout") ?: 90000, vars, "waitAny.timeout")
                val cases = step.optJSONArray("cases") ?: throw StepException("waitAny 缺少 cases")
                if (cases.length() == 0) throw StepException("waitAny.cases 不能为空")
                val parsed = ArrayList<Pair<Sel, JSONArray?>>()
                for (i in 0 until cases.length()) {
                    val caseObj = cases.optJSONObject(i) ?: throw StepException("waitAny.cases[$i] 必须是对象")
                    parsed.add(parseSelector(caseObj.optJSONObject("selector"), vars) to caseObj.optJSONArray("steps"))
                }
                var deadline = SystemClock.elapsedRealtime() + timeout
                var hitIndex = -1
                while (true) {
                    if (cancelled.get()) throw CancelledException()
                    if (paused.get()) {
                        val p0 = SystemClock.elapsedRealtime()
                        checkPaused()
                        deadline += SystemClock.elapsedRealtime() - p0
                        continue
                    }
                    val root = svc.rootInActiveWindow
                    if (root != null) {
                        val rootPkg = root.packageName?.toString()
                        for ((idx, pair) in parsed.withIndex()) {
                            val expected = pair.first.packageName ?: targetPackage
                            if (expected != null && rootPkg != expected) continue
                            val found = ArrayList<AccessibilityNodeInfo>()
                            collectMatches(root, pair.first, found)
                            if (found.size > pair.first.index) {
                                hitIndex = idx
                                break
                            }
                        }
                    }
                    if (hitIndex >= 0) break
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        throw TargetMissingException("等待超时(${timeout}ms)：没有任何 case 命中（${parsed.joinToString(" / ") { it.first.desc() }}）")
                    }
                    Thread.sleep(150)
                }
                val hit = parsed[hitIndex]
                log(label, "INFO", "命中 case[$hitIndex] ${hit.first.desc()}")
                hit.second?.let { execSteps(it, vars, "$childPrefix$hitIndex.") }
            }

            "counter" -> {
                val name = TemplateEval.renderString(step.opt("name"), vars).trim()
                if (!TemplateEval.isIdentifier(name)) throw StepException("counter.name 不是合法变量名: $name")
                val hasSet = step.has("set") && step.opt("set") != null && step.opt("set") != JSONObject.NULL
                val hasAdd = step.has("add") && step.opt("add") != null && step.opt("add") != JSONObject.NULL
                if (!hasSet && !hasAdd) throw StepException("counter 需要 add 或 set")
                val current = (vars[name] as? Number)?.toDouble() ?: 0.0
                val base = if (hasSet) TemplateEval.renderDouble(step.opt("set"), vars, "counter.set") else current
                val delta = if (hasAdd) TemplateEval.renderDouble(step.opt("add"), vars, "counter.add") else 0.0
                val now = base + delta
                val value: Any = if (now == Math.floor(now) && !now.isInfinite()) now.toLong() else now
                setVar(vars, name, value)
                log(label, "INFO", "变量 $name = $value")
            }

            "read" -> {
                val sel = parseSelector(step.optJSONObject("selector"), vars)
                val varName = TemplateEval.renderString(step.opt("var"), vars).trim()
                if (!TemplateEval.isIdentifier(varName)) throw StepException("read.var 不是合法变量名: $varName")
                val prop = step.optString("prop", "text").lowercase()
                if (prop != "text" && prop != "desc") throw StepException("read.prop 只能是 text 或 desc")
                val regexStr = step.opt("regex")?.takeIf { it != JSONObject.NULL && it.toString().isNotEmpty() }?.let { TemplateEval.renderString(it, vars) }
                val regex = regexStr?.let {
                    try {
                        Regex(it)
                    } catch (e: Exception) {
                        throw StepException("read.regex 无效: ${e.message}")
                    }
                }
                val group = step.optInt("group", 1)
                val timeout = TemplateEval.renderLong(step.opt("timeout") ?: 5000, vars, "read.timeout")
                val hasDefault = step.has("default") && step.opt("default") != null && step.opt("default") != JSONObject.NULL
                val deadline = SystemClock.elapsedRealtime() + timeout
                var lastRaw = ""
                while (true) {
                    checkControl()
                    val node = try {
                        // read 是只读操作：允许匹配屏幕外/被折叠区域裁切的节点（如 WebView 底部卡片）
                        findNode(svc, sel, 300, null, requireVisible = false)
                    } catch (_: TargetMissingException) {
                        null
                    }
                    if (node != null) {
                        val raw = (if (prop == "desc") node.contentDescription?.toString() else node.text?.toString())?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            lastRaw = raw
                            if (regex == null) {
                                setVar(vars, varName, raw)
                                log(label, "INFO", "读取 $varName = ${raw.take(60)}")
                                return
                            }
                            val m = regex.find(raw)
                            if (m != null) {
                                val g = if (group in 0..m.groupValues.lastIndex) m.groupValues[group].trim() else m.value.trim()
                                val value: Any = g.toLongOrNull() ?: g
                                setVar(vars, varName, value)
                                log(label, "INFO", "读取 $varName = $value")
                                return
                            }
                        }
                    }
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        if (hasDefault) {
                            val dv = TemplateEval.renderDouble(step.opt("default"), vars, "read.default")
                            val value: Any = if (dv == Math.floor(dv) && !dv.isInfinite()) dv.toLong() else dv
                            setVar(vars, varName, value)
                            val why = if (lastRaw.isEmpty()) "未找到 ${sel.desc()}" else "内容不匹配 /$regexStr/"
                            log(label, "INFO", "读取 $varName：$why（卡片可能已完成/结构变化），按 default=$value 处理")
                            return
                        }
                        if (lastRaw.isEmpty()) throw TargetMissingException("读取失败：未找到 ${sel.desc()}")
                        throw StepException("读取失败：${sel.desc()} 的 $prop 不匹配 /$regexStr/（实际: ${lastRaw.take(80)}）")
                    }
                    Thread.sleep(150)
                }
            }

            "screenshot" -> {
                val rawName = step.opt("name")?.toString()?.ifEmpty { "shot" } ?: "shot"
                val name = TemplateEval.renderString(rawName, vars).ifEmpty { "shot" }
                val shot = takeShot(name)
                log(label, "INFO", "截图已保存: ${shot.absolutePath}")
            }

            else -> throw StepException("不支持的操作: $op")
        }
    }

    // ------------------------------------------------------------------- selector

    private data class Sel(
        val by: String,
        val value: String,
        val index: Int,
        val region: List<Int>? = null,
        /** 可选：只在该应用处于前台时匹配（脚本不设全局 targetPackage 时的局部防误触）。 */
        val packageName: String? = null,
    ) {
        fun desc(): String {
            val base = when (by) {
                "id" -> "id(\"$value\")"
                "idContains" -> "idContains(\"$value\")"
                "text" -> "text(\"$value\")"
                "textContains" -> "textContains(\"$value\")"
                "desc" -> "desc(\"$value\")"
                "descContains" -> "descContains(\"$value\")"
                "clickableDesc" -> "clickableDesc(\"$value\")"
                "className" -> "className(\"$value\")"
                else -> "$by(\"$value\")"
            }
            val withRegion = if (region == null) base else "$base@region$region"
            return if (packageName == null) withRegion else "$withRegion@pkg($packageName)"
        }
    }

    private fun parseSelector(obj: JSONObject?, vars: Map<String, Any?>): Sel {
        if (obj == null) throw StepException("缺少 selector")
        val region = obj.optJSONArray("region")?.let { arr ->
            if (arr.length() == 4) {
                listOf(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3))
            } else {
                null
            }
        }
        val pkg = obj.opt("package")?.takeIf { it != JSONObject.NULL }?.let {
            TemplateEval.renderString(it, vars).trim().ifEmpty { null }
        }
        val index = when (val rawIdx = obj.opt("index")) {
            is Number -> rawIdx.toInt()
            is String -> TemplateEval.renderLong(rawIdx, vars, "selector.index").toInt()
            else -> 0
        }.coerceAtLeast(0)
        return Sel(
            by = obj.optString("by"),
            value = TemplateEval.renderString(obj.opt("value"), vars),
            index = index,
            region = region,
            packageName = pkg,
        )
    }

    private fun findNode(
        svc: AutoAccessibilityService,
        sel: Sel,
        timeoutMs: Long,
        targetPkg: String? = null,
        requireVisible: Boolean = true,
    ): AccessibilityNodeInfo? {
        var deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastPackage: String? = null
        // 选择器自带的 package 优先于脚本级 targetPackage：允许跨 App 脚本按步骤局部限定应用
        val expectedPkg = sel.packageName ?: targetPkg
        while (true) {
            if (cancelled.get()) throw CancelledException()
            if (paused.get()) {
                val p0 = SystemClock.elapsedRealtime()
                checkPaused()
                deadline += SystemClock.elapsedRealtime() - p0
                continue
            }
            val root = svc.rootInActiveWindow
            if (root != null) {
                lastPackage = root.packageName?.toString()
                if (expectedPkg == null || lastPackage == expectedPkg) {
                    val matches = ArrayList<AccessibilityNodeInfo>()
                    collectMatches(root, sel, matches, requireVisible)
                    if (matches.size > sel.index) return matches[sel.index]
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                if (expectedPkg != null && lastPackage != expectedPkg) {
                    throw TargetMissingException("前台应用是 ${lastPackage ?: "未知"}，不是期望的 $expectedPkg（防误触，未执行 ${sel.desc()}；可先切回目标应用，或去掉该限制）")
                }
                return null
            }
            Thread.sleep(150)
        }
    }

    private fun collectMatches(
        node: AccessibilityNodeInfo,
        sel: Sel,
        out: MutableList<AccessibilityNodeInfo>,
        requireVisible: Boolean = true,
    ) {
        if (out.size > sel.index) return
        if (matches(node, sel, requireVisible)) out.add(node)
        if (out.size > sel.index) return
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            collectMatches(child, sel, out, requireVisible)
            if (out.size > sel.index) return
        }
    }

    private fun matches(node: AccessibilityNodeInfo, sel: Sel, requireVisible: Boolean = true): Boolean {
        // 默认只匹配当前对用户可见且区域非空的控件：过滤过场动画/隐藏遮罩里的不可见节点，
        // 避免 waitAny 被隐藏图标提前误命中，或 tap 到零尺寸节点。
        // requireVisible=false 仅用于只读的 read（读取屏幕外/被裁切卡片的文本或描述）。
        val rect = Rect()
        if (requireVisible) {
            if (!node.isVisibleToUser) return false
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return false
        }
        val region = sel.region
        if (region != null) {
            if (!requireVisible) node.getBoundsInScreen(rect)
            val cx = rect.centerX()
            val cy = rect.centerY()
            if (cx < region[0] || cx > region[2] || cy < region[1] || cy > region[3]) return false
        }
        return when (sel.by) {
            "id" -> if (sel.value.startsWith(":id/")) {
                // 短写 :id/name：忽略包名前缀，匹配任意以该后缀结尾的 resource-id（跨分身/版本更稳）
                node.viewIdResourceName?.endsWith(sel.value) == true
            } else {
                node.viewIdResourceName == sel.value
            }
            "idContains" -> sel.value.isNotEmpty() &&
                node.viewIdResourceName?.contains(sel.value) == true
            "text" -> node.text?.toString() == sel.value
            "textContains" -> node.text?.toString()?.contains(sel.value) == true
            "desc" -> node.contentDescription?.toString() == sel.value
            "descContains" -> node.contentDescription?.toString()?.contains(sel.value) == true
            "clickableDesc" -> node.isClickable &&
                !node.contentDescription.isNullOrEmpty() &&
                (sel.value.isEmpty() || node.contentDescription.toString().contains(sel.value))
            "className" -> node.className?.toString() == sel.value
            else -> false
        }
    }

    // ---------------------------------------------------------------------- input

    private fun inputText(svc: AutoAccessibilityService, node: AccessibilityNodeInfo, text: String, clear: Boolean) {
        val target = if (node.isEditable) node else findEditable(node) ?: node
        val content = if (clear) text else (target.text?.toString().orEmpty() + text)

        // 首选：ACTION_SET_TEXT
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, content)
        }
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return

        // 兜底：点击聚焦 + 剪贴板粘贴
        val rect = Rect()
        target.getBoundsInScreen(rect)
        val tx = rect.exactCenterX()
        val ty = rect.exactCenterY()
        avoidingOverlay({ FloatingOverlay.coversPoint(tx, ty) }) { svc.tapAt(tx, ty, 60) }
        Thread.sleep(250)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw StepException("输入失败：系统剪贴板不可用")
        clipboard.setPrimaryClip(ClipData.newPlainText("scriptwisp", content))
        Thread.sleep(120)
        if (!target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
            throw StepException("输入失败：ACTION_SET_TEXT 与粘贴均被拒绝")
        }
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            findEditable(child)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ screenshot

    private fun takeShot(name: String): File {
        val svc = requireService()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw StepException("截图需要 Android 11 及以上")
        }
        // 视觉识别兜底：截图（截图后可能做找图/OCR/视觉模型）期间隐藏悬浮条，拿到干净画面
        val bitmap = avoidingOverlay({ true }, holdMs = 150) { captureScreen(svc) }
        val safeName = name.replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]"), "_").ifEmpty { "shot" }
        val file = File(ScriptStore.shotsDir(context), "${safeName}_${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
        return file
    }

    private fun captureScreen(svc: AutoAccessibilityService): Bitmap {
        val latch = CountDownLatch(1)
        val bitmapRef = AtomicReference<Bitmap?>(null)
        val errorRef = AtomicReference<String?>(null)
        val executor = Executor { r -> Thread(r, "scriptwisp-shot").start() }
        svc.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    try {
                        val buffer = screenshot.hardwareBuffer
                        val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        bitmapRef.set(wrapped?.copy(Bitmap.Config.ARGB_8888, false))
                        buffer.close()
                    } catch (e: Exception) {
                        errorRef.set(e.message ?: e.javaClass.simpleName)
                    }
                    latch.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    errorRef.set("errorCode=$errorCode")
                    latch.countDown()
                }
            }
        )
        if (!latch.await(8, TimeUnit.SECONDS)) throw StepException("截图超时")
        return bitmapRef.get() ?: throw StepException("截图失败: ${errorRef.get() ?: "未知原因"}")
    }

    // ------------------------------------------------------------ 避让与暂停控制

    /**
     * 悬浮条避让：needHide 为真且悬浮条当前可见时，先同步隐藏并等窗口真正消失，再执行 block；
     * block 结束后稍等片刻再恢复悬浮条（避免手势还没被系统消费完就弹出遮挡）。
     */
    private inline fun <T> avoidingOverlay(needHide: () -> Boolean, holdMs: Long = 140, block: () -> T): T {
        var hide = false
        try {
            hide = needHide() && FloatingOverlay.hideForAvoid()
        } catch (_: Exception) {
            hide = false
        }
        if (hide) {
            try {
                Thread.sleep(holdMs)
            } catch (e: InterruptedException) {
                FloatingOverlay.restoreAfterAvoid()
                throw CancelledException()
            }
        }
        try {
            return block()
        } finally {
            if (hide) {
                try {
                    Thread.sleep(70)
                } catch (_: InterruptedException) {
                }
                FloatingOverlay.restoreAfterAvoid()
            }
        }
    }

    /** 在 [-j, j] 内取一个随机整数偏移（用于点击/滑动落点与按住时长）；j<=0 时返回 0。 */
    private fun jitterDelta(j: Int): Int = if (j <= 0) 0 else Random.nextInt(-j, j + 1)

    private fun screenW(): Int = context.resources.displayMetrics.widthPixels

    private fun screenH(): Int = context.resources.displayMetrics.heightPixels

    private fun checkControl() {
        if (cancelled.get()) throw CancelledException()
        if (paused.get()) checkPaused()
    }

    /** 暂停时原地阻塞（每 50ms 醒来检查一次是否停止/恢复）。 */
    private fun checkPaused() {
        if (!paused.get()) return
        while (paused.get()) {
            if (cancelled.get()) throw CancelledException()
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                throw CancelledException()
            }
        }
    }

    // --------------------------------------------------------------------- helpers

    private fun requireService(): AutoAccessibilityService =
        AutoAccessibilityService.instance ?: throw StepException("无障碍服务未开启")

    /** 防误触：脚本声明了 targetPackage 时，操作前必须确认前台就是目标应用。 */
    private fun ensureForeground(svc: AutoAccessibilityService) {
        val target = targetPackage ?: return
        val current = svc.rootInActiveWindow?.packageName?.toString()
        if (current != target) {
            throw TargetMissingException("前台应用是 ${current ?: "未知"}，不是目标 $target（防误触，未执行操作；可先切回目标应用，或把脚本的 targetPackage 留空）")
        }
    }

    private fun sleepChecked(ms: Long) {
        var remaining = ms
        var last = SystemClock.elapsedRealtime()
        while (remaining > 0) {
            if (cancelled.get()) throw CancelledException()
            if (paused.get()) {
                checkPaused()
                last = SystemClock.elapsedRealtime()
                continue
            }
            val chunk = minOf(remaining, 80L)
            try {
                Thread.sleep(chunk)
            } catch (e: InterruptedException) {
                throw CancelledException()
            }
            val now = SystemClock.elapsedRealtime()
            remaining -= (now - last)
            last = now
        }
    }
}
