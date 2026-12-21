package io.github.sylphinford.scriptwisp

import android.content.Context
import io.github.sylphinford.scriptwisp.model.LoadedScript
import io.github.sylphinford.scriptwisp.model.ScriptParser
import org.json.JSONObject
import java.io.File

object ScriptStore {
    private const val DIR_NAME = "scripts"

    /**
     * 脚本目录：/sdcard/Android/data/io.github.sylphinford.scriptwisp/files/scripts
     * 属于应用专属外部目录，adb push 可写，App 读取无需存储权限。
     */
    fun scriptsDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: File(context.filesDir, "external")
        return File(base, DIR_NAME).apply { mkdirs() }
    }

    fun shotsDir(context: Context): File {
        val base = context.getExternalFilesDir("shots") ?: File(context.filesDir, "shots")
        return base.apply { mkdirs() }
    }

    fun loadAll(context: Context): List<LoadedScript> {
        val files = scriptsDir(context).listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.sortedBy { it.name }.map { file ->
            try {
                LoadedScript(file, ScriptParser.parse(file), null)
            } catch (e: Exception) {
                LoadedScript(file, null, shortError(e))
            }
        }
    }

    /** 解析报错可能附带整段 JSON（org.json 的 "... of {全部JSON}"），界面只留前面的位置说明。 */
    private fun shortError(e: Exception): String {
        val detail = (e.message ?: e.javaClass.simpleName).substringBefore(" of {")
        return if (detail.length > 120) detail.take(117) + "…" else detail
    }

    fun findById(context: Context, id: String): LoadedScript? =
        loadAll(context).firstOrNull { it.script?.id == id }

    /** 首次使用：把内置示例脚本（assets/samples 下的 json）复制进脚本目录；已存在的同名脚本跳过。 */
    fun importSamples(context: Context): Pair<Int, Int> {
        val names = try {
            context.assets.list("samples")?.toList().orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        var imported = 0
        var skipped = 0
        for (name in names.filter { it.endsWith(".json") }) {
            val bytes = try {
                context.assets.open("samples/$name").use { it.readBytes() }
            } catch (e: Exception) {
                continue
            }
            val id = try {
                org.json.JSONObject(String(bytes, Charsets.UTF_8)).optString("id")
            } catch (e: Exception) {
                ""
            }
            if (id.isEmpty()) continue
            val target = File(scriptsDir(context), "$id.json")
            if (target.exists()) {
                skipped++
                continue
            }
            target.writeBytes(bytes)
            imported++
        }
        return imported to skipped
    }

    // ------------------------------------------------------------------ 文件管理

    fun readRaw(file: File): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (e: Exception) {
        null
    }

    /** 原子写：先写隐藏临时文件再整体替换，写入中途失败不会把原脚本写坏。 */
    fun writeRaw(file: File, text: String) {
        val parent = file.parentFile ?: throw IllegalStateException("脚本目录不可用")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "." + file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    /** 只改 JSON 顶层某个字段（name / category），保留其余字段与步骤；返回错误信息或 null。 */
    fun updateField(file: File, key: String, value: String): String? = try {
        val root = JSONObject(file.readText(Charsets.UTF_8))
        root.put(key, value)
        writeRaw(file, root.toString(2) + "\n")
        null
    } catch (e: Exception) {
        "写入失败：${e.message ?: e.javaClass.simpleName}"
    }

    /** 删除脚本文件，并清掉它记住的设置。 */
    fun delete(context: Context, file: File, scriptId: String?): Boolean {
        val ok = try {
            !file.exists() || file.delete()
        } catch (e: Exception) {
            false
        }
        if (ok && !scriptId.isNullOrEmpty()) SettingsStore.clear(context, scriptId)
        return ok
    }

    /** 复制一份脚本：新 id 为 <id>-copy / <id>-copy2 …，名称加「(副本)」。 */
    fun duplicate(context: Context, loaded: LoadedScript): LoadedScript? {
        val raw = readRaw(loaded.file) ?: return null
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return null
        }
        val baseId = root.optString("id", loaded.file.nameWithoutExtension)
            .ifBlank { loaded.file.nameWithoutExtension }
        val dir = scriptsDir(context)
        val taken = loadAll(context).mapNotNull { it.script?.id }.toMutableSet()
        var n = 1
        var newId: String
        while (true) {
            newId = if (n == 1) "$baseId-copy" else "$baseId-copy$n"
            if (newId !in taken && !File(dir, "$newId.json").exists()) break
            n++
        }
        val baseName = root.optString("name", baseId).ifBlank { baseId }
        root.put("id", newId)
        root.put("name", "$baseName (副本)")
        val target = File(dir, "$newId.json")
        return try {
            writeRaw(target, root.toString(2) + "\n")
            LoadedScript(target, ScriptParser.parse(target), null)
        } catch (e: Exception) {
            null
        }
    }
}
