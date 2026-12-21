package io.github.sylphinford.scriptwisp

import android.content.Context
import org.json.JSONObject

/** 记住每个脚本上次通过界面填写的设置值。 */
object SettingsStore {
    private const val PREFS = "scriptwisp_settings"

    fun load(context: Context, scriptId: String): Map<String, Any?> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(scriptId, null)
            ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, Any?>()
            for (key in obj.keys()) {
                val value = obj.opt(key)
                out[key] = if (value == null || value == JSONObject.NULL) null else value
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun save(context: Context, scriptId: String, vars: Map<String, Any?>) {
        val obj = JSONObject()
        for ((key, value) in vars) {
            when (value) {
                null -> obj.put(key, JSONObject.NULL)
                is String, is Number, is Boolean -> obj.put(key, value)
                else -> obj.put(key, value.toString())
            }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(scriptId, obj.toString())
            .apply()
    }

    /** 删除脚本时清掉它记住的设置。 */
    fun clear(context: Context, scriptId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(scriptId).apply()
    }

    /** 脚本 id 改名后把记住的设置迁到新 id（目标已有值时不覆盖旧值）。 */
    fun migrate(context: Context, fromId: String, toId: String) {
        if (fromId == toId || fromId.isEmpty() || toId.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(fromId, null) ?: return
        val editor = prefs.edit().remove(fromId)
        if (!prefs.contains(toId)) editor.putString(toId, raw)
        editor.apply()
    }
}
