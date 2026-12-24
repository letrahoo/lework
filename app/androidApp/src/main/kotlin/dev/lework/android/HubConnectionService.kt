package dev.lework.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.lework.platform.logRuntimeEvent
import dev.lework.shared.R as SharedR
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Keep receiving the paired computer's live updates across a brief task switch. */
class HubConnectionService : Service() {
    companion object {
        private const val CHANNEL = "hub_connection"
        private const val NOTIFICATION_ID = 64451
        private const val WINDOW_MS = 5 * 60_000L

        private fun ConsoleUiState.connected() =
            hasEnteredWorkspace && connectionStatus == ConnectionStatus.CONNECTED

        // Owned by the stopped activity. Returning or destroying it cancels the wait.
        suspend fun keepConnected(context: Context, state: StateFlow<ConsoleUiState>) {
            if (!state.value.connected()) return
            val intent = Intent(context, HubConnectionService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: RuntimeException) {
                // Background execution may be restricted. Normal foreground recovery still works.
                logRuntimeEvent("ANDROID", "Hub service unavailable: ${e.javaClass.simpleName}")
                return
            }
            try {
                withTimeoutOrNull(WINDOW_MS) { state.first { !it.connected() } }
            } finally {
                context.stopService(intent)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "主机连接", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(SharedR.drawable.ic_lework_monochrome)
            .setContentTitle("已连接到 Lework Hub 主机")
            .setContentText("后台最多保持 5 分钟，点按返回会话")
            .setContentIntent(open)
            .setSilent(true)
            .setOngoing(true)
            .build()
        try {
            startForeground(NOTIFICATION_ID, notification)
        } catch (e: RuntimeException) {
            logRuntimeEvent("ANDROID", "Hub service not allowed: ${e.javaClass.simpleName}")
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
}
