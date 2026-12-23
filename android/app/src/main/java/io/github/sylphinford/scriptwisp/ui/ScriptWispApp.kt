package io.github.sylphinford.scriptwisp.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import io.github.sylphinford.scriptwisp.EditOutcome
import io.github.sylphinford.scriptwisp.ImportBus
import io.github.sylphinford.scriptwisp.ImportOutcome
import io.github.sylphinford.scriptwisp.R
import io.github.sylphinford.scriptwisp.ScriptImporter
import io.github.sylphinford.scriptwisp.ScriptStore
import io.github.sylphinford.scriptwisp.SettingsStore
import io.github.sylphinford.scriptwisp.alerts.RunAlerts
import io.github.sylphinford.scriptwisp.engine.RunCoordinator
import io.github.sylphinford.scriptwisp.engine.RunLog
import io.github.sylphinford.scriptwisp.engine.RunState
import io.github.sylphinford.scriptwisp.engine.TemplateEval
import io.github.sylphinford.scriptwisp.model.LoadedScript
import io.github.sylphinford.scriptwisp.overlay.FloatingOverlay
import io.github.sylphinford.scriptwisp.model.ScriptMeta
import io.github.sylphinford.scriptwisp.service.AutoAccessibilityService
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class PendingOverwrite(val raw: String, val id: String, val existingName: String)

private fun readUriText(context: Context, uri: Uri): String? = try {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val bytes = input.readBytes()
        if (bytes.size > 512 * 1024) null else String(bytes, Charsets.UTF_8)
    }
} catch (e: Exception) {
    null
}

private fun readClipboardText(context: Context): String = try {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = manager.primaryClip
    if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(context)?.toString().orEmpty() else ""
} catch (e: Exception) {
    ""
}

@Composable
fun ScriptWispApp() {
    val context = LocalContext.current
    var scripts by remember { mutableStateOf<List<LoadedScript>>(emptyList()) }
    var accessibilityOn by remember { mutableStateOf(AutoAccessibilityService.instance != null) }
    var pendingScript by remember { mutableStateOf<ScriptMeta?>(null) }
    var showRun by remember { mutableStateOf(false) }
    var showPaste by remember { mutableStateOf(false) }
    var pasteInitial by remember { mutableStateOf("") }
    var showPushHelp by remember { mutableStateOf(false) }
    var pendingOverwrite by remember { mutableStateOf<PendingOverwrite?>(null) }
    var editingScript by remember { mutableStateOf<LoadedScript?>(null) }
    var editInitial by remember { mutableStateOf("") }
    var renamingScript by remember { mutableStateOf<LoadedScript?>(null) }
    var categorizingScript by remember { mutableStateOf<LoadedScript?>(null) }
    var deletingScript by remember { mutableStateOf<LoadedScript?>(null) }
    var overlayOn by remember { mutableStateOf(FloatingOverlay.isActive()) }
    var pendingOverlayStart by remember { mutableStateOf(false) }

    val reload = {
        scripts = ScriptStore.loadAll(context)
        accessibilityOn = AutoAccessibilityService.instance != null
        overlayOn = FloatingOverlay.isActive()
    }
    val toast: (String) -> Unit = { msg ->
        Toast.makeText(context.applicationContext, msg, Toast.LENGTH_LONG).show()
    }
    val handleImport: (String) -> Unit = { raw ->
        when (val outcome = ScriptImporter.importText(context, raw)) {
            is ImportOutcome.Imported -> {
                reload()
                toast("已导入：${outcome.meta.name}" + if (outcome.replaced) "（已覆盖同名脚本）" else "")
            }

            is ImportOutcome.Duplicate -> pendingOverwrite = PendingOverwrite(raw, outcome.id, outcome.existingName)
            is ImportOutcome.Invalid -> toast("导入失败：${outcome.reason}")
        }
    }
    val importSamples: () -> Unit = {
        val (added, skipped) = ScriptStore.importSamples(context)
        reload()
        toast(
            when {
                added == 0 && skipped == 0 -> "没有可导入的示例"
                skipped > 0 -> "已导入 $added 个示例，跳过 $skipped 个已存在"
                else -> "已导入 $added 个示例脚本"
            }
        )
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = readUriText(context, uri)
            if (text == null) toast("读取文件失败（需要 UTF-8 的 .json 文本，且不超过 512KB）") else handleImport(text)
        }
    }
    val openPaste: () -> Unit = {
        pasteInitial = readClipboardText(context)
        showPaste = true
    }
    val toggleOverlay: () -> Unit = {
        if (FloatingOverlay.isActive()) {
            FloatingOverlay.disable(context)
            reload()
        } else if (!Settings.canDrawOverlays(context)) {
            pendingOverlayStart = true
            toast("请允许 ScriptWisp 的「显示悬浮窗」权限，返回后自动开启")
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                toast("无法打开悬浮窗权限设置：${e.message}")
            }
        } else if (FloatingOverlay.enable(context)) {
            reload()
            toast("悬浮条已开启：切到桌面或其他应用，屏幕边缘会有个小把手")
        } else {
            toast("开启悬浮条失败（请检查「显示悬浮窗」权限）")
        }
    }

    var askedNotif by remember { mutableStateOf(false) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val resumeTick = UiSignals.resumeTick
    LaunchedEffect(resumeTick) {
        if (pendingOverlayStart && Settings.canDrawOverlays(context)) {
            pendingOverlayStart = false
            if (FloatingOverlay.enable(context)) {
                toast("悬浮条已开启：切到桌面或其他应用，屏幕边缘会有个小把手")
            } else {
                toast("开启悬浮条失败（请检查「显示悬浮窗」权限）")
            }
        }
        reload()
        if (!askedNotif && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotif = true
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // 其他 App「分享 → ScriptWisp」进来的文本或 .json 文件
    val sharedText = ImportBus.sharedText
    val sharedUri = ImportBus.sharedUri
    LaunchedEffect(sharedText, sharedUri) {
        val text = sharedText
        if (text != null) {
            ImportBus.sharedText = null
            handleImport(text)
        } else {
            val uriStr = sharedUri
            if (uriStr != null) {
                ImportBus.sharedUri = null
                val fromUri = readUriText(context, Uri.parse(uriStr))
                if (fromUri == null) toast("读取分享的文件失败") else handleImport(fromUri)
            }
        }
    }

    // 悬浮条点脚本但必填设置没填过：返回 App 自动弹出该脚本的设置表单
    val openSettingsRequest = UiSignals.openSettingsRequest
    LaunchedEffect(openSettingsRequest) {
        val req = openSettingsRequest ?: return@LaunchedEffect
        UiSignals.openSettingsRequest = null
        val fresh = ScriptStore.loadAll(context)
        scripts = fresh
        overlayOn = FloatingOverlay.isActive()
        val script = fresh.firstOrNull { it.script?.id == req.scriptId }?.script
        when {
            script == null -> toast("找不到脚本：${req.scriptId}")
            RunCoordinator.isRunning -> toast("已有脚本在运行")
            else -> {
                showRun = false
                pendingScript = script
            }
        }
    }

    // 轮询无障碍服务连接状态（用 Handler 定时，不依赖 Compose 的帧时钟/协程 delay）
    DisposableEffect(Unit) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val ticker = object : Runnable {
            override fun run() {
                accessibilityOn = AutoAccessibilityService.instance != null
                overlayOn = FloatingOverlay.isActive()
                handler.postDelayed(this, 800)
            }
        }
        handler.post(ticker)
        onDispose { handler.removeCallbacks(ticker) }
    }

    // 卡片「管理」菜单：编辑 JSON / 重命名 / 改分类 / 创建副本 / 分享导出 / 删除
    val isBusy: (String?) -> Boolean = { id ->
        id != null && RunCoordinator.isRunning && RunCoordinator.currentScriptId == id
    }
    val handleAction: (LoadedScript, ScriptAction) -> Unit = { loaded, action ->
        val script = loaded.script
        when (action) {
            ScriptAction.EDIT, ScriptAction.RENAME, ScriptAction.CATEGORY -> {
                if (isBusy(script?.id)) {
                    toast("脚本正在运行，请先停止再操作")
                } else when (action) {
                    ScriptAction.EDIT -> {
                        val raw = ScriptStore.readRaw(loaded.file)
                        if (raw == null) {
                            toast("读取文件失败：${loaded.file.name}")
                        } else {
                            editInitial = raw
                            editingScript = loaded
                        }
                    }

                    ScriptAction.RENAME -> renamingScript = loaded
                    else -> categorizingScript = loaded
                }
            }

            ScriptAction.DUPLICATE -> {
                val out = ScriptStore.duplicate(context, loaded)
                if (out == null) {
                    toast("创建副本失败：${loaded.file.name}")
                } else {
                    reload()
                    toast("已创建副本：${out.script?.name ?: out.file.name}（${out.file.name}）")
                }
            }

            ScriptAction.SHARE -> {
                val raw = ScriptStore.readRaw(loaded.file)
                if (raw == null) {
                    toast("读取文件失败：${loaded.file.name}")
                } else {
                    try {
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, script?.name ?: loaded.file.name)
                            .putExtra(Intent.EXTRA_TEXT, raw)
                        context.startActivity(
                            Intent.createChooser(send, "分享脚本 JSON").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (e: Exception) {
                        toast("没有可用的分享应用")
                    }
                }
            }

            ScriptAction.DELETE -> {
                if (isBusy(script?.id)) toast("脚本正在运行，请先停止再操作") else deletingScript = loaded
            }
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        if (showRun) {
            RunScreen(onBack = {
                showRun = false
                reload()
            })
        } else {
            HomeScreen(
                scripts = scripts,
                accessibilityOn = accessibilityOn,
                overlayOn = overlayOn,
                onToggleOverlay = toggleOverlay,
                onRefresh = reload,
                onOpenAccessibility = {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                },
                onImportSamples = importSamples,
                onPickFile = {
                    try {
                        filePicker.launch(arrayOf("*/*"))
                    } catch (e: Exception) {
                        toast("系统没有可用的文件选择器")
                    }
                },
                onPaste = openPaste,
                onShowPushHelp = { showPushHelp = true },
                onRunClick = { script ->
                    if (script.settings.isEmpty()) {
                        RunCoordinator.start(context, script, emptyMap())
                        showRun = true
                    } else {
                        pendingScript = script
                    }
                },
                onManage = handleAction,
            )
        }
    }

    pendingScript?.let { script ->
        SettingsDialog(
            script = script,
            onDismiss = { pendingScript = null },
            onRun = { vars ->
                pendingScript = null
                SettingsStore.save(context, script.id, vars)
                RunCoordinator.start(context, script, vars)
                showRun = true
            },
        )
    }

    if (showPaste) {
        PasteImportDialog(
            initialText = pasteInitial,
            onDismiss = { showPaste = false },
            onImport = { text ->
                showPaste = false
                handleImport(text)
            },
        )
    }

    if (showPushHelp) {
        PushHelpDialog(
            scriptsDir = ScriptStore.scriptsDir(context).absolutePath,
            onDismiss = { showPushHelp = false },
            toast = toast,
        )
    }

    pendingOverwrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { pendingOverwrite = null },
            title = { Text("已存在同名脚本") },
            text = { Text("脚本 id「${pending.id}」已存在（${pending.existingName}）。覆盖后原脚本会被替换，是否继续？") },
            confirmButton = {
                TextButton(onClick = {
                    pendingOverwrite = null
                    when (val out = ScriptImporter.importText(context, pending.raw, overwrite = true)) {
                        is ImportOutcome.Imported -> {
                            reload()
                            toast("已覆盖：${out.meta.name}")
                        }

                        is ImportOutcome.Invalid -> toast("导入失败：${out.reason}")
                        else -> toast("导入失败")
                    }
                }) { Text("覆盖") }
            },
            dismissButton = { TextButton(onClick = { pendingOverwrite = null }) { Text("取消") } },
        )
    }

    editingScript?.let { loaded ->
        EditJsonDialog(
            file = loaded.file,
            initialText = editInitial,
            onDismiss = { editingScript = null },
            onSave = { raw ->
                when (val out = ScriptImporter.saveEdit(context, loaded.file, raw)) {
                    is EditOutcome.Saved -> {
                        editingScript = null
                        reload()
                        toast(
                            "已保存：${out.meta.name}" +
                                (out.previousId?.let { "（id 已从 $it 改为 ${out.meta.id}）" } ?: "")
                        )
                        null
                    }

                    is EditOutcome.Invalid -> out.reason
                }
            },
        )
    }

    renamingScript?.let { loaded ->
        loaded.script?.let { script ->
            FieldDialog(
                title = "重命名脚本",
                label = "显示名称",
                initial = script.name,
                hint = "只修改显示名称，脚本 id（${script.id}）和文件名不变；要改 id 请用「编辑 JSON」。",
                suggestions = emptyList(),
                confirmLabel = "保存",
                onDismiss = { renamingScript = null },
                onConfirm = { value ->
                    val err = ScriptStore.updateField(loaded.file, "name", value)
                    renamingScript = null
                    if (err != null) {
                        toast(err)
                    } else {
                        reload()
                        toast("已重命名为：$value")
                    }
                },
            )
        }
    }

    categorizingScript?.let { loaded ->
        loaded.script?.let { script ->
            FieldDialog(
                title = "修改分类",
                label = "分类名称",
                initial = script.category,
                hint = "分类只是列表里的分组（脚本 JSON 的 category 字段），可以直接输入新分类。",
                suggestions = scripts.mapNotNull { it.script?.category }
                    .filter { it.isNotBlank() && it != script.category }.distinct(),
                confirmLabel = "保存",
                onDismiss = { categorizingScript = null },
                onConfirm = { value ->
                    val err = ScriptStore.updateField(loaded.file, "category", value)
                    categorizingScript = null
                    if (err != null) {
                        toast(err)
                    } else {
                        reload()
                        toast("已移到分类：$value")
                    }
                },
            )
        }
    }

    deletingScript?.let { loaded ->
        AlertDialog(
            onDismissRequest = { deletingScript = null },
            title = { Text("删除脚本？") },
            text = {
                Text(
                    "「${loaded.script?.name ?: loaded.file.name}」\n" +
                        "文件：${loaded.file.name}\n" +
                        "删除后不可恢复；该脚本记住的设置值也会一起清除。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val ok = ScriptStore.delete(context, loaded.file, loaded.script?.id)
                    deletingScript = null
                    reload()
                    toast(if (ok) "已删除：${loaded.script?.name ?: loaded.file.name}" else "删除失败：${loaded.file.name}")
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deletingScript = null }) { Text("取消") } },
        )
    }
}

// --------------------------------------------------------------------------- home

@Composable
private fun HomeScreen(
    scripts: List<LoadedScript>,
    accessibilityOn: Boolean,
    overlayOn: Boolean,
    onToggleOverlay: () -> Unit,
    onRefresh: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onImportSamples: () -> Unit,
    onPickFile: () -> Unit,
    onPaste: () -> Unit,
    onShowPushHelp: () -> Unit,
    onRunClick: (ScriptMeta) -> Unit,
    onManage: (LoadedScript, ScriptAction) -> Unit,
) {
    val context = LocalContext.current
    val grouped = remember(scripts) { scripts.groupBy { it.script?.category ?: "无法解析" } }
    var menuOpen by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "ScriptWisp",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Box {
                TextButton(onClick = { menuOpen = true }) { Text("添加") }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("从文件导入 (.json)") },
                        onClick = { menuOpen = false; onPickFile() },
                    )
                    DropdownMenuItem(
                        text = { Text("粘贴脚本 JSON") },
                        onClick = { menuOpen = false; onPaste() },
                    )
                    DropdownMenuItem(
                        text = { Text("导入示例脚本") },
                        onClick = { menuOpen = false; onImportSamples() },
                    )
                    DropdownMenuItem(
                        text = { Text("从电脑推送 (ADB) 说明") },
                        onClick = { menuOpen = false; onShowPushHelp() },
                    )
                }
            }
            TextButton(onClick = onRefresh) { Text("刷新") }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (accessibilityOn) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                }
            ),
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (accessibilityOn) "无障碍服务已开启" else "无障碍服务未开启",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (accessibilityOn) {
                            "脚本可以执行点击、输入、滑动"
                        } else {
                            "点右侧按钮，在系统设置里开启「ScriptWisp 自动化服务」"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!accessibilityOn) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onOpenAccessibility) { Text("去开启") }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (overlayOn) "贴边悬浮条已开启" else "贴边悬浮条未开启",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (overlayOn) {
                            "点边缘小把手展开图标工具条；上下拖调位置、长按把手可换边；脚本列表、搜索、参数设置、运行日志都在悬浮窗里；冲突时自动避让"
                        } else {
                            "贴屏幕边缘的小把手，展开为图标工具条：脚本列表、运行上个脚本、暂停/停止、运行日志"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (overlayOn) {
                    OutlinedButton(onClick = onToggleOverlay) { Text("关闭") }
                } else {
                    Button(onClick = onToggleOverlay) { Text("开启") }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        AlertReminderCard()

        Text(
            "脚本目录：${ScriptStore.scriptsDir(context).absolutePath}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )

        if (scripts.isEmpty()) {
            EmptyScripts(
                onImportSamples = onImportSamples,
                onPickFile = onPickFile,
                onPaste = onPaste,
                onShowPushHelp = onShowPushHelp,
            )
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 20.dp),
            ) {
                grouped.forEach { (category, list) ->
                    item(key = "cat:$category") {
                        Text(
                            category,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                        )
                    }
                    items(list, key = { it.file.absolutePath }) { loaded ->
                        ScriptCard(loaded, onRunClick, onManage)
                    }
                }
            }
        }
    }
}

/** 首页「任务结束提醒」卡片：完成/中断时震动（可调时长与强度）或发系统通知（通知音），可开关与测试。 */
@Composable
private fun AlertReminderCard() {
    val context = LocalContext.current
    var vibrate by remember { mutableStateOf(RunAlerts.vibrateEnabled(context)) }
    var sound by remember { mutableStateOf(RunAlerts.soundEnabled(context)) }
    var vibrateMs by remember { mutableStateOf(RunAlerts.vibrateDurationMs(context).toFloat()) }
    var strength by remember { mutableStateOf(RunAlerts.vibrateStrength(context).toFloat()) }
    val resumeTick = UiSignals.resumeTick
    var notifOk by remember(resumeTick) { mutableStateOf(RunAlerts.notificationsAllowed(context)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifOk = RunAlerts.notificationsAllowed(context)
    }
    val durationInt = ((vibrateMs / 10f).roundToInt() * 10).coerceIn(100, 3000)
    val strengthInt = strength.roundToInt().coerceIn(10, 100)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("任务结束提醒", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (!vibrate && !sound) {
                            "已关闭：脚本完成或中断时不再提醒"
                        } else {
                            "完成或中断（失败/停止）时提醒：" + listOfNotNull(
                                if (vibrate) "震动 ${durationInt}ms/强度 ${strengthInt}%" else null,
                                if (sound) "系统通知音" else null,
                            ).joinToString(" + ")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (vibrate || sound) {
                    TextButton(onClick = { RunAlerts.preview(context) }) { Text("测试") }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = vibrate,
                    onClick = {
                        vibrate = !vibrate
                        RunAlerts.setVibrate(context, vibrate)
                    },
                    label = { Text("震动") },
                )
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    selected = sound,
                    onClick = {
                        sound = !sound
                        RunAlerts.setSound(context, sound)
                        notifOk = RunAlerts.notificationsAllowed(context)
                    },
                    label = { Text("通知音") },
                )
                if (sound && !notifOk) {
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = {
                        if (Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            try {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }) { Text("开启通知权限") }
                }
            }
            if (sound && !notifOk) {
                Text(
                    "通知权限未开启：通知音走系统通知通道，需要允许 ScriptWisp 发送通知（媒体静音不影响）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (vibrate) {
                Spacer(Modifier.height(2.dp))
                Text("震动时长 ${durationInt} ms", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = vibrateMs,
                    onValueChange = { vibrateMs = it },
                    valueRange = 100f..3000f,
                    onValueChangeFinished = {
                        vibrateMs = ((vibrateMs / 10f).roundToInt().coerceIn(10, 300) * 10).toFloat()
                        RunAlerts.setVibrateDurationMs(context, vibrateMs.toLong())
                    },
                )
                Text("震动强度 ${strengthInt}%", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = strength,
                    onValueChange = { strength = it },
                    valueRange = 10f..100f,
                    onValueChangeFinished = {
                        strength = strength.roundToInt().coerceIn(10, 100).toFloat()
                        RunAlerts.setVibrateStrength(context, strength.toInt())
                    },
                )
            }
        }
    }
}

@Composable
private fun EmptyScripts(
    onImportSamples: () -> Unit,
    onPickFile: () -> Unit,
    onPaste: () -> Unit,
    onShowPushHelp: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(top = 18.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_stat_wisp),
            contentDescription = null,
            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary),
            modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text("还没有脚本", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            "选一种方式把脚本加到手机里；导入成功后会按分类出现在这里，点「运行」即可执行。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onImportSamples, modifier = Modifier.fillMaxWidth()) {
            Text("导入示例脚本（2 个，可直接运行）")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onPickFile, modifier = Modifier.fillMaxWidth()) {
            Text("从文件导入（.json）")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onPaste, modifier = Modifier.fillMaxWidth()) {
            Text("粘贴脚本 JSON")
        }
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onShowPushHelp) { Text("从电脑推送（ADB）") }
        Text(
            "也可以在文件管理或聊天软件里把 .json 脚本「分享」给 ScriptWisp 直接导入",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp, start = 8.dp, end = 8.dp),
        )
    }
}

@Composable
private fun PasteImportDialog(initialText: String, onDismiss: () -> Unit, onImport: (String) -> Unit) {
    var text by remember { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("粘贴脚本 JSON") },
        text = {
            Column {
                Text(
                    "把 AI 或聊天里拿到的脚本 JSON 粘到下面（带说明文字也行，会自动截取 { … } 之间的内容）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("{ \"schemaVersion\": 1, ... }") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp, max = 280.dp),
                    maxLines = 12,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onImport(text) }, enabled = text.isNotBlank()) { Text("导入") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun PushHelpDialog(scriptsDir: String, onDismiss: () -> Unit, toast: (String) -> Unit) {
    val context = LocalContext.current
    val command = "python pc/swisp.py push scripts/你的脚本.json -s <设备序列号>"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从电脑推送脚本") },
        text = {
            Column {
                Text("1. 手机开启「USB 调试」并连接电脑（或无线调试）", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text("2. 在电脑上执行：", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Text(command, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(6.dp))
                Text("3. 回到本 App 点「刷新」，或切回前台会自动出现。", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    "脚本目录：",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    scriptsDir,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                try {
                    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    manager.setPrimaryClip(android.content.ClipData.newPlainText("swisp", command))
                    toast("命令已复制")
                } catch (e: Exception) {
                    toast("复制失败：${e.message}")
                }
            }) { Text("复制命令") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

private enum class ScriptAction { EDIT, RENAME, CATEGORY, DUPLICATE, SHARE, DELETE }

@Composable
private fun FileSizeLabel(file: File): String = try {
    val kb = file.length() / 1024.0
    if (kb < 0.1) "${file.length()} B" else "%.1f KB".format(Locale.US, kb)
} catch (e: Exception) {
    "?"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScriptCard(
    loaded: LoadedScript,
    onRunClick: (ScriptMeta) -> Unit,
    onManage: (LoadedScript, ScriptAction) -> Unit,
) {
    val script = loaded.script
    var menuOpen by remember { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth().combinedClickable(
            onClick = {},
            onLongClick = { menuOpen = true },
        )
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    if (script == null) {
                        Text(loaded.file.name, style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "解析失败：${loaded.error}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "点右上角「管理」可编辑 JSON 修复，或删除该文件",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(script.name, style = MaterialTheme.typography.titleMedium)
                        if (script.description.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                script.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Box {
                    TextButton(
                        onClick = { menuOpen = true },
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) { Text("管理 ▾") }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (script != null) {
                            DropdownMenuItem(
                                text = { Text("运行") },
                                onClick = { menuOpen = false; onRunClick(script) },
                            )
                            DropdownMenuItem(
                                text = { Text("编辑 JSON…") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.EDIT) },
                            )
                            DropdownMenuItem(
                                text = { Text("重命名…") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.RENAME) },
                            )
                            DropdownMenuItem(
                                text = { Text("修改分类…") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.CATEGORY) },
                            )
                            DropdownMenuItem(
                                text = { Text("创建副本") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.DUPLICATE) },
                            )
                            DropdownMenuItem(
                                text = { Text("分享 / 导出 JSON") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.SHARE) },
                            )
                            DropdownMenuItem(
                                text = { Text("删除…", color = MaterialTheme.colorScheme.error) },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.DELETE) },
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text("编辑 JSON…") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.EDIT) },
                            )
                            DropdownMenuItem(
                                text = { Text("分享 / 导出 JSON") },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.SHARE) },
                            )
                            DropdownMenuItem(
                                text = { Text("删除…", color = MaterialTheme.colorScheme.error) },
                                onClick = { menuOpen = false; onManage(loaded, ScriptAction.DELETE) },
                            )
                        }
                    }
                }
            }

            if (script != null) {
                Spacer(Modifier.height(6.dp))
                val meta = buildString {
                    append("id: ${script.id}")
                    script.targetPackage?.let { append(" · 目标: $it") }
                    append(" · 设置 ${script.settings.size} 项 · ${script.steps.length()} 步")
                }
                Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "文件：${loaded.file.name} · ${FileSizeLabel(loaded.file)} · 长按卡片可管理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = { onRunClick(script) }) {
                        Text(if (script.settings.isEmpty()) "运行" else "填写设置并运行")
                    }
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = { onManage(loaded, ScriptAction.EDIT) }) { Text("编辑 JSON") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = { onManage(loaded, ScriptAction.DELETE) }) { Text("删除") }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------ file dialogs

@Composable
private fun EditJsonDialog(
    file: File,
    initialText: String,
    onDismiss: () -> Unit,
    onSave: (String) -> String?,
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf(initialText) }
    var error by remember { mutableStateOf<String?>(null) }
    val info = remember(file) {
        val bytes = try {
            file.length()
        } catch (e: Exception) {
            0L
        }
        val time = try {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(file.lastModified()))
        } catch (e: Exception) {
            "?"
        }
        val sizeText = if (bytes < 1024) "$bytes B" else "%.1f KB".format(Locale.US, bytes / 1024.0)
        "${file.name} · $sizeText · 修改于 $time"
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().padding(10.dp).imePadding(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxSize().padding(14.dp)) {
                Text("编辑脚本 JSON", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(info, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    placeholder = { Text("{ \"schemaVersion\": 1, ... }") },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        try {
                            text = JSONObject(text.trim()).toString(2)
                            error = null
                        } catch (e: Exception) {
                            val detail = (e.message ?: "无法解析").substringBefore(" of {").let {
                                if (it.length > 120) it.take(117) + "…" else it
                            }
                            error = "格式化失败：JSON 语法有误（$detail）"
                        }
                    }) { Text("格式化") }
                    TextButton(onClick = {
                        try {
                            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            manager.setPrimaryClip(android.content.ClipData.newPlainText("swisp", text))
                            Toast.makeText(context, "已复制编辑框内容", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            error = "复制失败：${e.message}"
                        }
                    }) { Text("复制") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Spacer(Modifier.width(4.dp))
                    Button(onClick = { error = onSave(text) }) { Text("保存") }
                }
            }
        }
    }
}

@Composable
private fun FieldDialog(
    title: String,
    label: String,
    initial: String,
    hint: String,
    suggestions: List<String>,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    label = { Text(label) },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (suggestions.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "已有分类（点选）：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        suggestions.forEach { s ->
                            AssistChip(
                                onClick = {
                                    text = s
                                    error = null
                                },
                                label = { Text(s) },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val value = text.trim()
                when {
                    value.isEmpty() -> error = "$label 不能为空"
                    value.length > 40 -> error = "$label 太长（最多 40 个字符）"
                    else -> onConfirm(value)
                }
            }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ------------------------------------------------------------------------ settings

@Composable
private fun SettingsDialog(script: ScriptMeta, onDismiss: () -> Unit, onRun: (Map<String, Any?>) -> Unit) {
    val context = LocalContext.current
    val cached = remember(script.id) { SettingsStore.load(context, script.id) }
    val textValues = remember(script.id) {
        mutableStateMapOf<String, String>().apply {
            script.settings.forEach { s ->
                if (s.type == "text" || s.type == "secret" || s.type == "number") {
                    val initial = if (cached.containsKey(s.key)) cached[s.key] else s.defaultValue
                    put(s.key, initial?.let { TemplateEval.format(it) } ?: "")
                }
            }
        }
    }
    val boolValues = remember(script.id) {
        mutableStateMapOf<String, Boolean>().apply {
            script.settings.forEach { s ->
                if (s.type == "switch") {
                    val initial = if (cached.containsKey(s.key)) cached[s.key] else s.defaultValue
                    put(s.key, (initial as? Boolean) ?: false)
                }
            }
        }
    }
    val selectValues = remember(script.id) {
        mutableStateMapOf<String, Any?>().apply {
            script.settings.forEach { s ->
                if (s.type == "select") {
                    val preferred = if (cached.containsKey(s.key)) cached[s.key] else s.defaultValue
                    val matched = s.options.firstOrNull {
                        it.value == preferred || (preferred != null && it.value.toString() == preferred.toString())
                    }?.value
                    put(s.key, matched ?: s.options.firstOrNull()?.value)
                }
            }
        }
    }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(script.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (script.settings.isEmpty()) {
                    Text("此脚本没有可配置项")
                }
                script.settings.forEach { s ->
                    val help = s.help
                    when (s.type) {
                        "switch" -> Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(s.label, style = MaterialTheme.typography.bodyMedium)
                                if (!help.isNullOrBlank()) {
                                    Text(
                                        help,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Switch(
                                checked = boolValues[s.key] ?: false,
                                onCheckedChange = { boolValues[s.key] = it },
                            )
                        }

                        "select" -> Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(s.label, style = MaterialTheme.typography.bodyMedium)
                            s.options.forEach { opt ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { selectValues[s.key] = opt.value },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = selectValues[s.key] == opt.value,
                                        onClick = { selectValues[s.key] = opt.value },
                                    )
                                    Text(opt.label, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }

                        else -> {
                            val placeholder = s.placeholder
                            OutlinedTextField(
                                value = textValues[s.key].orEmpty(),
                                onValueChange = { textValues[s.key] = it },
                                label = { Text(s.label + if (s.required) " *" else "") },
                                placeholder = if (placeholder != null) {
                                    { Text(placeholder) }
                                } else {
                                    null
                                },
                                supportingText = if (!help.isNullOrBlank()) {
                                    { Text(help) }
                                } else {
                                    null
                                },
                                singleLine = true,
                                visualTransformation = if (s.type == "secret") {
                                    PasswordVisualTransformation()
                                } else {
                                    VisualTransformation.None
                                },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = if (s.type == "number") KeyboardType.Number else KeyboardType.Text,
                                ),
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            )
                        }
                    }
                }
                error?.let { message ->
                    Spacer(Modifier.height(6.dp))
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val result = LinkedHashMap<String, Any?>()
                var problem: String? = null
                for (s in script.settings) {
                    when (s.type) {
                        "switch" -> result[s.key] = boolValues[s.key] ?: false
                        "select" -> result[s.key] = selectValues[s.key]
                        "number" -> {
                            val raw = textValues[s.key].orEmpty().trim()
                            if (raw.isEmpty()) {
                                if (s.required) {
                                    problem = "「${s.label}」必填"
                                    break
                                }
                                result[s.key] = s.defaultValue
                            } else {
                                val num = raw.toDoubleOrNull()
                                if (num == null) {
                                    problem = "「${s.label}」必须是数字"
                                    break
                                }
                                if (s.min != null && num < s.min) {
                                    problem = "「${s.label}」不能小于 ${TemplateEval.format(s.min)}"
                                    break
                                }
                                if (s.max != null && num > s.max) {
                                    problem = "「${s.label}」不能大于 ${TemplateEval.format(s.max)}"
                                    break
                                }
                                result[s.key] = if (raw.contains('.') || raw.contains('e', ignoreCase = true)) {
                                    num
                                } else {
                                    num.toLong()
                                }
                            }
                        }

                        else -> {
                            val raw = textValues[s.key].orEmpty()
                            if (s.required && raw.isBlank()) {
                                problem = "「${s.label}」必填"
                                break
                            }
                            result[s.key] = raw
                        }
                    }
                }
                if (problem != null) error = problem else onRun(result)
            }) { Text("开始运行") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ----------------------------------------------------------------------- run screen

/** 前台恢复信号：MainActivity.onResume 时自增，用于刷新脚本列表与无障碍状态。 */
object UiSignals {
    var resumeTick by mutableStateOf(0)

    /** 悬浮条请求回到 App 打开某个脚本的设置表单。 */
    var openSettingsRequest by mutableStateOf<OpenSettingsRequest?>(null)
    private var seq = 0L

    fun requestOpenSettings(scriptId: String) {
        seq += 1
        openSettingsRequest = OpenSettingsRequest(seq, scriptId)
    }
}

data class OpenSettingsRequest(val seq: Long, val scriptId: String)

@Composable
private fun RunScreen(onBack: () -> Unit) {
    var logs by remember { mutableStateOf<List<RunLog>>(emptyList()) }
    var state by remember { mutableStateOf<RunState?>(RunCoordinator.state) }
    var scriptName by remember { mutableStateOf(RunCoordinator.currentScriptName ?: "") }
    var scriptId by remember { mutableStateOf(RunCoordinator.currentScriptId ?: "") }

    DisposableEffect(Unit) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val ticker = object : Runnable {
            override fun run() {
                logs = RunCoordinator.logs.toList()
                state = RunCoordinator.state
                RunCoordinator.currentScriptName?.let { scriptName = it }
                RunCoordinator.currentScriptId?.let { scriptId = it }
                handler.postDelayed(this, 150)
            }
        }
        handler.post(ticker)
        onDispose { handler.removeCallbacks(ticker) }
    }

    val finished = state != null && state != RunState.RUNNING
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack, enabled = finished) { Text("← 返回") }
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text("运行日志", style = MaterialTheme.typography.titleMedium)
                Text(
                    "${scriptName.ifEmpty { "未命名" }}  ·  $scriptId",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!finished) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("运行中…", style = MaterialTheme.typography.bodyMedium)
            } else {
                val (text, color) = when (state) {
                    RunState.SUCCESS -> "执行成功" to MaterialTheme.colorScheme.primary
                    RunState.FAILED -> "执行失败" to MaterialTheme.colorScheme.error
                    RunState.CANCELLED -> "已停止" to MaterialTheme.colorScheme.onSurfaceVariant
                    else -> "" to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(text, style = MaterialTheme.typography.titleSmall, color = color)
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(bottom = 8.dp),
        ) {
            items(logs.size) { index ->
                val entry = logs[index]
                val isError = entry.level == "ERROR"
                Text(
                    "${timeFmt.format(Date(entry.time))}  ${entry.step}\n${entry.message}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        if (!finished) {
            Button(
                onClick = { RunCoordinator.cancel() },
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            ) { Text("停止") }
        } else {
            Spacer(Modifier.height(12.dp))
        }
    }
}
