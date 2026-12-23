package io.github.sylphinford.scriptwisp.alerts

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import io.github.sylphinford.scriptwisp.engine.RunState

/**
 * 脚本任务结束提醒：完成（SUCCESS）或中断（FAILED / CANCELLED）时震动 / 播放通知音。
 * 偏好保存在 scriptwisp_alerts：vibrate、sound（默认都开启，可在首页开关）。
 * 不依赖通知权限：震动用 Vibrator（需 VIBRATE 权限），声音直接播放系统通知铃声。
 */
object RunAlerts {
    private const val TAG = "SwispAlert"
    private const val PREFS = "scriptwisp_alerts"
    private const val KEY_VIBRATE = "vibrate"
    private const val KEY_SOUND = "sound"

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

    /** 脚本结束时调用：成功=完成提醒，失败/取消=中断提醒（节奏更长、响两次）。 */
    fun onRunFinished(context: Context, state: RunState, scriptName: String, summary: String) {
        if (state == RunState.RUNNING) return
        val vibrate = vibrateEnabled(context)
        val sound = soundEnabled(context)
        val success = state == RunState.SUCCESS
        Log.i(TAG, "onRunFinished state=$state script=$scriptName vibrate=$vibrate sound=$sound summary=$summary")
        if (!vibrate && !sound) return
        if (vibrate) vibrate(context, success)
        if (sound) playSound(context, success)
    }

    /** 首页「测试」按钮：按当前开关预览一次完成提醒。 */
    fun preview(context: Context) {
        val vibrate = vibrateEnabled(context)
        val sound = soundEnabled(context)
        Log.i(TAG, "preview vibrate=$vibrate sound=$sound")
        if (vibrate) vibrate(context, true)
        if (sound) playSound(context, true)
    }

    private fun vibrate(context: Context, success: Boolean) {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            // 完成：两下短震；中断：三下长短交替，容易区分
            val pattern = if (success) {
                longArrayOf(0, 70, 90, 180)
            } else {
                longArrayOf(0, 220, 120, 220, 120, 380)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "vibrate failed: ${e.javaClass.simpleName}")
        }
    }

    private fun playSound(context: Context, success: Boolean) {
        playOnce(context)
        if (!success) {
            // 中断（失败/手动停止）再响一次，和完成区分
            Handler(Looper.getMainLooper()).postDelayed({ playOnce(context) }, 480L)
        }
    }

    private fun playOnce(context: Context) {
        try {
            val app = context.applicationContext
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: return
            val ringtone: Ringtone = RingtoneManager.getRingtone(app, uri) ?: return
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
        } catch (e: Exception) {
            Log.w(TAG, "playSound failed: ${e.javaClass.simpleName}")
        }
    }
}
