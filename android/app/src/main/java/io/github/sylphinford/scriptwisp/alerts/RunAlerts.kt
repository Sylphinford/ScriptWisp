package io.github.sylphinford.scriptwisp.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.sylphinford.scriptwisp.MainActivity
import io.github.sylphinford.scriptwisp.R
import io.github.sylphinford.scriptwisp.engine.RunState

/**
 * 脚本任务结束提醒：完成（SUCCESS）或中断（FAILED / CANCELLED）时按偏好震动 / 发系统通知（通知音）。
 * 偏好保存在 scriptwisp_alerts：vibrate、sound、vibrate_ms（时长）、vibrate_strength（强度百分比，默认都开启）。
 * - 震动：用 Vibrator 自定义时长与振幅（需 VIBRATE 权限；无振幅控制的设备忽略强度）。
 * - 通知音：走系统通知渠道（IMPORTANCE_HIGH + 默认通知铃声，USAGE_NOTIFICATION），跟随系统通知音量/静音/勿扰，
 *   媒体音量静音不影响；Android 13+ 需授予 POST_NOTIFICATIONS。
 */
object RunAlerts {
    private const val TAG = "SwispAlert"
    private const val PREFS = "scriptwisp_alerts"
    private const val KEY_VIBRATE = "vibrate"
    private const val KEY_SOUND = "sound"
    private const val KEY_VIBRATE_MS = "vibrate_ms"
    private const val KEY_STRENGTH = "vibrate_strength"

    const val CHANNEL_ID = "scriptwisp_alerts_channel"
    const val ALERT_NOTIF_ID = 2002
    const val DEFAULT_VIBRATE_MS = 500L
    const val DEFAULT_STRENGTH = 100

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun vibrateEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_VIBRATE, true)

    fun soundEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SOUND, true)

    fun setVibrate(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_VIBRATE, on).apply()
    }

    fun setSound(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_SOUND, on).apply()
    }

    /** 单次震动持续时长（毫秒），范围 100~3000，默认 500。 */
    fun vibrateDurationMs(context: Context): Long =
        prefs(context).getLong(KEY_VIBRATE_MS, DEFAULT_VIBRATE_MS).coerceIn(100L, 3000L)

    fun setVibrateDurationMs(context: Context, ms: Long) {
        prefs(context).edit().putLong(KEY_VIBRATE_MS, ms.coerceIn(100L, 3000L)).apply()
    }

    /** 震动强度百分比，范围 10~100，默认 100。 */
    fun vibrateStrength(context: Context): Int =
        prefs(context).getInt(KEY_STRENGTH, DEFAULT_STRENGTH).coerceIn(10, 100)

    fun setVibrateStrength(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_STRENGTH, percent.coerceIn(10, 100)).apply()
    }

    /** 通知权限与系统通知开关是否可用（通知音依赖它）。 */
    fun notificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** 脚本结束时调用：成功=完成提醒（1 次震动），失败/取消=中断提醒（2 次震动）。 */
    fun onRunFinished(context: Context, state: RunState, scriptName: String, summary: String) {
        if (state == RunState.RUNNING) return
        val vibrate = vibrateEnabled(context)
        val sound = soundEnabled(context)
        val duration = vibrateDurationMs(context)
        val strength = vibrateStrength(context)
        val success = state == RunState.SUCCESS
        Log.i(
            TAG,
            "onRunFinished state=$state script=$scriptName vibrate=$vibrate(${duration}ms,${strength}%) sound=$sound summary=$summary",
        )
        if (!vibrate && !sound) return
        if (vibrate) vibrate(context, success, duration, strength)
        if (sound) {
            val title = when (state) {
                RunState.SUCCESS -> "脚本完成：$scriptName"
                RunState.FAILED -> "脚本中断（失败）：$scriptName"
                RunState.CANCELLED -> "脚本已停止：$scriptName"
                else -> "脚本结束：$scriptName"
            }
            postAlert(context, title, summary)
        }
    }

    /** 首页「测试」按钮：按当前开关/时长/强度预览一次完成提醒。 */
    fun preview(context: Context) {
        val vibrate = vibrateEnabled(context)
        val sound = soundEnabled(context)
        val duration = vibrateDurationMs(context)
        val strength = vibrateStrength(context)
        Log.i(TAG, "preview vibrate=$vibrate(${duration}ms,${strength}%) sound=$sound")
        if (vibrate) vibrate(context, true, duration, strength)
        if (sound) {
            postAlert(
                context,
                "任务结束提醒（测试）",
                "震动 ${if (vibrate) "${duration}ms / 强度 ${strength}%" else "已关闭"} · 通知音已开启（走系统通知通道）",
            )
        }
    }

    private fun vibrate(context: Context, success: Boolean, durationMs: Long, strengthPercent: Int) {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            // 强度百分比映射到 1..255 振幅；无振幅控制的设备会按默认强度处理
            val amplitude = (strengthPercent.coerceIn(1, 100) * 255 / 100).coerceIn(1, 255)
            val amplitudeControl = vibrator.hasAmplitudeControl()
            Log.i(
                TAG,
                "vibrate success=$success duration=${durationMs}ms strength=${strengthPercent}% amplitude=$amplitude amplitudeControl=$amplitudeControl",
            )
            if (success) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
            } else {
                // 中断：同样时长与强度连续两次，间隔 160ms
                val gap = 160L
                vibrator.vibrate(
                    VibrationEffect.createWaveform(
                        longArrayOf(0L, durationMs, gap, durationMs),
                        intArrayOf(0, amplitude, 0, amplitude),
                        -1,
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "vibrate failed: ${e.javaClass.simpleName}")
        }
    }

    /** 创建/获取提醒渠道：高重要性 + 系统默认通知铃声（使用通知音频属性）。 */
    private fun ensureChannel(context: Context): NotificationManager {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: Settings.System.DEFAULT_NOTIFICATION_URI
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val channel = NotificationChannel(
                CHANNEL_ID,
                "任务结束提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "脚本完成或中断时播放系统通知音"
                setSound(soundUri, attrs)
                enableVibration(false) // 震动由 RunAlerts 按自定义时长/强度单独执行
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
        return nm
    }

    private fun postAlert(context: Context, title: String, text: String) {
        try {
            val app = context.applicationContext
            if (!notificationsAllowed(app)) {
                Log.w(TAG, "通知权限未授予或系统通知已关闭，无法播放通知音（请允许 ScriptWisp 的通知权限）")
                return
            }
            val nm = ensureChannel(app)
            val openIntent = PendingIntent.getActivity(
                app,
                21,
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_wisp)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .build()
            nm.notify(ALERT_NOTIF_ID, notification)
            Log.i(TAG, "通知已发送（通知通道 $CHANNEL_ID）: $title")
        } catch (e: Exception) {
            Log.w(TAG, "postAlert failed: ${e.javaClass.simpleName}")
        }
    }
}
