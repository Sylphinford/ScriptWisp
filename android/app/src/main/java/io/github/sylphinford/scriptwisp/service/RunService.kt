package io.github.sylphinford.scriptwisp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.sylphinford.scriptwisp.MainActivity
import io.github.sylphinford.scriptwisp.R
import io.github.sylphinford.scriptwisp.engine.RunCoordinator
import io.github.sylphinford.scriptwisp.overlay.FloatingOverlay

/**
 * 前台服务：
 * - 脚本运行期间：保活 + 常驻通知（显示脚本名，带「停止」动作）。
 * - 悬浮条开启但未运行脚本时：切换为「待命」通知，保活进程让贴边悬浮球常驻（带「隐藏悬浮条」动作）。
 */
class RunService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "脚本运行与悬浮条",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示正在运行的脚本（可停止），以及悬浮条待命状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                RunCoordinator.cancel()
                return START_NOT_STICKY
            }

            ACTION_HIDE_OVERLAY -> {
                FloatingOverlay.disable(this)
                if (!RunCoordinator.isRunning) stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val name = intent.getStringExtra(EXTRA_NAME) ?: ""
                val standby = intent.getBooleanExtra(EXTRA_STANDBY, false)
                startForeground(NOTIF_ID, buildNotification(name, standby))
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(scriptName: String, standby: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_wisp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
        if (standby) {
            val hideIntent = PendingIntent.getService(
                this,
                3,
                Intent(this, RunService::class.java).setAction(ACTION_HIDE_OVERLAY),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder
                .setContentTitle("ScriptWisp 悬浮条已开启")
                .setContentText("点边缘悬浮球运行脚本；点这里回到 App")
                .addAction(0, "隐藏悬浮条", hideIntent)
        } else {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, RunService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder
                .setContentTitle("ScriptWisp 正在运行")
                .setContentText(scriptName.ifEmpty { "脚本执行中" })
                .addAction(0, "停止", stopIntent)
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "scriptwisp_run"
        const val NOTIF_ID = 1001
        const val ACTION_START = "io.github.sylphinford.scriptwisp.action.RUN_START"
        const val ACTION_STOP = "io.github.sylphinford.scriptwisp.action.RUN_STOP"
        const val ACTION_HIDE_OVERLAY = "io.github.sylphinford.scriptwisp.action.HIDE_OVERLAY"
        const val EXTRA_NAME = "scriptName"
        const val EXTRA_STANDBY = "standby"

        fun start(context: Context, scriptName: String) {
            val intent = Intent(context, RunService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_NAME, scriptName)
            context.startForegroundService(intent)
        }

        /** 悬浮条待命保活。服务通常已在运行（脚本刚结束），用 startService 切换通知即可。 */
        fun startStandby(context: Context) {
            val intent = Intent(context, RunService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_STANDBY, true)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                // 服务不在运行时（例如冷启动恢复悬浮条），退回前台服务启动
                try {
                    context.startForegroundService(intent)
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RunService::class.java))
        }
    }
}
