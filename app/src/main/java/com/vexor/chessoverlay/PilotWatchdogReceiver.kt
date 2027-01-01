package com.vexor.chessoverlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Fires while a game should still be running. If the pilot is gone and nobody asked it to stop,
 * the run died (low memory, a crash, the system killing the process) and the board is being
 * left to the opponent, so it says so in a notification instead of ending silently.
 */
class PilotWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val p = context.getSharedPreferences("vexor", Context.MODE_PRIVATE)
            if (!p.getBoolean("pilotActive", false)) return
            if (AutoPilotService.running) return
            p.edit().putBoolean("pilotActive", false).apply()
            val nm = context.getSystemService(NotificationManager::class.java)
            val ch = "vexor_alerts"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(ch) == null) {
                nm.createNotificationChannel(NotificationChannel(ch, "VEXOR alerts", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val pi = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(
                9004,
                NotificationCompat.Builder(context, ch)
                    .setContentTitle("VEXOR pilot stopped")
                    .setContentText("It died without being asked to stop, so the game is no longer being played.")
                    .setSmallIcon(R.drawable.ic_knight)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: Throwable) {}
    }
}
