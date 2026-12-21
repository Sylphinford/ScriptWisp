package io.github.sylphinford.scriptwisp

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import io.github.sylphinford.scriptwisp.debug.DebugServer
import io.github.sylphinford.scriptwisp.overlay.FloatingOverlay
import io.github.sylphinford.scriptwisp.ui.ScriptWispApp
import io.github.sylphinford.scriptwisp.ui.UiSignals

class MainActivity : ComponentActivity() {
    override fun onResume() {
        super.onResume()
        UiSignals.resumeTick++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        collectShare(intent)
        DebugServer.start(applicationContext)
        // 上次开启过悬浮条：App 进程重启后恢复窗口（有权限时）
        FloatingOverlay.restoreIfNeeded(applicationContext)
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    ScriptWispApp()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        collectShare(intent)
    }

    /** 其他 App「分享」脚本 JSON 文本或 .json 文件给 ScriptWisp。 */
    private fun collectShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val stream: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (stream != null) {
            ImportBus.sharedUri = stream.toString()
            return
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (!text.isNullOrBlank()) ImportBus.sharedText = text
    }
}
