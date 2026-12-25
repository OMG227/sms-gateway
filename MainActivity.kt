package com.gw.sms_gateway

import android.Manifest.permission.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlin.concurrent.thread

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        Crash.install(this)
        super.onCreate(savedInstanceState)
    }

    private fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val need = mutableListOf(SEND_SMS, READ_SMS, READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) need.add(POST_NOTIFICATIONS)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        return missing.none { it != POST_NOTIFICATIONS }
    }

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        allowed()
        MethodChannel(engine.dartExecutor.binaryMessenger, "gw").setMethodCallHandler { c, r ->
            try {
                val service = Intent(this, GatewayService::class.java)
                when (c.method) {
                    "info" -> r.success(mapOf("token" to Sms.token(this), "sim" to Sms.sim(this), "running" to GatewayService.running))
                    "newToken" -> { Sms.newToken(this); r.success("Token diganti. Login ulang di web") }
                    "setBot" -> { Bot.save(this, c.argument<String>("token")!!, c.argument<String>("chat")!!, c.argument<String>("admin") ?: ""); r.success("Bot disimpan. Kirim /menu di Telegram") }
                    "testBot" -> thread { val hasil = Bot.test(c.argument<String>("token") ?: "", c.argument<String>("chat") ?: ""); runOnUiThread { r.success(hasil) } }
                    "sims" -> r.success(Sms.sims(this))
                    "inbox" -> r.success(Sms.inbox(this, 20))
                    "setSim" -> { Sms.setSim(this, c.arguments as Int); r.success(null) }
                    "start" -> if (allowed()) {
                        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
                        GatewayService.running = true
                        getSharedPreferences("gw", MODE_PRIVATE).edit().putBoolean("want_running", true).apply()
                        GatewayReceiver.schedule(this)
                        r.success(null)
                    } else r.success("Beri izin dulu, lalu nyalakan lagi")
                    "stop" -> {
                        stopService(service)
                        GatewayService.running = false
                        getSharedPreferences("gw", MODE_PRIVATE).edit().putBoolean("want_running", false).apply()
                        GatewayReceiver.cancel(this)
                        r.success(null)
                    }
                    "send" -> {
                        Sms.send(this, c.argument<String>("to")!!, c.argument<String>("text")!!, Sms.sim(this))
                        r.success("Masuk antrean kirim")
                    }
                    else -> r.notImplemented()
                }
            } catch (e: Throwable) {
                r.error("gw", e.message ?: e.javaClass.simpleName, null)
            }
        }
    }
}
