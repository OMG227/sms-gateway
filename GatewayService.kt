package com.gw.sms_gateway

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.*
import java.security.SecureRandom
import kotlin.concurrent.thread

object Sms {
    private fun prefs(c: Context) = c.getSharedPreferences("gw", Context.MODE_PRIVATE)

    fun token(c: Context): String {
        prefs(c).getString("token", null)?.let { if (it.length == 6) return it }
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = SecureRandom()
        val t = (1..6).map { chars[r.nextInt(chars.length)] }.joinToString("")
        prefs(c).edit().putString("token", t).apply()
        return t
    }

    fun newToken(c: Context): String {
        prefs(c).edit().remove("token").apply()
        return token(c)
    }

    fun sim(c: Context) = prefs(c).getInt("sim", 1)
    fun setSim(c: Context, slot: Int) = prefs(c).edit().putInt("sim", slot).apply()

    private fun subs(c: Context) =
        SubscriptionManager.from(c).activeSubscriptionInfoList ?: emptyList()

    fun sims(c: Context) = subs(c).map { mapOf("slot" to it.simSlotIndex + 1, "name" to it.carrierName.toString()) }

    fun send(c: Context, to: String, text: String, slot: Int) {
        require(to.isNotBlank() && text.isNotBlank()) { "Nomor dan pesan wajib diisi" }
        val id = subs(c).firstOrNull { it.simSlotIndex + 1 == slot }?.subscriptionId
            ?: throw IllegalArgumentException("SIM $slot tidak ada")
        @Suppress("DEPRECATION")
        val m = if (Build.VERSION.SDK_INT >= 31)
            c.getSystemService(SmsManager::class.java).createForSubscriptionId(id)
        else SmsManager.getSmsManagerForSubscriptionId(id)
        m.sendMultipartTextMessage(to, null, m.divideMessage(text), null, null)
    }

    fun inbox(c: Context, limit: Int) = read(c, "content://sms/inbox", limit)

    // type 1 = masuk, 2 = terkirim, 4/6 = antre, 5 = gagal
    fun history(c: Context, limit: Int) = read(c, "content://sms", limit, "type IN (1,2,4,5,6)")

    private fun read(c: Context, uri: String, limit: Int, where: String? = null): List<Map<String, Any>> {
        val out = mutableListOf<Map<String, Any>>()
        val slots = subs(c).associate { it.subscriptionId to it.simSlotIndex + 1 }
        c.contentResolver.query(Uri.parse(uri), null, where, null, "date DESC")?.use {
            while (out.size < limit && it.moveToNext()) {
                fun s(n: String) = it.getColumnIndex(n).let { i -> if (i < 0) "" else it.getString(i) ?: "" }
                out.add(mapOf("from" to s("address"), "text" to s("body"), "time" to s("date"), "me" to (s("type").let { t -> t.isNotEmpty() && t != "1" }),
                    "status" to when (s("type")) { "2" -> "terkirim"; "5" -> "gagal"; "4", "6" -> "mengirim"; else -> "" },
                    "sim" to (slots[s("sub_id").toIntOrNull()] ?: 0)))
            }
        }
        return out
    }
}

class GatewayService : Service() {
    companion object { var running = false }
    private var server: ServerSocket? = null
    private var fails = 0
    private var lockedUntil = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("gw", "Gateway", NotificationManager.IMPORTANCE_LOW))
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "gw") else Notification.Builder(this)
        val n = b.setContentTitle("SMS Gateway aktif")
            .setContentText("127.0.0.1:8080").setSmallIcon(android.R.drawable.sym_action_email).build()
        startForeground(1, n)
        running = true
        if (server == null) {
            try {
                val s = ServerSocket(8080, 10, InetAddress.getByName("0.0.0.0"))
                server = s
                thread {
                    while (!s.isClosed) try { s.accept().use { if (it.inetAddress.isSiteLocalAddress || it.inetAddress.isLoopbackAddress) handle(it) } } catch (_: Exception) {}
                }
            } catch (_: Exception) { running = false; stopSelf() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        server?.close()
        server = null
        super.onDestroy()
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 5000
        val input = BufferedInputStream(sock.getInputStream())
        fun line(): String {
            val b = StringBuilder()
            while (b.length < 8192) {
                val x = input.read()
                if (x < 0 || x == '\n'.code) break
                if (x != '\r'.code) b.append(x.toChar())
            }
            return b.toString()
        }
        val parts = line().split(" ")
        if (parts.size < 2) return
        var length = 0
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            if (h.startsWith("content-length:", true)) length = h.substringAfter(":").trim().toInt()
        }
        val body = ByteArray(length.coerceIn(0, 16384))
        var read = 0
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) break
            read += n
        }
        val path = parts[1].substringBefore("?")
        val q = (parts[1].substringAfter("?", "") + "&" + String(body, 0, read)).split("&")
            .filter { it.contains("=") }
            .associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
        fun reply(code: Int, type: String, out: ByteArray) = sock.getOutputStream().run {
            write("HTTP/1.1 $code OK\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(out)
            flush()
        }
        if (parts[0] == "GET" && (path == "/" || path == "/index.html")) {
            reply(200, "text/html", assets.open("index.html").use { it.readBytes() })
            return
        }
        var code = 200
        val res = JSONObject()
        try {
            val now = System.currentTimeMillis()
            if (now < lockedUntil) { code = 429; res.put("error", "Terlalu banyak percobaan, tunggu 1 menit") }
            else if (q["token"] != Sms.token(this)) {
                if (++fails >= 5) { fails = 0; lockedUntil = now + 60_000 }
                code = 401; res.put("error", "token salah")
            }
            else when (path.also { fails = 0 }) {
                "/history" -> res.put("messages", JSONArray(Sms.history(this, q["limit"]?.toInt() ?: 500).map { JSONObject(it) }))
                "/sims" -> res.put("sims", JSONArray(Sms.sims(this).map { JSONObject(it) }))
                "/inbox" -> res.put("inbox", JSONArray(Sms.inbox(this, q["limit"]?.toInt() ?: 20).map { JSONObject(it) }))
                "/send" -> {
                    Sms.send(this, q["to"] ?: "", q["text"] ?: "", q["sim"]?.toInt() ?: Sms.sim(this))
                    res.put("status", "antre")
                }
                else -> { code = 404; res.put("error", "tidak ada") }
            }
        } catch (e: Exception) { code = 400; res.put("error", e.message) }
        reply(code, "application/json", res.toString().toByteArray())
    }
}
