package com.gw.sms_gateway

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

// Dipanggil saat HP baru nyala/reboot, saat app baru diupdate, dan tiap 15 menit oleh
// AlarmManager (lihat schedule() di bawah) sebagai "watchdog": kalau servicenya ternyata
// sudah dimatikan paksa oleh sistem (umum di sebagian HP yang agresif membersihkan
// background app), alarm ini akan menyalakannya lagi otomatis.
class GatewayReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val prefs = ctx.getSharedPreferences("gw", Context.MODE_PRIVATE)
        // hanya nyalakan lagi kalau sebelumnya memang sedang dijalankan oleh pengguna
        if (!prefs.getBoolean("want_running", false)) return
        try {
            val svc = Intent(ctx, GatewayService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc) else ctx.startService(svc)
        } catch (_: Throwable) {}
    }

    companion object {
        private const val REQ = 9001

        fun schedule(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = PendingIntent.getBroadcast(
                    ctx, REQ, Intent(ctx, GatewayReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
                )
                val periode = 15 * 60 * 1000L
                am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + periode, periode, pi)
            } catch (_: Throwable) {}
        }

        fun cancel(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = PendingIntent.getBroadcast(
                    ctx, REQ, Intent(ctx, GatewayReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
                )
                am.cancel(pi)
            } catch (_: Throwable) {}
        }
    }
}
