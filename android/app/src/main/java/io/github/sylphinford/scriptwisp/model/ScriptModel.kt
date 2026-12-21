package io.github.sylphinford.scriptwisp.model

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SettingOption(val value: Any, val label: String)

data class ScriptSetting(
    val key: String,
    val label: String,
    val type: String,
    val required: Boolean = false,
    val defaultValue: Any? = null,
    val min: Double? = null,
    val max: Double? = null,
    val options: List<SettingOption> = emptyList(),
    val advanced: Boolean = false,
    val placeholder: String? = null,
    val help: String? = null,
)

data class ScriptMeta(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val targetPackage: String?,
    val settings: List<ScriptSetting>,
    val steps: JSONArray,
    /** 可选顶层 recovery：目标缺失/前台不符时的自检恢复规则（handlers + fallback）。 */
    val recovery: JSONObject? = null,
    val file: File,
)

data class LoadedScript(
    val file: File,
    val script: ScriptMeta? = null,
    val error: String? = null,
)

object ScriptParser {
    fun parse(file: File): ScriptMeta {
        val root = JSONObject(file.readText(Charsets.UTF_8))

        val settings = ArrayList<ScriptSetting>()
        root.optJSONArray("settings")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val opts = ArrayList<SettingOption>()
                o.optJSONArray("options")?.let { oa ->
                    for (j in 0 until oa.length()) {
                        val oo = oa.getJSONObject(j)
                        val value = oo.opt("value") ?: ""
                        opts.add(SettingOption(value, oo.optString("label", value.toString())))
                    }
                }
                settings.add(
                    ScriptSetting(
                        key = o.getString("key"),
                        label = o.optString("label", o.getString("key")),
                        type = o.optString("type", "text"),
                        required = o.optBoolean("required", false),
                        defaultValue = if (o.has("default")) o.opt("default") else null,
                        min = if (o.has("min")) o.optDouble("min") else null,
                        max = if (o.has("max")) o.optDouble("max") else null,
                        options = opts,
                        advanced = o.optBoolean("advanced", false),
                        placeholder = o.optString("placeholder").ifEmpty { null },
                        help = o.optString("help").ifEmpty { null },
                    )
                )
            }
        }

        return ScriptMeta(
            id = root.optString("id", file.nameWithoutExtension),
            name = root.optString("name", file.nameWithoutExtension),
            category = root.optString("category", "未分类").ifEmpty { "未分类" },
            description = root.optString("description"),
            targetPackage = root.optString("targetPackage").ifEmpty { null },
            settings = settings,
            steps = root.optJSONArray("steps") ?: JSONArray(),
            recovery = root.optJSONObject("recovery"),
            file = file,
        )
    }

    /** 按设置 schema 取默认值（用于没有界面时的直接调用） */
    fun defaultVars(script: ScriptMeta): Map<String, Any?> {
        val vars = LinkedHashMap<String, Any?>()
        script.settings.forEach { vars[it.key] = it.defaultValue }
        return vars
    }
}
