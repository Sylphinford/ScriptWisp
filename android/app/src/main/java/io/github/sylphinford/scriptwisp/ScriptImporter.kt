package io.github.sylphinford.scriptwisp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.sylphinford.scriptwisp.model.ScriptMeta
import io.github.sylphinford.scriptwisp.model.ScriptParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

sealed class ImportOutcome {
    data class Imported(val meta: ScriptMeta, val replaced: Boolean) : ImportOutcome()
    data class Duplicate(val id: String, val existingName: String) : ImportOutcome()
    data class Invalid(val reason: String) : ImportOutcome()
}

sealed class ParsedScript {
    data class Valid(val json: JSONObject, val normalized: String, val id: String, val name: String) : ParsedScript()
    data class Invalid(val reason: String) : ParsedScript()
}

sealed class EditOutcome {
    /** previousId 非空表示保存时改了 id（原 id 的设置已迁移到新 id）。 */
    data class Saved(val meta: ScriptMeta, val previousId: String?) : EditOutcome()
    data class Invalid(val reason: String) : EditOutcome()
}

/** 其他 App「分享 → ScriptWisp」进来的内容，由 MainActivity 写入、Compose 消费。 */
object ImportBus {
    var sharedText by mutableStateOf<String?>(null)
    var sharedUri by mutableStateOf<String?>(null)
}

/**
 * 手机端脚本导入：文件选择 / 剪贴板 / 分享 都走这里。
 * 校验规则与 PC 端 `swisp validate` 保持同一套契约（capabilities.json）。
 */
object ScriptImporter {
    private const val MAX_BYTES = 512 * 1024
    private val ID_RE = Regex("^[a-z0-9][a-z0-9_-]*$")
    private val KEY_RE = Regex("^[a-z_][a-z0-9_]*$")
    private val SELECTOR_BY = listOf("id", "idContains", "text", "textContains", "desc", "descContains", "clickableDesc", "className")
    private val SETTING_TYPES = setOf("text", "number", "switch", "select", "secret")

    /** 允许 AI 回复里夹带说明文字 / ```json 代码块：截取第一个 { 到最后一个 }。 */
    fun extractJson(raw: String): String? {
        val text = raw.trim()
        if (text.startsWith("{") && text.endsWith("}")) return text
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        return if (start >= 0 && end > start) text.substring(start, end + 1) else null
    }

    private fun loadOpNames(context: Context): Set<String> = try {
        val raw = context.assets.open("capabilities.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = JSONObject(raw).optJSONArray("ops")
        val set = HashSet<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotEmpty() }?.let { set.add(it) }
            }
        }
        set
    } catch (e: Exception) {
        emptySet()
    }

    private fun validate(root: JSONObject, ops: Set<String>): String? {
        if (root.optInt("schemaVersion", -1) != 1) return "schemaVersion 必须为 1"
        val id = root.opt("id") as? String ?: return "缺少 id"
        if (!ID_RE.matches(id)) return "id 只能用小写字母/数字/中划线/下划线，如 my-flow"
        val name = root.opt("name") as? String
        if (name.isNullOrBlank()) return "缺少 name"
        val steps = root.optJSONArray("steps") ?: return "缺少 steps 数组"
        if (steps.length() == 0) return "steps 不能为空"
        root.optJSONArray("settings")?.let { arr ->
            validateSettings(arr)?.let { return it }
        }
        if (root.has("recovery") && !root.isNull("recovery")) {
            val rec = root.optJSONObject("recovery") ?: return "recovery 必须是对象 {maxAttempts?, settleMs?, handlers?, fallback?}"
            validateRecovery(rec, ops)?.let { return it }
        }
        validateSteps(steps, ops, "steps", 0)?.let { return it }
        return null
    }

    private fun validateRecovery(rec: JSONObject, ops: Set<String>): String? {
        if (rec.has("maxAttempts")) {
            val v = rec.opt("maxAttempts")
            if (v !is Number || v is Boolean || v.toDouble() != v.toLong().toDouble() || v.toLong() !in 0..5) {
                return "recovery.maxAttempts 必须是 0~5 的整数"
            }
        }
        if (rec.has("settleMs")) {
            val v = rec.opt("settleMs")
            if (v !is Number || v is Boolean || v.toDouble() != v.toLong().toDouble() || v.toLong() !in 0..5000) {
                return "recovery.settleMs 必须是 0~5000 的整数（毫秒）"
            }
        }
        var hasRule = false
        if (rec.has("handlers")) {
            val handlers = rec.optJSONArray("handlers") ?: return "recovery.handlers 必须是数组 [{screen, steps}]"
            for (i in 0 until handlers.length()) {
                val hp = "recovery.handlers[$i]"
                val h = handlers.optJSONObject(i) ?: return "$hp 必须是对象 {screen, steps}"
                hasRule = true
                val screen = h.optJSONObject("screen") ?: return "$hp 缺少 screen 选择器"
                validateSelector(screen, "$hp.screen")?.let { return it }
                val steps = h.optJSONArray("steps")
                if (steps == null || steps.length() == 0) return "$hp.steps 必须是非空步骤数组"
                validateSteps(steps, ops, "$hp.steps", 1)?.let { return it }
            }
        }
        if (rec.has("fallback")) {
            val fb = rec.optJSONArray("fallback")
            if (fb == null || fb.length() == 0) return "recovery.fallback 必须是非空步骤数组"
            hasRule = true
            validateSteps(fb, ops, "recovery.fallback", 1)?.let { return it }
        }
        if (!hasRule) return "recovery 至少要有一个 handler 或 fallback，否则无法恢复"
        return null
    }

    private fun validateSettings(arr: JSONArray): String? {
        val keys = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: return "settings[$i] 必须是对象"
            val key = o.optString("key")
            if (!KEY_RE.matches(key)) return "settings[$i].key 需小写字母/下划线开头（如 phone）"
            if (!keys.add(key)) return "settings 里 key 重复：$key"
            if (o.optString("label").isBlank()) return "settings[$i] 缺少 label"
            val type = o.optString("type")
            if (type !in SETTING_TYPES) return "settings[$i]（$key）type 不支持：$type"
            if (type == "select" && (o.optJSONArray("options")?.length() ?: 0) == 0) {
                return "settings[$i]（$key）是 select，options 不能为空"
            }
        }
        return null
    }

    private fun validateSteps(steps: JSONArray, ops: Set<String>, path: String, depth: Int): String? {
        // 引擎与 CLI 均不限层数（递归执行）；这里保留宽松上限仅防病态 JSON（loop/if/waitAny 嵌套 20 层足够）
        if (depth > 20) return "$path 嵌套过深"
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: return "$path[$i] 必须是对象"
            val op = step.optString("op")
            if (op.isEmpty()) return "$path[$i] 缺少 op"
            if (ops.isNotEmpty() && op !in ops) return "$path[$i] 不支持的 op：$op"
            if (op == "launch" && step.optString("package").isEmpty()) return "$path[$i] launch 缺少 package"
            if (op == "tap" && step.optJSONObject("selector") == null && !(step.has("x") && step.has("y"))) {
                return "$path[$i] tap 需要 selector 或 x、y"
            }
            step.optJSONObject("selector")?.let { sel ->
                validateSelector(sel, "$path[$i].selector")?.let { return it }
            }
            if (op == "if") {
                val then = step.optJSONArray("then") ?: return "$path[$i] if 缺少 then"
                validateSteps(then, ops, "$path[$i].then", depth + 1)?.let { return it }
                step.optJSONArray("else")?.let { elseArr ->
                    validateSteps(elseArr, ops, "$path[$i].else", depth + 1)?.let { return it }
                }
            }
            if (op == "loop") {
                val inner = step.optJSONArray("steps") ?: return "$path[$i] loop 缺少 steps"
                validateSteps(inner, ops, "$path[$i].steps", depth + 1)?.let { return it }
                step.optJSONObject("until")?.let { sel ->
                    validateSelector(sel, "$path[$i].until")?.let { return it }
                }
                step.optJSONObject("whileExists")?.let { sel ->
                    validateSelector(sel, "$path[$i].whileExists")?.let { return it }
                }
                if (step.has("whileWhen") && step.optString("whileWhen").isBlank()) {
                    return "$path[$i].whileWhen 必须是非空条件"
                }
            }
            if (op == "read") {
                val sel = step.optJSONObject("selector") ?: return "$path[$i] read 缺少 selector"
                validateSelector(sel, "$path[$i].selector")?.let { return it }
                if (step.optString("var").isBlank()) return "$path[$i].read 缺少 var"
                val prop = step.optString("prop", "text")
                if (prop != "text" && prop != "desc") return "$path[$i].read.prop 只能是 text 或 desc"
            }
            if (op == "counter") {
                if (step.optString("name").isBlank()) return "$path[$i].counter 缺少 name"
                if (!step.has("add") && !step.has("set")) return "$path[$i].counter 需要 add 或 set"
            }
            if (op == "waitAny") {
                val cases = step.optJSONArray("cases") ?: return "$path[$i] waitAny 缺少 cases"
                if (cases.length() == 0) return "$path[$i] waitAny.cases 不能为空"
                for (ci in 0 until cases.length()) {
                    val case = cases.optJSONObject(ci) ?: return "$path[$i].cases[$ci] 必须是对象"
                    val sel = case.optJSONObject("selector") ?: return "$path[$i].cases[$ci] 缺少 selector"
                    validateSelector(sel, "$path[$i].cases[$ci].selector")?.let { return it }
                    val caseSteps = case.optJSONArray("steps") ?: return "$path[$i].cases[$ci] 缺少 steps"
                    validateSteps(caseSteps, ops, "$path[$i].cases[$ci].steps", depth + 1)?.let { return it }
                }
            }
        }
        return null
    }

    private fun validateSelector(sel: JSONObject, path: String): String? {
        val by = sel.optString("by")
        if (by !in SELECTOR_BY) return "$path.by 必须是 ${SELECTOR_BY.joinToString("/")}"
        if (sel.optString("value").isEmpty() && by != "clickableDesc") return "$path.value 不能为空"
        if (by == "id") {
            val v = sel.optString("value")
            if (!v.contains("{{") && !Regex("^(?:[A-Za-z0-9_.]+)?:id/\\S+$").matches(v)) {
                return "$path.value 需为完整\"包名:id/name\"，或省略包名的短写 \":id/name\"（跨包/跨分身匹配）"
            }
        }
        sel.optJSONArray("region")?.let { r -> if (r.length() != 4) return "$path.region 必须是 [x1,y1,x2,y2]" }
        if (sel.has("package") && !sel.isNull("package")) {
            val pkg = sel.opt("package")
            if (pkg !is String || pkg.isBlank()) return "$path.package 必须是非空字符串（包名，如 com.demo.app）"
        }
        return null
    }

    /** 解析 + 按契约校验一段脚本文本（导入与编辑 JSON 共用同一套规则）。 */
    fun parseAndValidate(context: Context, rawText: String): ParsedScript {
        if (rawText.isBlank()) return ParsedScript.Invalid("内容为空")
        if (rawText.length > MAX_BYTES) return ParsedScript.Invalid("脚本内容过大（超过 512KB）")
        val jsonText = extractJson(rawText)
            ?: return ParsedScript.Invalid("没有找到 JSON 对象（需要以 { 开头、} 结尾的脚本内容）")
        val root = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            // org.json 的报错会附带整段输入（"... of {全部JSON}"），这里只保留位置说明，避免界面被刷屏
            val detail = (e.message ?: "格式错误").substringBefore(" of {").let {
                if (it.length > 160) it.take(157) + "…" else it
            }
            return ParsedScript.Invalid("JSON 解析失败：$detail")
        }
        validate(root, loadOpNames(context))?.let { return ParsedScript.Invalid(it) }
        return ParsedScript.Valid(
            json = root,
            normalized = root.toString(2) + "\n",
            id = root.getString("id"),
            name = root.getString("name"),
        )
    }

    fun importText(context: Context, rawText: String, overwrite: Boolean = false): ImportOutcome {
        val parsed = when (val p = parseAndValidate(context, rawText)) {
            is ParsedScript.Valid -> p
            is ParsedScript.Invalid -> return ImportOutcome.Invalid(p.reason)
        }

        val id = parsed.id
        val target = File(ScriptStore.scriptsDir(context), "$id.json")
        if (target.exists() && !overwrite) {
            val existingName = try {
                JSONObject(target.readText(Charsets.UTF_8)).optString("name", id)
            } catch (e: Exception) {
                id
            }
            return ImportOutcome.Duplicate(id, existingName)
        }
        val replaced = target.exists()
        return try {
            ScriptStore.writeRaw(target, parsed.normalized)
            ImportOutcome.Imported(ScriptParser.parse(target), replaced)
        } catch (e: Exception) {
            ImportOutcome.Invalid("写入失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 保存「编辑 JSON」的结果：校验通过才落盘；改了 id 时同步处理文件名与设置迁移。
     * 文件名遵循 <id>.json 约定时随 id 改名；用户自己起的文件名（如推送的 my-flow.json）保持不变。
     */
    fun saveEdit(context: Context, file: File, rawText: String): EditOutcome {
        val parsed = when (val p = parseAndValidate(context, rawText)) {
            is ParsedScript.Valid -> p
            is ParsedScript.Invalid -> return EditOutcome.Invalid(p.reason)
        }
        val oldId = try {
            JSONObject(file.readText(Charsets.UTF_8)).optString("id", file.nameWithoutExtension)
        } catch (e: Exception) {
            file.nameWithoutExtension
        }
        val conflict = ScriptStore.loadAll(context).firstOrNull {
            it.file.absolutePath != file.absolutePath && it.script?.id == parsed.id
        }
        if (conflict != null) {
            return EditOutcome.Invalid("脚本 id「${parsed.id}」已被 ${conflict.file.name} 使用，请换一个 id")
        }
        val followsConvention = oldId.isNotEmpty() && file.nameWithoutExtension == oldId
        val target = if (parsed.id != oldId && followsConvention) {
            File(ScriptStore.scriptsDir(context), "${parsed.id}.json")
        } else {
            file
        }
        if (target.absolutePath != file.absolutePath && target.exists()) {
            return EditOutcome.Invalid("文件 ${target.name} 已存在，无法改名为新 id")
        }
        return try {
            ScriptStore.writeRaw(target, parsed.normalized)
            if (target.absolutePath != file.absolutePath) file.delete()
            val idChanged = oldId.isNotEmpty() && oldId != parsed.id
            if (idChanged) SettingsStore.migrate(context, oldId, parsed.id)
            EditOutcome.Saved(ScriptParser.parse(target), if (idChanged) oldId else null)
        } catch (e: Exception) {
            EditOutcome.Invalid("保存失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
