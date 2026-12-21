package io.github.sylphinford.scriptwisp.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.sylphinford.scriptwisp.R
import io.github.sylphinford.scriptwisp.ScriptStore
import io.github.sylphinford.scriptwisp.SettingsStore
import io.github.sylphinford.scriptwisp.engine.RunCoordinator
import io.github.sylphinford.scriptwisp.engine.RunLog
import io.github.sylphinford.scriptwisp.model.ScriptMeta
import io.github.sylphinford.scriptwisp.model.ScriptSetting
import io.github.sylphinford.scriptwisp.model.SettingOption
import io.github.sylphinford.scriptwisp.service.RunService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 贴边悬浮工具条（深色 + 薄荷描边，图标按钮尽量少占屏幕）：
 * - 收起态：贴屏幕左/右边缘的小把手（半胶囊 + 方向箭头，可上下拖、横拖换边）。
 * - 展开态：纵向图标工具条（非焦点窗口，不抢输入焦点、不影响脚本读界面）：
 *   待命 [脚本列表][运行上个脚本][关闭悬浮][贴边]；运行中 [暂停/继续][停止][运行日志][贴边]。
 * - 脚本窗口（焦点窗口，仅待命时可开）：脚本列表 + 搜索 + 参数设置表单，可保存 / 保存并运行。
 * - 日志窗（非焦点窗口）：实时 / 历史运行日志，运行中可暂停、停止；脚本运行期间也能开着看。
 * - 避让：截图或点击/滑动落点与悬浮可见区域重叠时，引擎通过 hideForAvoid()/restoreAfterAvoid() 临时隐藏。
 */
object FloatingOverlay {
    private const val TAG = "SwispOverlay"
    private const val PREFS = "scriptwisp_overlay"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SIDE = "side"
    private const val KEY_Y = "y"
    private const val KEY_LAST = "last_script"

    private const val SHEET_NONE = 0
    private const val SHEET_BROWSER = 1
    private const val SHEET_SETTINGS = 2

    // 配色：深紫黑底 + 堇紫描边（与参考的薄荷绿区分）；运行中天蓝、暂停琥珀
    private const val COLOR_BAR_BG = 0xE612101B.toInt()
    private const val COLOR_CARD_BG = 0xF5141220.toInt()
    private const val COLOR_HOLLOW_FILL = 0xCC332D4D.toInt() // 贴边把手镂空处：略提亮的半透明紫
    private const val COLOR_BORDER_IDLE = 0xFFB4A0FF.toInt()
    private const val COLOR_BORDER_RUN = 0xFF7DC8FF.toInt()
    private const val COLOR_BORDER_PAUSE = 0xFFF0C37A.toInt()
    private const val COLOR_ICON = 0xFFE6E0FF.toInt()
    private const val COLOR_BTN_BG = 0xFF28243A.toInt()
    private const val COLOR_ROW_BG = 0xFF1F1C2E.toInt()
    private const val COLOR_FIELD_BG = 0xFF171523.toInt()
    private const val COLOR_ACCENT = 0xFFB7A6FF.toInt()
    private const val COLOR_ON_ACCENT = 0xFF181230.toInt()
    private const val COLOR_TEXT = 0xFFEDEAF7.toInt()
    private const val COLOR_DIM = 0xFFA29DB8.toInt()
    private const val COLOR_DANGER = 0xFFFF8A80.toInt()
    private const val COLOR_STOP_BG = 0xFF4A2A2E.toInt()
    private const val COLOR_PAUSE = 0xFFFFCC80.toInt()
    private const val COLOR_RUN = 0xFF8FD0FF.toInt()
    private const val COLOR_TRACK = 0xFF3D3752.toInt()

    private val main = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var wm: WindowManager? = null

    private var handleView: View? = null
    private var handleIcon: ImageView? = null
    private var handleLp: WindowManager.LayoutParams? = null

    private var barView: LinearLayout? = null
    private var barLp: WindowManager.LayoutParams? = null

    private var sheetView: LinearLayout? = null
    private var sheetLp: WindowManager.LayoutParams? = null

    private var logWinView: LinearLayout? = null
    private var logWinLp: WindowManager.LayoutParams? = null

    private var enabled = false
    private var expanded = false
    private var avoidHidden = false
    private var running = false
    private var paused = false
    private var runningScriptName = ""
    private var side = 1
    private var handleY = -1
    private var screenW = 0
    private var screenH = 0
    private var handleW = 0
    private var handleH = 0
    private var barW = 0
    private var barH = 0

    // 脚本窗口状态
    private var sheetMode = SHEET_NONE
    private var sheetBaseH = 0
    private var sheetBaseY = 0
    private var sheetSearchText = ""
    private var browserSearch: EditText? = null
    private var browserListBox: LinearLayout? = null
    private var sheetError: TextView? = null
    private var sheetImeVisible = false
    private var lastImeHideAt = 0L

    private class SelectState(val options: List<SettingOption>, var selected: Any?) {
        val chips = ArrayList<TextView>()
    }

    private val fieldEdit = HashMap<String, EditText>()
    private val fieldSwitch = HashMap<String, Switch>()
    private val fieldSelect = HashMap<String, SelectState>()

    // 日志窗状态
    private var logWinScriptId: String? = null
    private var logStatusText: TextView? = null
    private var logSubText: TextView? = null
    private var logPauseBtn: ImageView? = null
    private var logStopBtn: ImageView? = null
    private var logListBox: LinearLayout? = null
    private var logScroll: ScrollView? = null
    private var logSig: String? = null

    private val logTicker = object : Runnable {
        override fun run() {
            if (logWinView == null) return
            refreshLogWindow()
            main.postDelayed(this, 350)
        }
    }

    /** 引擎线程读取的避让矩形（屏幕坐标，已外扩余量）；null 表示悬浮当前不可见。 */
    @Volatile
    private var avoidRect: Rect? = null

    // ---------------------------------------------------------------- state/api

    fun isActive(): Boolean = enabled && handleView != null

    fun isEnabledPref(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun noteLastScript(context: Context, scriptId: String) {
        try {
            prefs(context).edit().putString(KEY_LAST, scriptId).apply()
        } catch (_: Exception) {
        }
    }

    /** App 进程重启后恢复上次开启的悬浮条（有权限时）。 */
    fun restoreIfNeeded(context: Context) {
        if (!isEnabledPref(context)) return
        if (!Settings.canDrawOverlays(context)) return
        enable(context)
    }

    /** 开启悬浮条；没有悬浮窗权限时返回 false（调用方负责去申请权限）。 */
    fun enable(context: Context): Boolean {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return false
        appContext = app
        if (isActive()) return true
        enabled = true
        prefs(app).edit().putBoolean(KEY_ENABLED, true).apply()
        try {
            ensureViews(app)
            running = RunCoordinator.isRunning
            paused = RunCoordinator.paused
            runningScriptName = RunCoordinator.currentScriptName.orEmpty()
            avoidHidden = false
            expanded = false
            applyLook()
            rebuildBar()
            applyVisibility()
            refreshAvoidRect()
            try {
                RunService.startStandby(app)
            } catch (_: Exception) {
            }
            Log.i(TAG, "enabled")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "enable failed: ${e.message}")
            enabled = false
            removeViews()
            prefs(app).edit().putBoolean(KEY_ENABLED, false).apply()
            return false
        }
    }

    fun disable(context: Context) {
        val app = context.applicationContext
        val wasActive = isActive()
        prefs(app).edit().putBoolean(KEY_ENABLED, false).apply()
        closeSheetInternal()
        closeLogWindow()
        enabled = false
        expanded = false
        avoidHidden = false
        removeViews()
        avoidRect = null
        Log.i(TAG, "disabled")
        if (!RunCoordinator.isRunning) {
            try {
                RunService.stop(app)
            } catch (_: Exception) {
            }
        }
        if (wasActive) toast(app, "悬浮条已关闭，可在 ScriptWisp 首页重新开启")
    }

    // ------------------------------------------------------------ run callbacks

    fun onRunStarted(scriptId: String, scriptName: String) {
        // 引擎马上要跑：同步关闭焦点窗口并贴边，避免脚本读界面/手势被脚本窗口挡住
        runOnMainSync {
            running = true
            paused = false
            runningScriptName = scriptName
            if (sheetView != null) closeSheetInternal()
            expanded = false
            applyLook()
            rebuildBar()
            applyVisibility()
            refreshAvoidRect()
            if (logWinView != null) {
                logSig = null
                refreshLogWindow()
            }
            Log.i(TAG, "run started on overlay ($scriptId)")
        }
    }

    fun onRunFinished() {
        postMain {
            running = false
            paused = false
            avoidHidden = false
            runningScriptName = ""
            val wasExpanded = expanded
            expanded = false
            applyLook()
            rebuildBar()
            applyVisibility()
            refreshAvoidRect()
            if (logWinView != null) {
                logSig = null
                refreshLogWindow()
            }
            if (wasExpanded) Log.i(TAG, "collapse (run finished)")
        }
    }

    fun onPausedChanged(pausedNow: Boolean) {
        postMain {
            paused = pausedNow
            applyLook()
            rebuildBar()
            if (logWinView != null) {
                logSig = null
                refreshLogWindow()
            }
            Log.i(TAG, "paused=$pausedNow")
        }
    }

    // ------------------------------------------------------- avoidance (engine)

    fun coversPoint(x: Float, y: Float): Boolean {
        val r = avoidRect ?: return false
        return r.contains(x.toInt(), y.toInt())
    }

    fun crossesSegment(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val r = avoidRect ?: return false
        return segmentHitsRect(r, x1, y1, x2, y2)
    }

    fun hideForAvoid(): Boolean {
        if (!enabled || avoidHidden) return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!enabled || avoidHidden) return false
            avoidHidden = true
            applyVisibility()
            refreshAvoidRect()
            Log.i(TAG, "avoid hide (main)")
            return true
        }
        val done = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        main.post {
            try {
                if (enabled && !avoidHidden) {
                    avoidHidden = true
                    applyVisibility()
                    refreshAvoidRect()
                    done.set(true)
                    Log.i(TAG, "avoid hide")
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(700, TimeUnit.MILLISECONDS)
        return done.get()
    }

    fun restoreAfterAvoid() {
        if (!avoidHidden) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            avoidHidden = false
            applyVisibility()
            refreshAvoidRect()
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            try {
                avoidHidden = false
                applyVisibility()
                refreshAvoidRect()
                Log.i(TAG, "avoid restore")
            } finally {
                latch.countDown()
            }
        }
        latch.await(700, TimeUnit.MILLISECONDS)
    }

    // ------------------------------------------------------------------ helpers

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun dp(v: Int): Int {
        val d = appContext?.resources?.displayMetrics?.density ?: 1f
        return (v * d + 0.5f).toInt()
    }

    private fun rounded(color: Int, radius: Float, strokeColor: Int? = null, strokeW: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
            if (strokeColor != null && strokeW > 0) setStroke(strokeW, strokeColor)
        }

    private fun roundedCorners(color: Int, radii: FloatArray, strokeColor: Int, strokeW: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(color)
            setStroke(strokeW, strokeColor)
        }

    private fun minTop(): Int = dp(34)
    private fun minBottom(): Int = dp(44)

    private fun toast(app: Context, msg: String) {
        try {
            Toast.makeText(app.applicationContext, msg, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }

    private fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(900, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }

    private fun textView(
        app: Context,
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        maxLines: Int = Int.MAX_VALUE,
        ellipsize: Boolean = false,
    ): TextView = TextView(app).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        this.maxLines = maxLines
        if (ellipsize) this.ellipsize = TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun textButton(app: Context, text: String, bg: Int, fg: Int, onClick: () -> Unit): TextView =
        TextView(app).apply {
            this.text = text
            textSize = 13f
            setTextColor(fg)
            gravity = Gravity.CENTER
            background = rounded(bg, dp(11).toFloat())
            setPadding(dp(16), dp(9), dp(16), dp(9))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

    private fun iconButton(
        app: Context,
        iconRes: Int,
        sizeDp: Int,
        bg: Int,
        fg: Int,
        desc: String,
        onClick: () -> Unit,
    ): ImageView {
        val size = dp(sizeDp)
        return ImageView(app).apply {
            setImageResource(iconRes)
            setColorFilter(fg)
            background = rounded(bg, size / 2f)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val p = (size * 0.24f).toInt()
            setPadding(p, p, p, p)
            contentDescription = desc
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(size, size)
        }
    }

    // ------------------------------------------------------------ handle & bar windows

    private fun borderColor(): Int = when {
        !running -> COLOR_BORDER_IDLE
        paused -> COLOR_BORDER_PAUSE
        else -> COLOR_BORDER_RUN
    }

    private fun ensureViews(app: Context) {
        if (handleView != null) return
        val mgr = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = mgr
        val dm = app.resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        handleW = dp(16) // 更窄的贴边把手（原 24dp）
        handleH = dp(46)
        barW = dp(52)
        barH = dp(190) // 上下各 6dp 内边距 + 4 个 40dp 按钮 + 3 个 6dp 间距

        val p = prefs(app)
        side = p.getInt(KEY_SIDE, 1).coerceIn(0, 1)
        val savedY = p.getInt(KEY_Y, -1)
        handleY = savedY.takeIf { it in minTop()..(screenH - handleH - minBottom()) }
            ?: ((screenH - handleH) / 2)

        // ---- 贴边小把手（半胶囊 + 箭头） ----
        val hv = FrameLayout(app).apply {
            contentDescription = "ScriptWisp 悬浮条"
            elevation = dp(6).toFloat()
        }
        val icon = ImageView(app).apply {
            setImageResource(R.drawable.ic_ov_chevron)
            setColorFilter(COLOR_ICON)
            layoutParams = FrameLayout.LayoutParams(dp(11), dp(11), Gravity.CENTER)
            contentDescription = null
        }
        hv.addView(icon)
        val hlp = WindowManager.LayoutParams(
            handleW,
            handleH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (side == 1) screenW - handleW else 0
            y = handleY
        }

        val slop = ViewConfiguration.get(app).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var longPressed = false
        val longPressRunnable = Runnable {
            if (!dragging) {
                longPressed = true
                flipSide()
            }
        }
        hv.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = hlp.x
                    startY = hlp.y
                    dragging = false
                    longPressed = false
                    main.removeCallbacks(longPressRunnable)
                    // 窄把手横向拖会被系统边缘返回手势抢走，换成「长按换边」
                    main.postDelayed(longPressRunnable, 550)
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && !longPressed && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        dragging = true
                        main.removeCallbacks(longPressRunnable)
                    }
                    if (dragging && !longPressed) {
                        // 只允许贴着当前边缘上下移动
                        handleY = (startY + dy).toInt().coerceIn(minTop(), (screenH - handleH - minBottom()).coerceAtLeast(minTop()))
                        hlp.y = handleY
                        try {
                            wm?.updateViewLayout(hv, hlp)
                        } catch (_: Exception) {
                        }
                        if (expanded) positionBar()
                        refreshAvoidRect()
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPressRunnable)
                    if (longPressed) {
                        // 长按已换边，抬手不再触发点击
                    } else if (!dragging) {
                        if (ev.actionMasked == MotionEvent.ACTION_UP) toggleExpanded()
                    } else {
                        hlp.x = if (side == 1) screenW - handleW else 0
                        hlp.y = handleY
                        try {
                            wm?.updateViewLayout(hv, hlp)
                        } catch (_: Exception) {
                        }
                        prefs(app).edit().putInt(KEY_SIDE, side).putInt(KEY_Y, handleY).apply()
                        if (expanded) positionBar()
                        refreshAvoidRect()
                        Log.i(TAG, "drag y=$handleY")
                    }
                }

                else -> return@setOnTouchListener false
            }
            true
        }

        // ---- 展开的图标工具条 ----
        val bar = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = dp(8).toFloat()
        }
        val blp = WindowManager.LayoutParams(
            barW,
            barH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (side == 1) screenW - handleW - barW - dp(4) else handleW + dp(4)
            y = (handleY + (handleH - barH) / 2).coerceIn(minTop(), (screenH - barH - minBottom()).coerceAtLeast(minTop()))
        }

        try {
            mgr.addView(hv, hlp)
            mgr.addView(bar, blp)
        } catch (e: Exception) {
            throw RuntimeException("无法添加悬浮窗（缺少「显示悬浮窗」权限？）：${e.message}", e)
        }
        handleView = hv
        handleIcon = icon
        handleLp = hlp
        barView = bar
        barLp = blp
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hv.systemGestureExclusionRects = listOf(Rect(0, 0, handleW, handleH))
            bar.systemGestureExclusionRects = listOf(Rect(0, 0, barW, barH))
        }
        applyVisibility()
    }

    private fun removeViews() {
        val mgr = wm
        listOf(barView, handleView).forEach { v ->
            if (v != null && mgr != null) {
                try {
                    mgr.removeView(v)
                } catch (_: Exception) {
                }
            }
        }
        handleView = null
        handleIcon = null
        handleLp = null
        barView = null
        barLp = null
    }

    private fun applyLook() {
        val bc = borderColor()
        val hv = handleView
        if (hv != null) {
            val r = handleH / 2f
            val radii = if (side == 0) {
                // 贴左边缘：外侧（左）直边，内侧（右）圆角
                floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            } else {
                // 贴右边缘：内侧（左）圆角，外侧（右）直边
                floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            }
            hv.background = roundedCorners(COLOR_HOLLOW_FILL, radii, bc, dp(1))
        }
        handleIcon?.let {
            it.rotation = if (side == 0) 0f else 180f
            it.setColorFilter(COLOR_ICON)
        }
        barView?.background = rounded(COLOR_BAR_BG, barW / 2f, bc, dp(1))
    }

    private fun rebuildBar() {
        val app = appContext ?: return
        val bar = barView ?: return
        bar.removeAllViews()
        bar.background = rounded(COLOR_BAR_BG, barW / 2f, borderColor(), dp(1))

        fun add(tv: View) {
            if (bar.childCount > 0) (tv.layoutParams as LinearLayout.LayoutParams).topMargin = dp(6)
            bar.addView(tv)
        }

        fun dockButton() {
            add(
                iconButton(app, R.drawable.ic_ov_dock, 40, COLOR_BTN_BG, COLOR_ICON, "贴边") {
                    collapse()
                }.apply { rotation = if (side == 0) 180f else 0f }
            )
        }

        if (running) {
            if (paused) {
                add(
                    iconButton(app, R.drawable.ic_ov_play, 40, COLOR_BTN_BG, COLOR_PAUSE, "继续") {
                        Log.i(TAG, "click resume")
                        RunCoordinator.togglePause()
                    }
                )
            } else {
                add(
                    iconButton(app, R.drawable.ic_ov_pause, 40, COLOR_BTN_BG, COLOR_ICON, "暂停") {
                        Log.i(TAG, "click pause")
                        RunCoordinator.togglePause()
                    }
                )
            }
            add(
                iconButton(app, R.drawable.ic_ov_stop, 40, COLOR_STOP_BG, COLOR_DANGER, "停止") {
                    Log.i(TAG, "click stop")
                    RunCoordinator.cancel()
                    toast(app, "正在停止脚本…")
                }
            )
            add(
                iconButton(app, R.drawable.ic_ov_log, 40, COLOR_BTN_BG, COLOR_ICON, "运行日志") {
                    Log.i(TAG, "click logs (running)")
                    toggleLogWindowForCurrent()
                }
            )
            dockButton()
        } else {
            add(
                iconButton(app, R.drawable.ic_ov_list, 40, COLOR_BTN_BG, COLOR_ICON, "脚本列表") {
                    Log.i(TAG, "click list")
                    openBrowserSheet()
                }
            )
            add(
                iconButton(app, R.drawable.ic_ov_play, 40, COLOR_BTN_BG, COLOR_ACCENT, "运行上个脚本") {
                    Log.i(TAG, "click run-last")
                    runLastFromOverlay()
                }
            )
            add(
                iconButton(app, R.drawable.ic_ov_close, 40, COLOR_BTN_BG, COLOR_DANGER, "关闭悬浮") {
                    Log.i(TAG, "click close overlay")
                    disable(app)
                }
            )
            dockButton()
        }
    }

    /** 长按把手：左右边缘切换（窄把手横拖会触发系统返回手势，所以用长按换边）。 */
    private fun flipSide() {
        val app = appContext ?: return
        val hv = handleView ?: return
        val hlp = handleLp ?: return
        side = if (side == 0) 1 else 0
        hlp.x = if (side == 1) screenW - handleW else 0
        hlp.y = handleY
        try {
            wm?.updateViewLayout(hv, hlp)
        } catch (_: Exception) {
        }
        prefs(app).edit().putInt(KEY_SIDE, side).putInt(KEY_Y, handleY).apply()
        applyLook()
        if (barView != null) rebuildBar()
        if (expanded) positionBar()
        refreshAvoidRect()
        toast(app, if (side == 1) "悬浮条已贴到右侧边缘" else "悬浮条已贴到左侧边缘")
        Log.i(TAG, "flip side=$side y=$handleY")
    }

    private fun barX(): Int = if (side == 1) screenW - handleW - barW - dp(4) else handleW + dp(4)

    private fun barY(): Int =
        (handleY + (handleH - barH) / 2).coerceIn(minTop(), (screenH - barH - minBottom()).coerceAtLeast(minTop()))

    private fun positionBar() {
        val bar = barView ?: return
        val lp = barLp ?: return
        val mgr = wm ?: return
        val x = barX()
        val y = barY()
        if (lp.x != x || lp.y != y) {
            lp.x = x
            lp.y = y
            try {
                mgr.updateViewLayout(bar, lp)
            } catch (_: Exception) {
            }
        }
    }

    private fun applyVisibility() {
        val show = enabled && !avoidHidden
        val sheetOpen = sheetView != null
        handleView?.visibility = if (show && !sheetOpen) View.VISIBLE else View.GONE
        barView?.visibility = if (show && expanded && !sheetOpen) View.VISIBLE else View.GONE
        logWinView?.visibility = if (show) View.VISIBLE else View.GONE
        sheetView?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun refreshAvoidRect() {
        if (!enabled || avoidHidden) {
            avoidRect = null
            return
        }
        val u = Rect()
        var has = false
        if (sheetView == null) {
            handleLp?.let { lp ->
                u.set(lp.x, lp.y, lp.x + handleW, lp.y + handleH)
                has = true
            }
            if (expanded) {
                barLp?.let { lp ->
                    val r = Rect(lp.x, lp.y, lp.x + barW, lp.y + barH)
                    if (has) u.union(r) else {
                        u.set(r)
                        has = true
                    }
                }
            }
        }
        val lv = logWinView
        val llp = logWinLp
        if (lv != null && llp != null && lv.visibility == View.VISIBLE) {
            val w = if (lv.width > 0) lv.width else llp.width
            val h = if (lv.height > 0) lv.height else llp.height
            val r = Rect(llp.x, llp.y, llp.x + w, llp.y + h)
            if (has) u.union(r) else {
                u.set(r)
                has = true
            }
        }
        if (has) {
            val pad = dp(10)
            u.inset(-pad, -pad)
            avoidRect = u
        } else {
            avoidRect = null
        }
    }

    private fun toggleExpanded() {
        if (expanded) collapse() else expand()
    }

    private fun expand() {
        if (!enabled || handleView == null || sheetView != null) return
        running = RunCoordinator.isRunning
        paused = RunCoordinator.paused
        expanded = true
        rebuildBar()
        positionBar()
        applyLook()
        applyVisibility()
        refreshAvoidRect()
        Log.i(TAG, "expand (running=$running)")
        scheduleLogLayouts("bar")
    }

    private fun collapse() {
        expanded = false
        barView?.visibility = View.GONE
        applyVisibility()
        refreshAvoidRect()
        Log.i(TAG, "collapse")
    }

    // ------------------------------------------------------------- browser sheet

    private fun ensureSheetWindow(app: Context): LinearLayout {
        sheetView?.let { return it }
        val card = object : LinearLayout(app) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    // 先收键盘，不直接关窗/返回：输入法自己收起键盘后，同一次 BACK 仍可能送到本窗口
                    // （此时标志已变为 false），所以刚收起键盘 450ms 内的 BACK 也吞掉。
                    if (sheetImeVisible || SystemClock.uptimeMillis() - lastImeHideAt < 450) {
                        hideIme()
                        return true
                    }
                    if (sheetMode == SHEET_SETTINGS) showSheetBrowser() else closeSheetInternal()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COLOR_CARD_BG, dp(18).toFloat(), COLOR_BORDER_IDLE, dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isFocusable = true
            isFocusableInTouchMode = true
            elevation = dp(12).toFloat()
        }
        val w = minOf(screenW - dp(24), dp(380))
        sheetBaseH = minOf((screenH * 0.66).toInt(), dp(560))
        sheetBaseY = ((screenH - sheetBaseH) / 2).coerceAtLeast(minTop() + dp(6))
        val lp = WindowManager.LayoutParams(
            w,
            sheetBaseH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - w) / 2
            y = sheetBaseY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }
        card.setOnApplyWindowInsetsListener { v, insets ->
            // 浮窗的 window insets 会随自身移动反复回调且数值不稳定；用系统当前窗口度量的 IME 高度（稳定绝对值）
            val kb = if (Build.VERSION.SDK_INT >= 30) {
                try {
                    wm?.currentWindowMetrics?.windowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
                } catch (e: Exception) {
                    0
                }
            } else {
                val vis = Rect()
                v.getWindowVisibleDisplayFrame(vis)
                (screenH - vis.bottom).coerceAtLeast(0).let { if (it > dp(60)) it else 0 }
            }
            adjustSheetForIme(kb)
            insets
        }
        try {
            wm?.addView(card, lp)
        } catch (e: Exception) {
            throw RuntimeException("无法添加脚本窗口：${e.message}", e)
        }
        sheetView = card
        sheetLp = lp
        card.requestApplyInsets()
        return card
    }

    /** 键盘出现时把脚本窗口上移 / 缩高到键盘上方，避免底部按钮被盖住。 */
    private fun adjustSheetForIme(imeBottom: Int) {
        val v = sheetView ?: return
        val lp = sheetLp ?: return
        val mgr = wm ?: return
        val ime = imeBottom.coerceAtLeast(0)
        val nowVisible = ime > dp(60)
        if (!nowVisible && sheetImeVisible) lastImeHideAt = SystemClock.uptimeMillis()
        sheetImeVisible = nowVisible
        val top = minTop() + dp(8)
        val newH: Int
        val newY: Int
        if (nowVisible) {
            val availBottom = screenH - ime
            newY = top
            newH = (availBottom - top - dp(12)).coerceAtLeast(dp(200))
        } else {
            newY = sheetBaseY
            newH = sheetBaseH
        }
        if (lp.height != newH || lp.y != newY) {
            lp.height = newH
            lp.y = newY
            try {
                mgr.updateViewLayout(v, lp)
            } catch (_: Exception) {
            }
            Log.i(TAG, "sheet adjust ime=$ime -> y=$newY h=$newH")
        }
    }

    private fun hideIme() {
        val app = appContext ?: return
        try {
            val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val token = sheetView?.windowToken ?: return
            imm.hideSoftInputFromWindow(token, 0)
        } catch (_: Exception) {
        }
    }

    private fun openBrowserSheet() {
        val app = appContext ?: return
        if (!enabled) return
        if (RunCoordinator.isRunning) {
            toast(app, "脚本运行中，停止后再管理脚本")
            return
        }
        expanded = false
        sheetSearchText = ""
        ensureSheetWindow(app)
        sheetMode = SHEET_BROWSER
        buildBrowserContent(app)
        applyVisibility()
        refreshAvoidRect()
        scheduleLogLayouts("browser")
        Log.i(TAG, "open browser")
    }

    private fun sheetHeader(
        app: Context,
        title: String,
        showBack: Boolean,
        onBack: (() -> Unit)? = null,
    ): LinearLayout {
        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        if (showBack) {
            val b = iconButton(app, R.drawable.ic_ov_back, 34, COLOR_BTN_BG, COLOR_ICON, "返回") { onBack?.invoke() }
            (b.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
            row.addView(b)
        }
        val t = textView(app, title, 15.5f, COLOR_TEXT, bold = true, maxLines = 1, ellipsize = true)
        t.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (!showBack) marginStart = dp(4)
        }
        row.addView(t)
        val close = iconButton(app, R.drawable.ic_ov_close, 34, COLOR_BTN_BG, COLOR_ICON, "关闭") { closeSheetInternal() }
        (close.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
        row.addView(close)
        return row
    }

    private fun buildBrowserContent(app: Context) {
        val card = sheetView ?: return
        card.removeAllViews()
        browserSearch = null
        browserListBox = null
        sheetError = null
        fieldEdit.clear()
        fieldSwitch.clear()
        fieldSelect.clear()

        card.addView(sheetHeader(app, "脚本列表", showBack = false))

        // 搜索框
        val searchRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(COLOR_FIELD_BG, dp(12).toFloat(), 0x33FFFFFF, dp(1))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val sIcon = ImageView(app).apply {
            setImageResource(R.drawable.ic_ov_search)
            setColorFilter(COLOR_DIM)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        }
        searchRow.addView(sIcon)
        val et = EditText(app).apply {
            hint = "搜索名称 / id / 分类"
            setHintTextColor(COLOR_DIM)
            setTextColor(COLOR_TEXT)
            textSize = 13f
            background = null
            isSingleLine = true
            setPadding(dp(8), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setText(sheetSearchText)
            setSelection(sheetSearchText.length)
        }
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                sheetSearchText = s?.toString().orEmpty()
                refreshBrowserList()
            }
        })
        searchRow.addView(et)
        card.addView(searchRow)
        browserSearch = et

        // 列表
        val scroll = ScrollView(app).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { topMargin = dp(10) }
        }
        val box = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scroll)
        browserListBox = box
        refreshBrowserList()
    }

    private fun matchesQuery(script: ScriptMeta, query: String): Boolean {
        if (query.isEmpty()) return true
        val hay = "${script.name} ${script.id} ${script.category} ${script.description}".lowercase()
        return hay.contains(query)
    }

    private fun refreshBrowserList() {
        val app = appContext ?: return
        val box = browserListBox ?: return
        box.removeAllViews()
        val query = sheetSearchText.trim().lowercase()
        val lastId = prefs(app).getString(KEY_LAST, null)
        val scripts = try {
            ScriptStore.loadAll(app).mapNotNull { it.script }
                .sortedWith(compareBy({ it.category }, { it.name }))
                .filter { matchesQuery(it, query) }
        } catch (e: Exception) {
            emptyList()
        }
        if (scripts.isEmpty()) {
            box.addView(
                textView(
                    app,
                    if (query.isEmpty()) "还没有脚本，先在 ScriptWisp 里导入" else "没有匹配「$query」的脚本",
                    12f,
                    COLOR_DIM,
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(28), dp(8), dp(28))
                }
            )
            scheduleLogLayouts("browser")
            return
        }
        scripts.forEach { s ->
            val row = buildScriptRow(app, s, s.id == lastId)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
            box.addView(row)
        }
        scheduleLogLayouts("browser")
    }

    private fun buildScriptRow(app: Context, script: ScriptMeta, isLast: Boolean): LinearLayout {
        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(COLOR_ROW_BG, dp(12).toFloat())
            setPadding(dp(10), dp(9), dp(8), dp(9))
            isClickable = true
            setOnClickListener {
                Log.i(TAG, "click script row ${script.id}")
                runFromOverlay(script)
            }
        }
        val col = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView(app, script.name, 14f, COLOR_TEXT, bold = true, maxLines = 1, ellipsize = true))
        val sub = buildString {
            append(script.category).append(" · ").append(script.id)
            append(" · ").append(script.settings.size).append(" 项设置 · ")
            append(script.steps.length()).append(" 步")
            if (isLast) append(" · 上次")
        }
        col.addView(textView(app, sub, 10.5f, if (isLast) COLOR_ACCENT else COLOR_DIM, maxLines = 1, ellipsize = true))
        if (script.description.isNotBlank()) {
            col.addView(textView(app, script.description, 11f, COLOR_DIM, maxLines = 1, ellipsize = true))
        }
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val play = iconButton(app, R.drawable.ic_ov_play, 32, COLOR_ACCENT, COLOR_ON_ACCENT, "运行 ${script.name}") {
            Log.i(TAG, "click row play ${script.id}")
            runFromOverlay(script)
        }
        (play.layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        row.addView(play)
        if (script.settings.isNotEmpty()) {
            val tune = iconButton(app, R.drawable.ic_ov_tune, 32, COLOR_BTN_BG, COLOR_ICON, "设置 ${script.name}") {
                Log.i(TAG, "click row settings ${script.id}")
                showSheetSettings(script.id)
            }
            (tune.layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
            row.addView(tune)
        }
        val log = iconButton(app, R.drawable.ic_ov_log, 32, COLOR_BTN_BG, COLOR_ICON, "日志 ${script.name}") {
            Log.i(TAG, "click row logs ${script.id}")
            openLogsFromBrowser(script.id)
        }
        (log.layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        row.addView(log)
        return row
    }

    private fun showSheetBrowser() {
        val app = appContext ?: return
        hideIme()
        (sheetView?.findFocus() as? View)?.clearFocus()
        sheetMode = SHEET_BROWSER
        buildBrowserContent(app)
        applyVisibility()
        refreshAvoidRect()
        scheduleLogLayouts("browser")
        Log.i(TAG, "back to browser")
    }

    private fun closeSheetInternal() {
        val v = sheetView ?: return
        hideIme()
        try {
            (v.findFocus() as? View)?.clearFocus()
        } catch (_: Exception) {
        }
        try {
            wm?.removeView(v)
        } catch (_: Exception) {
        }
        sheetView = null
        sheetLp = null
        sheetMode = SHEET_NONE
        sheetImeVisible = false
        browserSearch = null
        browserListBox = null
        sheetError = null
        fieldEdit.clear()
        fieldSwitch.clear()
        fieldSelect.clear()
        applyVisibility()
        refreshAvoidRect()
        Log.i(TAG, "sheet closed")
    }

    // ------------------------------------------------------------ settings sheet

    private fun showSheetSettings(scriptId: String) {
        val app = appContext ?: return
        if (!enabled) return
        if (RunCoordinator.isRunning) {
            toast(app, "脚本运行中，停止后再修改参数")
            return
        }
        val script = try {
            ScriptStore.loadAll(app).firstOrNull { it.script?.id == scriptId }?.script
        } catch (e: Exception) {
            null
        }
        if (script == null) {
            toast(app, "找不到脚本：$scriptId")
            if (sheetView != null) showSheetBrowser()
            return
        }
        ensureSheetWindow(app)
        hideIme()
        (sheetView?.findFocus() as? View)?.clearFocus()
        sheetMode = SHEET_SETTINGS
        fieldEdit.clear()
        fieldSwitch.clear()
        fieldSelect.clear()

        val card = sheetView ?: return
        card.removeAllViews()
        browserSearch = null
        browserListBox = null
        sheetError = null

        card.addView(sheetHeader(app, script.name, showBack = true) { showSheetBrowser() })
        if (script.description.isNotBlank()) {
            val desc = textView(app, script.description, 11f, COLOR_DIM, maxLines = 2, ellipsize = true)
            desc.setPadding(dp(2), dp(4), dp(2), dp(2))
            card.addView(desc)
        }

        val scroll = ScrollView(app).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { topMargin = dp(6) }
        }
        val form = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(1), 0, dp(1), dp(4))
        }
        val saved = try {
            SettingsStore.load(app, script.id)
        } catch (e: Exception) {
            emptyMap()
        }
        if (script.settings.isEmpty()) {
            val none = textView(app, "这个脚本没有可调参数，直接点「保存并运行」即可。", 12f, COLOR_DIM)
            none.setPadding(dp(2), dp(18), dp(2), dp(18))
            form.addView(none)
        } else {
            script.settings.forEach { s -> buildSettingField(app, form, s, saved) }
        }
        scroll.addView(form, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scroll)

        val err = TextView(app).apply {
            textSize = 12f
            setTextColor(COLOR_DANGER)
            setPadding(dp(2), dp(6), dp(2), 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        card.addView(err)
        sheetError = err

        val footer = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        val saveBtn = textButton(app, "保存", COLOR_BTN_BG, COLOR_TEXT) {
            Log.i(TAG, "click save settings ${script.id}")
            saveSettingsFromSheet(script, runAfter = false)
        }
        (saveBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        footer.addView(saveBtn)
        val runBtn = textButton(app, "保存并运行", COLOR_ACCENT, COLOR_ON_ACCENT) {
            Log.i(TAG, "click save+run ${script.id}")
            saveSettingsFromSheet(script, runAfter = true)
        }
        footer.addView(runBtn)
        card.addView(footer)

        card.requestApplyInsets()
        applyVisibility()
        refreshAvoidRect()
        scheduleLogLayouts("settings")
        Log.i(TAG, "open settings $scriptId")
    }

    private fun valueToText(v: Any?): String = when (v) {
        null -> ""
        is Double -> if (!v.isInfinite() && v == Math.rint(v) && Math.abs(v) < 9.0e15) v.toLong().toString() else v.toString()
        is Float -> if (!v.isInfinite() && v == Math.rint(v.toDouble()) && Math.abs(v) < 9.0e15f) v.toLong().toString() else v.toString()
        else -> v.toString()
    }

    private fun numText(d: Double): String = valueToText(d)

    private fun buildSettingField(app: Context, form: LinearLayout, s: ScriptSetting, saved: Map<String, Any?>) {
        val value = if (saved.containsKey(s.key) && saved[s.key] != null) saved[s.key] else s.defaultValue
        val labelText = s.label.ifBlank { s.key } + if (s.required) " *" else ""
        when (s.type) {
            "switch" -> {
                val row = LinearLayout(app).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10) }
                }
                val col = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
                col.addView(textView(app, labelText, 13f, COLOR_TEXT, bold = true, maxLines = 2))
                s.help?.takeIf { it.isNotBlank() }?.let {
                    col.addView(textView(app, it, 10.5f, COLOR_DIM, maxLines = 2))
                }
                row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val sw = Switch(app).apply {
                    isChecked = when (val v = value) {
                        is Boolean -> v
                        null -> false
                        else -> v.toString().equals("true", true)
                    }
                    thumbTintList = ColorStateList.valueOf(COLOR_ACCENT)
                    trackTintList = ColorStateList.valueOf(COLOR_TRACK)
                    contentDescription = "开关 ${s.label}"
                }
                row.addView(sw)
                fieldSwitch[s.key] = sw
                form.addView(row)
            }

            "select" -> {
                val label = textView(app, labelText, 13f, COLOR_TEXT, bold = true, maxLines = 2)
                label.setPadding(dp(2), dp(10), 0, 0)
                form.addView(label)
                s.help?.takeIf { it.isNotBlank() }?.let {
                    val h = textView(app, it, 10.5f, COLOR_DIM, maxLines = 2)
                    h.setPadding(dp(2), dp(2), 0, 0)
                    form.addView(h)
                }
                val initial = s.options.firstOrNull { it.value.toString() == value?.toString() }?.value
                    ?: s.options.firstOrNull()?.value
                val st = SelectState(s.options, initial)
                val hscroll = HorizontalScrollView(app).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }
                }
                val chipRow = LinearLayout(app).apply { orientation = LinearLayout.HORIZONTAL }
                s.options.forEach { opt ->
                    val chip = TextView(app).apply {
                        text = opt.label
                        textSize = 12.5f
                        gravity = Gravity.CENTER
                        setPadding(dp(12), dp(7), dp(12), dp(7))
                        isClickable = true
                        isFocusable = false
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                        setOnClickListener {
                            st.selected = opt.value
                            styleSelectChips(st)
                        }
                    }
                    st.chips.add(chip)
                    chipRow.addView(chip)
                }
                styleSelectChips(st)
                hscroll.addView(chipRow)
                form.addView(hscroll)
                fieldSelect[s.key] = st
            }

            else -> {
                val label = textView(app, labelText, 13f, COLOR_TEXT, bold = true, maxLines = 2)
                label.setPadding(dp(2), dp(10), 0, 0)
                form.addView(label)
                val inputType = when (s.type) {
                    "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                    "secret" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else -> InputType.TYPE_CLASS_TEXT
                }
                val hint = when {
                    !s.placeholder.isNullOrBlank() -> s.placeholder ?: ""
                    !s.help.isNullOrBlank() -> s.help ?: ""
                    s.type == "number" -> {
                        val min = s.min
                        val max = s.max
                        when {
                            min != null && max != null -> "范围 ${numText(min)} ~ ${numText(max)}"
                            min != null -> "不小于 ${numText(min)}"
                            max != null -> "不大于 ${numText(max)}"
                            else -> ""
                        }
                    }

                    else -> ""
                }
                val et = makeInput(app, hint, valueToText(value), inputType)
                fieldEdit[s.key] = et
                form.addView(et)
            }
        }
    }

    private fun makeInput(app: Context, hint: String, initial: String, inputType: Int): EditText = EditText(app).apply {
        this.hint = hint
        setText(initial)
        this.inputType = inputType
        setTextColor(COLOR_TEXT)
        setHintTextColor(COLOR_DIM)
        textSize = 13f
        isSingleLine = true
        background = rounded(COLOR_FIELD_BG, dp(10).toFloat(), 0x33FFFFFF, dp(1))
        setPadding(dp(10), dp(8), dp(10), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(5) }
    }

    private fun styleSelectChips(st: SelectState) {
        st.options.forEachIndexed { i, opt ->
            val chip = st.chips.getOrNull(i) ?: return@forEachIndexed
            val selected = opt.value.toString() == st.selected?.toString()
            chip.background = rounded(if (selected) COLOR_ACCENT else COLOR_BTN_BG, dp(9).toFloat())
            chip.setTextColor(if (selected) COLOR_ON_ACCENT else COLOR_TEXT)
        }
    }

    private fun collectSettings(script: ScriptMeta): Pair<Map<String, Any?>?, String?> {
        val vars = LinkedHashMap<String, Any?>()
        for (s in script.settings) {
            val label = s.label.ifBlank { s.key }
            when (s.type) {
                "switch" -> vars[s.key] = fieldSwitch[s.key]?.isChecked ?: false
                "select" -> {
                    val st = fieldSelect[s.key]
                    if (st == null || st.selected == null) {
                        if (s.required) return null to "「$label」为必选项"
                        vars[s.key] = s.defaultValue
                    } else {
                        vars[s.key] = st.selected
                    }
                }

                "number" -> {
                    val raw = fieldEdit[s.key]?.text?.toString()?.trim().orEmpty()
                    if (raw.isEmpty()) {
                        if (s.required) return null to "「$label」为必填项"
                        vars[s.key] = s.defaultValue
                    } else {
                        val d = raw.toDoubleOrNull() ?: return null to "「$label」需要填数字"
                        s.min?.let { if (d < it) return null to "「$label」不能小于 ${numText(it)}" }
                        s.max?.let { if (d > it) return null to "「$label」不能大于 ${numText(it)}" }
                        vars[s.key] = if (d == Math.rint(d) && !raw.contains('.') && Math.abs(d) < 9.0e15) d.toLong() else d
                    }
                }

                else -> {
                    val raw = fieldEdit[s.key]?.text?.toString().orEmpty()
                    if (s.required && raw.isBlank()) return null to "「$label」为必填项"
                    vars[s.key] = if (raw.isEmpty()) s.defaultValue else raw
                }
            }
        }
        return vars to null
    }

    private fun showSheetError(msg: String) {
        sheetError?.let {
            it.text = msg
            it.visibility = View.VISIBLE
        }
        Log.i(TAG, "settings error: $msg")
    }

    private fun saveSettingsFromSheet(script: ScriptMeta, runAfter: Boolean) {
        val app = appContext ?: return
        val (vars, err) = collectSettings(script)
        if (vars == null) {
            showSheetError(err ?: "参数有误")
            return
        }
        try {
            SettingsStore.save(app, script.id, vars)
        } catch (e: Exception) {
            showSheetError("保存失败：${e.message}")
            return
        }
        if (!runAfter) {
            sheetError?.visibility = View.GONE
            toast(app, "已保存参数：${script.name}")
            return
        }
        if (RunCoordinator.isRunning) {
            showSheetError("已有脚本在运行（${RunCoordinator.currentScriptName ?: ""}），稍后再试")
            return
        }
        if (RunCoordinator.start(app, script, vars)) {
            Log.i(TAG, "run ${script.id} (from settings)")
            closeSheetInternal()
            openLogWindow(script.id)
        } else {
            showSheetError("启动失败：已有脚本在运行")
        }
    }

    // ---------------------------------------------------------- run from overlay

    /** 合并“上次保存值 + schema 默认值”；必填仍为空时返回缺失项的中文说明。 */
    private fun prepareVars(app: Context, script: ScriptMeta): Pair<Map<String, Any?>, String?> {
        val saved = try {
            SettingsStore.load(app, script.id)
        } catch (e: Exception) {
            emptyMap()
        }
        val vars = LinkedHashMap<String, Any?>()
        var missingLabel: String? = null
        for (s in script.settings) {
            val value = if (saved.containsKey(s.key) && saved[s.key] != null) saved[s.key] else s.defaultValue
            vars[s.key] = value
            if (s.required && missingLabel == null) {
                val missing = when (s.type) {
                    "switch" -> false
                    "number" -> value == null
                    else -> value == null || value.toString().isBlank()
                }
                if (missing) missingLabel = s.label.ifBlank { s.key }
            }
        }
        return vars to missingLabel
    }

    private fun runFromOverlay(script: ScriptMeta) {
        val app = appContext ?: return
        if (!enabled) return
        if (RunCoordinator.isRunning) {
            toast(app, "已有脚本在运行（${RunCoordinator.currentScriptName ?: ""}）")
            return
        }
        val (vars, missing) = prepareVars(app, script)
        if (missing != null) {
            showSheetSettings(script.id)
            showSheetError("请先填写「$missing」")
            return
        }
        if (RunCoordinator.start(app, script, vars)) {
            Log.i(TAG, "run ${script.id}")
            if (sheetView != null) closeSheetInternal()
            openLogWindow(script.id)
        } else {
            toast(app, "已有脚本在运行")
        }
    }

    private fun runLastFromOverlay() {
        val app = appContext ?: return
        if (RunCoordinator.isRunning) {
            toast(app, "已有脚本在运行（${RunCoordinator.currentScriptName ?: ""}）")
            return
        }
        val lastId = prefs(app).getString(KEY_LAST, null)
        val script = if (lastId != null) {
            try {
                ScriptStore.loadAll(app).firstOrNull { it.script?.id == lastId }?.script
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        if (script == null) {
            toast(app, "还没运行过脚本，或上次的脚本已被删除")
            return
        }
        runFromOverlay(script)
    }

    // ----------------------------------------------------------------- log window

    private fun ensureLogWindow(app: Context): LinearLayout {
        logWinView?.let { return it }
        val root = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COLOR_CARD_BG, dp(16).toFloat(), COLOR_BORDER_IDLE, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            elevation = dp(10).toFloat()
        }
        val head = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val title = textView(app, "运行日志", 14f, COLOR_TEXT, bold = true, maxLines = 1, ellipsize = true)
        title.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        head.addView(title)

        val pauseBtn = iconButton(app, R.drawable.ic_ov_pause, 30, COLOR_BTN_BG, COLOR_ICON, "暂停/继续") {
            val now = RunCoordinator.togglePause()
            Log.i(TAG, "click log-win pause -> $now")
            logSig = null
            refreshLogWindow()
        }
        (pauseBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        head.addView(pauseBtn)
        val stopBtn = iconButton(app, R.drawable.ic_ov_stop, 30, COLOR_STOP_BG, COLOR_DANGER, "停止") {
            Log.i(TAG, "click log-win stop")
            RunCoordinator.cancel()
            toast(app, "正在停止脚本…")
        }
        (stopBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        head.addView(stopBtn)
        val closeBtn = iconButton(app, R.drawable.ic_ov_close, 30, COLOR_BTN_BG, COLOR_ICON, "关闭日志") {
            Log.i(TAG, "click close logs")
            closeLogWindow()
        }
        head.addView(closeBtn)
        root.addView(head)

        val status = TextView(app).apply {
            textSize = 12f
            setTextColor(COLOR_RUN)
            setPadding(dp(2), dp(5), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(status)
        val sub = TextView(app).apply {
            textSize = 10.5f
            setTextColor(COLOR_DIM)
            setPadding(dp(2), 0, 0, dp(4))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(sub)

        val scroll = ScrollView(app).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(COLOR_FIELD_BG, dp(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { topMargin = dp(4) }
        }
        val box = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        scroll.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        root.addView(scroll)

        val w = minOf(screenW - dp(28), dp(340))
        val h = minOf((screenH * 0.40).toInt(), dp(340))
        val lp = WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - w) / 2
            y = (screenH * 0.14).toInt().coerceAtLeast(minTop() + dp(6))
        }
        try {
            wm?.addView(root, lp)
        } catch (e: Exception) {
            throw RuntimeException("无法添加日志窗口：${e.message}", e)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            root.systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
        }
        logWinView = root
        logWinLp = lp
        logStatusText = status
        logSubText = sub
        logPauseBtn = pauseBtn
        logStopBtn = stopBtn
        logListBox = box
        logScroll = scroll
        return root
    }

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun refreshLogWindow() {
        val app = appContext ?: return
        val v = logWinView ?: return
        val id = logWinScriptId ?: return
        val live = RunCoordinator.isRunning && RunCoordinator.currentScriptId == id
        val logs: List<RunLog>
        val stateLabel: String
        val stateColor: Int
        val subText: String
        val sig: String

        if (live) {
            val pausedNow = RunCoordinator.paused
            val list = RunCoordinator.logs.toList()
            val name = RunCoordinator.currentScriptName?.takeIf { it.isNotBlank() } ?: id
            logs = list
            stateLabel = if (pausedNow) "已暂停" else "运行中"
            stateColor = if (pausedNow) COLOR_PAUSE else COLOR_RUN
            subText = "正在运行：$name"
            sig = "live|$pausedNow|${list.size}|${list.lastOrNull()?.time}"
            logPauseBtn?.visibility = View.VISIBLE
            logPauseBtn?.setImageResource(if (pausedNow) R.drawable.ic_ov_play else R.drawable.ic_ov_pause)
            logPauseBtn?.setColorFilter(if (pausedNow) COLOR_PAUSE else COLOR_ICON)
            logPauseBtn?.contentDescription = if (pausedNow) "继续" else "暂停"
            logStopBtn?.visibility = View.VISIBLE
        } else {
            val saved = RunCoordinator.loadSavedLogs(app, id)
            val st = saved?.state
            logs = saved?.logs ?: emptyList()
            stateLabel = when (st) {
                "SUCCESS" -> "执行成功"
                "FAILED" -> "执行失败"
                "CANCELLED" -> "已停止"
                "RUNNING", "PAUSED" -> "未完成（已中断）"
                else -> "还没运行过"
            }
            stateColor = when (st) {
                "SUCCESS" -> COLOR_RUN
                "FAILED" -> COLOR_DANGER
                "CANCELLED" -> COLOR_PAUSE
                else -> COLOR_DIM
            }
            val name = saved?.scriptName?.takeIf { it.isNotBlank() } ?: id
            subText = if (saved != null) "$name · ${fmtTime(saved.time)}" else "$name · 暂无记录"
            sig = "saved|${saved?.time}|${st}|${logs.size}"
            logPauseBtn?.visibility = View.GONE
            logStopBtn?.visibility = View.GONE
        }

        logStatusText?.text = stateLabel
        logStatusText?.setTextColor(stateColor)
        logSubText?.text = subText

        if (sig != logSig) {
            logSig = sig
            val box = logListBox ?: return
            box.removeAllViews()
            if (logs.isEmpty()) {
                val hint = if (live) "等待日志…" else "还没有运行记录，先运行一次脚本吧"
                val tv = textView(app, hint, 11.5f, COLOR_DIM)
                tv.setPadding(dp(2), dp(8), dp(2), dp(8))
                box.addView(tv)
            } else {
                logs.forEach { e ->
                    val color = when (e.level) {
                        "ERROR" -> COLOR_DANGER
                        "WARN" -> COLOR_PAUSE
                        else -> COLOR_TEXT
                    }
                    val line = TextView(app).apply {
                        text = "[${e.step}] ${e.message}"
                        textSize = 11f
                        setTextColor(color)
                        setPadding(0, dp(2), 0, dp(2))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                    }
                    box.addView(line)
                }
                logScroll?.post { logScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun openLogsFromBrowser(scriptId: String) {
        closeSheetInternal()
        openLogWindow(scriptId)
    }

    private fun toggleLogWindowForCurrent() {
        val id = RunCoordinator.currentScriptId
        if (logWinView != null && logWinScriptId == id) {
            closeLogWindow()
        } else if (id != null) {
            openLogWindow(id)
        }
    }

    private fun openLogWindow(scriptId: String) {
        val app = appContext ?: return
        if (!enabled) return
        if (sheetView != null) closeSheetInternal()
        ensureLogWindow(app)
        logWinScriptId = scriptId
        logSig = null
        applyVisibility()
        refreshAvoidRect()
        refreshLogWindow()
        main.removeCallbacks(logTicker)
        main.post(logTicker)
        scheduleLogLayouts("logs")
        Log.i(TAG, "open logs $scriptId")
    }

    private fun closeLogWindow() {
        main.removeCallbacks(logTicker)
        val v = logWinView ?: return
        try {
            wm?.removeView(v)
        } catch (_: Exception) {
        }
        logWinView = null
        logWinLp = null
        logWinScriptId = null
        logStatusText = null
        logSubText = null
        logPauseBtn = null
        logStopBtn = null
        logListBox = null
        logScroll = null
        logSig = null
        applyVisibility()
        refreshAvoidRect()
        Log.i(TAG, "logs closed")
    }

    // -------------------------------------------------------------- debug layout log

    private fun scheduleLogLayouts(label: String) {
        try {
            main.postDelayed({ logLayouts(label) }, 90)
        } catch (_: Exception) {
        }
    }

    /** 调试用：把当前可见悬浮元素及可点控件的屏幕中心坐标打到 logcat（SwispOverlay）。 */
    private fun logLayouts(label: String) {
        val roots = listOf(handleView, barView, logWinView, sheetView)
        for (root in roots) {
            val r = root ?: continue
            if (r.visibility != View.VISIBLE) continue
            val loc = IntArray(2)
            r.getLocationOnScreen(loc)
            Log.i(TAG, "$label root @ ${loc[0]},${loc[1]} ${r.width}x${r.height}")
            fun walk(v: View) {
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
                val desc: String? = when {
                    v is EditText -> "input('${v.hint ?: ""}'='${v.text}')"
                    v.isClickable && !v.contentDescription.isNullOrEmpty() -> "icon('${v.contentDescription}')"
                    v.isClickable && v is TextView && v.text.isNotEmpty() -> "btn('${v.text}')"
                    else -> null
                }
                if (desc != null) {
                    val l = IntArray(2)
                    v.getLocationOnScreen(l)
                    Log.i(TAG, "  $label item $desc @ ${l[0] + v.width / 2},${l[1] + v.height / 2}")
                }
            }
            walk(r)
        }
    }

    // ------------------------------------------------------------ segment/rect util

    /** 线段与矩形相交（Liang–Barsky 裁剪）。 */
    private fun segmentHitsRect(rect: Rect, x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val dx = x2 - x1
        val dy = y2 - y1
        var t0 = 0f
        var t1 = 1f
        fun clip(p: Float, q: Float): Boolean {
            if (p == 0f) return q >= 0f
            val r = q / p
            if (p < 0f) {
                if (r > t1) return false
                if (r > t0) t0 = r
            } else {
                if (r < t0) return false
                if (r < t1) t1 = r
            }
            return true
        }
        val l = rect.left.toFloat()
        val r = rect.right.toFloat()
        val t = rect.top.toFloat()
        val b = rect.bottom.toFloat()
        return clip(-dx, x1 - l) && clip(dx, r - x1) && clip(-dy, y1 - t) && clip(dy, b - y1)
    }
}
