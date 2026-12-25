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

// Mencatat crash apa pun (dari thread mana pun) ke file internal aplikasi, supaya bisa
// dilihat lewat browser di HP yang sama tanpa perlu PC/adb. Lihat endpoint /crashlog.
object Crash {
    private fun file(c: Context) = java.io.File(c.filesDir, "crash.txt")
    @Volatile private var terpasang = false

    fun install(c: Context) {
        if (terpasang) return
        terpasang = true
        val app = c.applicationContext
        val lama = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                val waktu = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                file(app).writeText("$waktu\nThread: ${t.name}\n\n$sw")
            } catch (_: Throwable) {}
            lama?.uncaughtException(t, e)
        }
    }

    fun baca(c: Context): String = try {
        if (file(c).exists()) file(c).readText() else "Belum ada catatan crash tersimpan."
    } catch (e: Throwable) { "Gagal baca log: ${e.message}" }

    fun hapus(c: Context) { try { file(c).delete() } catch (_: Throwable) {} }
}

object Sms {
    private fun prefs(c: Context) = c.getSharedPreferences("gw", Context.MODE_PRIVATE)
    // level sinyal per slot (0..4, -1 = tidak diketahui), diisi oleh thread gw-tick
    val sinyalCache = java.util.Collections.synchronizedMap(mutableMapOf<Int, Int>())
    fun subId(c: Context, slot: Int): Int? = subs(c).firstOrNull { it.simSlotIndex + 1 == slot }?.subscriptionId
    // nomor SIM: dari pengaturan kalau diisi manual, kalau tidak coba baca dari kartu
    fun nomor(c: Context, slot: Int): String {
        val simpan = prefs(c).getString("nomor$slot", "") ?: ""
        if (simpan.isNotEmpty()) return simpan
        @Suppress("DEPRECATION")
        val n = try { subs(c).firstOrNull { it.simSlotIndex + 1 == slot }?.number } catch (_: Throwable) { null }
        return n?.filter { it.isDigit() } ?: ""
    }
    fun teksSinyal(level: Int?) = when (level) { 4 -> "Sangat kuat"; 3 -> "Kuat"; 2 -> "Sedang"; 1 -> "Lemah"; 0 -> "Tidak ada"; else -> "Tidak diketahui" }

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

    // dibungkus Throwable: di HP/Android lama metode ini bisa melempar Error (bukan Exception)
    // dan sebelumnya bikin seluruh aplikasi crash ("telah berhenti")
    private fun subs(c: Context) = try {
        SubscriptionManager.from(c).activeSubscriptionInfoList ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    fun sims(c: Context) = subs(c).map {
        val slot = it.simSlotIndex + 1
        mapOf("slot" to slot, "name" to it.carrierName.toString(), "nomor" to nomor(c, slot),
            "sinyal" to (sinyalCache[slot] ?: -1), "sinyalTeks" to teksSinyal(sinyalCache[slot]))
    }

    fun send(c: Context, to: String, text: String, slot: Int) {
        require(to.isNotBlank() && text.isNotBlank()) { "Nomor dan pesan wajib diisi" }
        val id = subId(c, slot) ?: throw IllegalArgumentException("SIM $slot tidak ada")
        @Suppress("DEPRECATION")
        val m = if (Build.VERSION.SDK_INT >= 31)
            c.getSystemService(SmsManager::class.java).createForSubscriptionId(id)
        else SmsManager.getSmsManagerForSubscriptionId(id)
        m.sendMultipartTextMessage(to, null, m.divideMessage(text), null, null)
    }

    fun inbox(c: Context, limit: Int, where: String? = null) = read(c, "content://sms/inbox", limit, where)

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
    private var wake: android.os.PowerManager.WakeLock? = null
    private var batReceiver: android.content.BroadcastReceiver? = null
    private var lockedUntil = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        Crash.install(applicationContext)
        try {
            if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("gw", "Gateway", NotificationManager.IMPORTANCE_LOW))
            @Suppress("DEPRECATION")
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "gw") else Notification.Builder(this)
            val n = b.setContentTitle("SMS Gateway aktif")
                .setContentText("127.0.0.1:8080").setSmallIcon(android.R.drawable.sym_action_email).build()
            startForeground(1, n)
        } catch (_: Throwable) {
            // kalau startForeground gagal (dibatasi OEM/OS), tetap lanjut sebagai service biasa
            // daripada crash seluruh aplikasi
        }
        running = true
        try {
            if (wake == null) wake = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "gw:bot").apply { acquire() }
        } catch (_: Throwable) {}
        // pastikan watchdog tetap terjadwal, juga kalau service ini dinyalakan ulang
        // oleh sistem sendiri (START_STICKY) bukan lewat tombol di aplikasi
        GatewayReceiver.schedule(applicationContext)
        try {
            if (batReceiver == null) {
                batReceiver = object : android.content.BroadcastReceiver() {
                    override fun onReceive(ctx: Context, i: Intent) {
                        when (i.action) {
                            Intent.ACTION_BATTERY_LOW -> Bot.peringatan(ctx, "Baterai HP lemah, segera isi daya.")
                            Intent.ACTION_POWER_DISCONNECTED -> Bot.peringatan(ctx, "Charger dicabut dari HP.")
                        }
                    }
                }
                registerReceiver(batReceiver, android.content.IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_LOW); addAction(Intent.ACTION_POWER_DISCONNECTED)
                })
            }
        } catch (_: Throwable) {}
        if (server == null) {
            try {
                // dulu Bot.start() ada DI LUAR try ini: kalau bikin 4 thread sekaligus gagal
                // (umum di HP RAM kecil -> OutOfMemoryError), aplikasi langsung crash saat server dinyalakan.
                Bot.start(applicationContext)
                val s = ServerSocket(8080, 10, InetAddress.getByName("0.0.0.0"))
                server = s
                Thread(null, {
                    while (!s.isClosed) try { s.accept().use { if (it.inetAddress.isSiteLocalAddress || it.inetAddress.isLoopbackAddress) handle(it) } } catch (_: Throwable) {}
                }, "gw-http", 128 * 1024L).apply { isDaemon = true; start() }
            } catch (_: Throwable) { running = false; stopSelf() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        Bot.stop()
        batReceiver?.let { try { unregisterReceiver(it) } catch (_: Throwable) {} }
        batReceiver = null
        wake?.release()
        wake = null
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
        // /ping: tanpa token, buat dicek monitoring uptime (UptimeRobot dll) dari jaringan lokal yang sama
        if (parts[0] == "GET" && path == "/ping") {
            reply(200, "text/plain", "OK".toByteArray())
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
                "/crashlog" -> res.put("log", Crash.baca(this))
                "/crashlog/hapus" -> { Crash.hapus(this); res.put("status", "terhapus") }
                "/bot" -> Bot.config(this).let { b -> b.keys().forEach { k -> res.put(k, b.get(k)) } }
                "/bot/simpan" -> {
                    Bot.save(this, q["bot"] ?: "", q["chat"] ?: "", q["admin"] ?: "", q["grup"] ?: "")
                    res.put("status", "Tersimpan. Tunggu sampai 1 menit, lalu kirim /menu")
                }
                "/bot/tes" -> res.put("status", Bot.test(q["bot"] ?: "", q["chat"] ?: ""))
                "/inbox" -> res.put("inbox", JSONArray(Sms.inbox(this, q["limit"]?.toInt() ?: 20).map { JSONObject(it) }))
                "/send" -> {
                    Sms.send(this, q["to"] ?: "", q["text"] ?: "", q["sim"]?.toInt() ?: Sms.sim(this))
                    res.put("status", "antre")
                }
                else -> { code = 404; res.put("error", "tidak ada") }
            }
        } catch (e: Throwable) { code = 400; res.put("error", e.message ?: e.javaClass.simpleName) }
        reply(code, "application/json", res.toString().toByteArray())
    }
}

object Bot {
    private fun prefs(c: Context) = c.getSharedPreferences("gw", Context.MODE_PRIVATE)
    // offset hanya direset kalau token bot diganti, supaya perintah lama tidak diproses ulang
    fun save(c: Context, token: String, chat: String, admin: String, grup: String) {
        val g = grup.trim()
        require(g.isEmpty() || Regex("^-?\\d{5,}$").matches(g)) { "ID grup harus angka, contoh -1001234567890" }
        val e = prefs(c).edit()
        if (token.trim() != token(c)) e.remove("offset")
        e.putString("bot", token.trim()).putString("chat", chat.trim()).putString("admin", admin.trim()).putString("grup", g).apply()
    }

    fun config(c: Context): JSONObject = JSONObject().put("bot", token(c)).put("chat", chat(c))
        .put("admin", prefs(c).getString("admin", "") ?: "").put("grup", grup(c))

    private val otpKata = Regex("otp|kode|code|verifikasi|verification|pin\\b|passcode|security code|akses masuk|login code|cvv", RegexOption.IGNORE_CASE)
    private val otpAngka = Regex("\\b(\\d{3}[- ]\\d{3}|\\d{4,8}|[A-Z0-9]{5,8})\\b")
    // anti lolos: kalau kata sandi ada tapi pola angka di atas tidak kena, ambil deretan digit terpanjang di pesan
    private fun otpDari(text: String): String? {
        if (!otpKata.containsMatchIn(text)) return null
        otpAngka.find(text)?.let { return it.value.replace(" ", "") }
        return Regex("\\d{3,}").findAll(text).maxByOrNull { it.value.length }?.value
    }
    @Volatile private var gen = 0

    fun stop() { gen++ }

    // thread hemat RAM: stack 128KB (bukan default ~1MB), ditandai daemon
    // supaya nggak menahan proses hidup kalau servicenya sudah berhenti
    private fun liteThread(name: String, block: () -> Unit) {
        Thread(null, block, name, 128 * 1024L).apply { isDaemon = true; start() }
    }

    fun start(c: Context) { try { startInner(c) } catch (_: Throwable) {} }

    // kalau salah satu thread() di bawah gagal dibuat (mis. OutOfMemoryError di HP RAM kecil),
    // sisa fungsi ini tidak ikut gagal berantai berkat try/catch di start() di atas
    private fun startInner(c: Context) {
        val g = ++gen
        // perintah dan tombol
        liteThread("gw-poll") {
            while (g == gen) try {
                if (token(c).isEmpty()) { Thread.sleep(10000); continue }
                val dipakai = token(c)
                val r = api(c, "getUpdates", JSONObject().put("offset", prefs(c).getLong("offset", 0)).put("timeout", 50))
                val a = r.getJSONArray("result")
                if (dipakai != token(c)) continue
                for (i in 0 until a.length()) {
                    if (g != gen) break
                    val u = a.getJSONObject(i)
                    // simpan offset lebih dulu agar SMS tidak terkirim dua kali
                    prefs(c).edit().putLong("offset", u.getLong("update_id") + 1).commit()
                    try { handle(c, u) } catch (e: Throwable) { tampil(c, "Gagal: ${e.message ?: e.javaClass.simpleName}") }
                }
            } catch (_: Throwable) { Thread.sleep(5000) }
        }
        // gabungan: cek SMS baru, cek WiFi putus, dan laporan harian — dulu 3 thread terpisah,
        // sekarang 1 thread saja (tick tiap 8 detik) supaya lebih hemat RAM di HP lama
        liteThread("gw-tick") {
            var lapor = ""
            var sebelumnyaSsid = ssid(c)
            var lastSms = System.currentTimeMillis()
            var tick = 0
            var slotSebelumnya = Sms.sims(c).map { it["slot"] as Int }.toSet()
            val sinyalBuruk = mutableMapOf<Int, Int>()
            while (g == gen) try {
                Thread.sleep(8000)
                tick++
                // SMS baru: hanya dibaca kalau Live SMS / ganti SIM otomatis aktif
                val live = prefs(c).getBoolean("live", false)
                val autosim = prefs(c).getBoolean("autosim", false)
                val otpAktif = prefs(c).getBoolean("otpfilter", false) && grup(c).isNotEmpty()
                if (live || autosim || otpAktif) {
                    for (m in Sms.inbox(c, 10, "date > $lastSms").reversed()) {
                        if (autosim) (m["sim"] as? Int)?.takeIf { it > 0 }?.let { Sms.setSim(c, it) }
                        // SMS OTP cukup satu kartu, jangan dobel dengan Live SMS
                        val sudah = otpAktif && kirimOtp(c, m)
                        if (live && !sudah) kirimPesan(c, "SMS BARU", m)
                        lastSms = (m["time"] as String).toLong()
                    }
                } else lastSms = System.currentTimeMillis()
                // WiFi terputus, SIM dicabut, dan sinyal hilang: tiap ~24 detik
                if (tick % 3 == 0) {
                    val now = ssid(c)
                    if (sebelumnyaSsid != "tidak terbaca" && now == "tidak terbaca") peringatan(c, "WiFi di HP terputus, web tidak bisa diakses.")
                    sebelumnyaSsid = now

                    val simsSekarang = Sms.sims(c)
                    val slotSekarang = simsSekarang.map { it["slot"] as Int }.toSet()
                    (slotSebelumnya - slotSekarang).forEach { peringatan(c, "SIM slot $it dicabut atau tidak terbaca.") }
                    (slotSekarang - slotSebelumnya).forEach { s ->
                        peringatan(c, "SIM slot $s terpasang (${simsSekarang.first { it["slot"] == s }["name"]}).")
                    }
                    slotSebelumnya = slotSekarang

                    simsSekarang.forEach { s ->
                        val slot = s["slot"] as Int
                        val id = Sms.subId(c, slot)
                        val lvl = if (id != null) levelSinyal(c, id) else -1
                        Sms.sinyalCache[slot] = lvl
                        if (lvl in 0..1) {
                            val n = (sinyalBuruk[slot] ?: 0) + 1
                            sinyalBuruk[slot] = n
                            if (n == 3) peringatan(c, "Sinyal SIM slot $slot ${if (lvl == 0) "hilang" else "lemah"}.")
                        } else {
                            if ((sinyalBuruk[slot] ?: 0) >= 3) peringatan(c, "Sinyal SIM slot $slot sudah normal kembali.")
                            sinyalBuruk[slot] = 0
                        }
                    }
                }
                // laporan harian jam 23:59: cek tiap ~32 detik
                if (tick % 4 == 0) {
                    val now = java.util.Calendar.getInstance()
                    val hhmm = "%02d:%02d".format(now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE))
                    val tgl = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.US).format(now.time)
                    if (hhmm == "23:59" && lapor != tgl) { lapor = tgl; laporanHarian(c) }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun token(c: Context) = prefs(c).getString("bot", "") ?: ""
    private fun chat(c: Context) = prefs(c).getString("chat", "") ?: ""

    private fun api(c: Context, method: String, body: JSONObject): JSONObject {
        val h = URL("https://api.telegram.org/bot${token(c)}/$method").openConnection() as HttpURLConnection
        h.connectTimeout = 10000
        h.readTimeout = 65000
        h.doOutput = true
        h.setRequestProperty("Content-Type", "application/json")
        h.outputStream.use { it.write(body.toString().toByteArray()) }
        return JSONObject(h.inputStream.bufferedReader().use { it.readText() })
    }

    private fun say(c: Context, text: String, markup: JSONObject? = null, ke: String = chat(c)): Long? = try {
        val b = JSONObject().put("chat_id", ke).put("text", text.take(4000))
        if (markup != null) b.put("reply_markup", markup)
        api(c, "sendMessage", b).getJSONObject("result").getLong("message_id")
    } catch (_: Throwable) { null }

    // pesan menu/hasil dicatat supaya bisa dihapus saat tombol berikutnya ditekan
    private fun catat(c: Context, id: Long?) {
        if (id == null) return
        val lama = prefs(c).getString("layar", "") ?: ""
        prefs(c).edit().putString("layar", (lama.split(",").filter { it.isNotEmpty() } + id.toString()).takeLast(100).joinToString(",")).apply()
    }

    private fun kembali() = keyboard(baris(tombol("⬅️ Menu", "menu")))

    private fun bar(persen: Int) = "⏳ Sedang memuat menu...\n" + "█".repeat(persen / 10) + "░".repeat(10 - persen / 10) + " $persen%"

    private fun ubah(c: Context, id: Long, text: String, markup: JSONObject? = null) {
        val b = JSONObject().put("chat_id", chat(c)).put("message_id", id).put("text", text.take(4000))
        if (markup != null) b.put("reply_markup", markup)
        api(c, "editMessageText", b)
    }

    // animasi memuat di satu pesan, lalu pesan itu diubah jadi isi menu
    private fun tampil(c: Context, text: String, markup: JSONObject? = kembali()) {
        // kotak balasan (force_reply) tidak bisa dipasang lewat edit, jadi dikirim langsung
        if (markup?.has("force_reply") == true) { catat(c, say(c, text, markup)); return }
        val id = say(c, bar(10))
        if (id == null) { catat(c, say(c, text, markup)); return }
        catat(c, id)
        try {
            for (p in intArrayOf(50, 100)) { Thread.sleep(300); ubah(c, id, bar(p)) }
            ubah(c, id, text, markup)
        } catch (_: Throwable) { catat(c, say(c, text, markup)) }
    }

    private fun hapus(c: Context, vararg tambahan: Long) {
        val ids = ((prefs(c).getString("layar", "") ?: "").split(",").mapNotNull { it.toLongOrNull() }).distinct()
        prefs(c).edit().remove("layar").apply()
        // satu per satu: pesan milik user hanya bisa dihapus kalau bot jadi admin grup
        tambahan.forEach {
            try { api(c, "deleteMessage", JSONObject().put("chat_id", chat(c)).put("message_id", it)) } catch (_: Throwable) {}
        }
        ids.chunked(100).forEach {
            try { api(c, "deleteMessages", JSONObject().put("chat_id", chat(c)).put("message_ids", JSONArray(it))) } catch (_: Throwable) {}
        }
    }

    private fun tombol(text: String, data: String) = JSONObject().put("text", text).put("callback_data", data)
    private fun baris(vararg b: JSONObject) = JSONArray(b.toList())
    private fun keyboard(vararg r: JSONArray) = JSONObject().put("inline_keyboard", JSONArray(r.toList()))

    private fun seting(c: Context) {
        val auto = prefs(c).getBoolean("autosim", false)
        val sims = Sms.sims(c)
        tampil(c, "⚙️ Pengaturan\n\nSIM kirim sekarang: ${Sms.sim(c)}\nGanti SIM otomatis saat SMS masuk: ${if (auto) "AKTIF" else "mati"}", keyboard(
            JSONArray(sims.map { tombol("SIM ${it["slot"]} (${it["name"]})", "pilihsim:${it["slot"]}") }),
            baris(tombol(if (auto) "Ganti SIM otomatis: AKTIF" else "Ganti SIM otomatis: mati", "autosim")),
            baris(tombol("⬅️ Menu", "menu"))))
    }

    private fun menu(c: Context) {
        val live = if (prefs(c).getBoolean("live", false)) "🔔 Live SMS: ON" else "🔕 Live SMS: OFF"
        tampil(c, "📱 SMS GATEWAY\n━━━━━━━━━━━━━━\n🟢 Server aktif\n📶 SSID : ${ssid(c)}\n💳 SIM kirim : ${Sms.sim(c)}\n\nPilih menu:", keyboard(
            baris(tombol("📩 SMS terbaru", "baru"), tombol("🗂 History", "history")),
            baris(tombol("🔍 Cari SMS", "cari"), tombol("📊 Laporan", "laporan")),
            baris(tombol("📈 Mingguan", "minggu")),
            baris(tombol("✉️ Kirim satuan", "satu"), tombol("📨 Kirim bulk", "bulk")),
            baris(tombol(live, "live"), tombol("📄 Export CSV", "export")),
            baris(tombol("🔐 OTP Filter", "otp"), tombol("📢 Pesan ke grup", "pesangrup")),
            baris(tombol("ℹ️ Status", "status"), tombol("⚙️ Pengaturan", "seting"))))
    }

    private fun jam(ms: Long) = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))

    private fun ssid(c: Context): String {
        val w = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        val s = w.connectionInfo?.ssid?.trim('"') ?: ""
        return if (s.isEmpty() || s.contains("unknown")) "tidak terbaca" else s
    }

    // 0895123456789 -> 0895OMG789, nama pengirim dibiarkan
    private fun samar(n: String): String {
        val x = n.replace(Regex("^\\+62"), "0")
        return if (x.length >= 8 && x.all { it.isDigit() }) x.take(4) + "OMG" + x.takeLast(3) else x
    }

    private var namaBot = "" to ""

    // [ Salin kode ] [ Bot SMS ]
    // untukGrup: tombol menuju bot. Di chat bot: tombol menuju grup OTP
    private fun tombolPesan(c: Context, otp: String?, untukGrup: Boolean = false): JSONObject? {
        if (namaBot.first != token(c)) try {
            namaBot = token(c) to api(c, "getMe", JSONObject()).getJSONObject("result").getString("username")
        } catch (_: Throwable) {}
        val b = mutableListOf<JSONObject>()
        if (otp != null) b.add(JSONObject().put("text", "📋 COPY OTP").put("style", "success").put("copy_text", JSONObject().put("text", otp)))
        val link = if (untukGrup) prefs(c).getString("link", "")?.ifEmpty { null }
            ?: if (namaBot.first == token(c)) "https://t.me/${namaBot.second}" else null
        else prefs(c).getString("linkgrup", "")?.ifEmpty { null }
        if (link != null) b.add(JSONObject().put("text", if (untukGrup) "📱 NUMBER" else "💬 GRUP OTP").put("style", "primary").put("url", link))
        return if (b.isEmpty()) null else keyboard(JSONArray(b.toList()))
    }

    // >100 layanan; cocok sebagai kata utuh di nomor+isi SMS, urutan = prioritas kalau ada yang nyangkut dobel
    private val DAFTAR_LAYANAN = listOf("WhatsApp", "Telegram", "Google", "Facebook", "Instagram", "TikTok", "Shopee", "Gojek", "GoPay", "DANA", "OVO", "Grab", "Maxim", "Tokopedia", "Lazada", "BCA", "Mandiri", "BRI", "BNI", "CIMB Niaga", "CIMB", "Danamon", "Permata", "BTN", "BTPN", "Jenius", "Panin", "OCBC", "Maybank", "UOB", "HSBC", "DBS", "Bank Jago", "SeaBank", "Blu", "Bank Neo", "Allo Bank", "Hibank", "Superbank", "Bank Saqu", "Bank Sinarmas", "Mega", "Bukopin", "Commonwealth", "BSI", "Muamalat", "Citibank", "Standard Chartered", "LinkAja", "ShopeePay", "Flip", "Paypal", "Visa", "Mastercard", "Jenius Pay", "i.saku", "Sakuku", "Doku", "Midtrans", "Xendit", "QRIS", "Virtual Account", "Blibli", "Bukalapak", "JD.ID", "Zalora", "Amazon", "Alibaba", "AliExpress", "Temu", "InDrive", "JNE", "J&T", "SiCepat", "AnterAja", "Ninja Xpress", "Pos Indonesia", "Lion Parcel", "Telkomsel", "Indosat", "XL", "Axis", "Tri", "Smartfren", "by.U", "IndiHome", "MyTelkomsel", "X.com", "Twitter", "Snapchat", "LinkedIn", "Pinterest", "Discord", "Line", "WeChat", "Signal", "Viber", "Threads", "YouTube", "Zoom", "Microsoft Teams", "Skype", "Microsoft", "Apple", "Yahoo", "Netflix", "Spotify", "Disney+", "Vidio", "iQiyi", "WeTV", "Steam", "PlayStation", "Xbox", "Mobile Legends", "Free Fire", "PUBG", "Garena", "Epic Games", "Pajak", "BPJS", "Dukcapil", "PLN", "PDAM", "KAI", "Garuda Indonesia", "Traveloka", "Tiket.com", "Agoda", "Booking.com", "Airbnb", "Kredivo", "Akulaku", "Home Credit", "Adakami", "Pegadaian", "Investree", "Modalku", "Pintu", "Indodax", "Binance", "Tokocrypto")

    private fun layanan(m: Map<String, Any>): String {
        val x = "${m["from"]} ${m["text"]}"
        return DAFTAR_LAYANAN
            .firstOrNull { Regex("\\b$it\\b", RegexOption.IGNORE_CASE).containsMatchIn(x) } ?: m["from"] as String
    }

    private val ikonApp = mapOf("WhatsApp" to "🟢", "Telegram" to "✈️", "Google" to "🔍", "Facebook" to "📘", "Instagram" to "📸", "TikTok" to "🎵", "Shopee" to "🛍", "Gojek" to "🛵", "GoPay" to "👛", "DANA" to "💙", "OVO" to "💜", "Grab" to "🚕", "Maxim" to "🚖", "Tokopedia" to "🦉", "Lazada" to "🛒", "BCA" to "🏦", "Mandiri" to "🏦", "BRI" to "🏦", "BNI" to "🏦", "CIMB Niaga" to "🏦", "CIMB" to "🏦", "Danamon" to "🏦", "Permata" to "🏦", "BTN" to "🏦", "BTPN" to "🏦", "Jenius" to "🏦", "Panin" to "🏦", "OCBC" to "🏦", "Maybank" to "🏦", "UOB" to "🏦", "HSBC" to "🏦", "DBS" to "🏦", "Bank Jago" to "🏦", "SeaBank" to "🏦", "Blu" to "🏦", "Bank Neo" to "🏦", "Allo Bank" to "🏦", "Hibank" to "🏦", "Superbank" to "🏦", "Bank Saqu" to "🏦", "Bank Sinarmas" to "🏦", "Mega" to "🏦", "Bukopin" to "🏦", "Commonwealth" to "🏦", "BSI" to "🏦", "Muamalat" to "🏦", "Citibank" to "🏦", "Standard Chartered" to "🏦", "LinkAja" to "💗", "ShopeePay" to "🧡", "Flip" to "🔄", "Paypal" to "💳", "Visa" to "💳", "Mastercard" to "💳", "Jenius Pay" to "💙", "i.saku" to "👛", "Sakuku" to "👛", "Doku" to "💳", "Midtrans" to "💳", "Xendit" to "💳", "QRIS" to "🔳", "Virtual Account" to "🏧", "Blibli" to "🟦", "Bukalapak" to "🟢", "JD.ID" to "🟥", "Zalora" to "🛍", "Amazon" to "📦", "Alibaba" to "📦", "AliExpress" to "📦", "Temu" to "📦", "InDrive" to "🚗", "JNE" to "📦", "J&T" to "📦", "SiCepat" to "📦", "AnterAja" to "📦", "Ninja Xpress" to "📦", "Pos Indonesia" to "📮", "Lion Parcel" to "📦", "Telkomsel" to "📶", "Indosat" to "📶", "XL" to "📶", "Axis" to "📶", "Tri" to "📶", "Smartfren" to "📶", "by.U" to "📶", "IndiHome" to "🌐", "MyTelkomsel" to "📶", "X.com" to "✖️", "Twitter" to "🐦", "Snapchat" to "👻", "LinkedIn" to "💼", "Pinterest" to "📌", "Discord" to "🎮", "Line" to "💚", "WeChat" to "💬", "Signal" to "🔒", "Viber" to "💜", "Threads" to "🧵", "YouTube" to "▶️", "Zoom" to "📹", "Microsoft Teams" to "📹", "Skype" to "📞", "Microsoft" to "🪟", "Apple" to "🍎", "Yahoo" to "🟣", "Netflix" to "🎬", "Spotify" to "🎧", "Disney+" to "🏰", "Vidio" to "📺", "iQiyi" to "📺", "WeTV" to "📺", "Steam" to "🎮", "PlayStation" to "🎮", "Xbox" to "🎮", "Mobile Legends" to "🎮", "Free Fire" to "🎮", "PUBG" to "🎮", "Garena" to "🎮", "Epic Games" to "🎮", "Pajak" to "📄", "BPJS" to "🏥", "Dukcapil" to "🪪", "PLN" to "⚡", "PDAM" to "🚰", "KAI" to "🚆", "Garuda Indonesia" to "✈️", "Traveloka" to "🧳", "Tiket.com" to "🧳", "Agoda" to "🧳", "Booking.com" to "🧳", "Airbnb" to "🏠", "Kredivo" to "💳", "Akulaku" to "💳", "Home Credit" to "💳", "Adakami" to "💳", "Pegadaian" to "🏦", "Investree" to "💳", "Modalku" to "💳", "Pintu" to "₿", "Indodax" to "₿", "Binance" to "₿", "Tokocrypto" to "₿")

    private fun esc(x: String) = x.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    // kartu tabel (Rich Message) untuk grup, disamarkan
    // Kalau ditolak Telegram, pakai kartu teks biasa
    private fun kirimKartu(c: Context, m: Map<String, Any>, otp: String): Boolean {
        var n = nomorSim(c, m["sim"]).removePrefix("+")
        if (n.startsWith("0")) n = "62" + n.drop(1)
        val indo = n.startsWith("62")
        val app = layanan(m)
        val tujuan = grupUntuk(c, m["sim"])
        val nomor = when {
            n.isEmpty() -> "SIM ${m["sim"]}"
            n.length >= 8 -> n.take(if (indo) 2 else 3) + "<sup>OMG</sup>" + n.takeLast(3)
            else -> "OMG"
        }
        fun rahasia(x: String) = "<tg-spoiler>$x</tg-spoiler>"
        val prefix = n.take(6).ifEmpty { "-" }
        val html = "<h4>🚨 OMG OTP PANEL 🚨</h4><hr/>" +
            "<table bordered>" +
            "<tr><td colspan=\"2\" align=\"center\">📱 SERVICE : <b>${esc(app)}</b></td></tr>" +
            "<tr><td align=\"center\">${if (indo) "#ID " else ""}$nomor</td><td align=\"center\">🛡 <code>OMG</code></td></tr>" +
            "<tr><td align=\"center\">⏳ ${rahasia(esc(otp))}</td><td align=\"center\">🌐 ${if (indo) "#IND" else "-"}</td></tr>" +
            "<tr><td colspan=\"2\" align=\"center\">🔢 PREFIX : ${rahasia(prefix)}</td></tr>" +
            "</table><hr/>"

        val tombol = tombolPesan(c, null, true)?.getJSONArray("inline_keyboard")?.getJSONArray(0)?.getJSONObject(0)
        val salin = JSONObject().put("text", "📋 COPY OTP").put("style", "success")
            .put("copy_text", JSONObject().put("text", otp))
        val papan = JSONArray().put(JSONArray().put(salin))
        if (tombol != null) papan.put(JSONArray().put(tombol.put("text", "💻 Panel")))
        val markup = JSONObject().put("inline_keyboard", papan)

        return try {
            api(c, "sendRichMessage", JSONObject().put("chat_id", tujuan)
                .put("rich_message", JSONObject().put("html", html).put("skip_entity_detection", true))
                .put("reply_markup", markup))
            true
        } catch (_: Throwable) {
            val teks = esc(kartuOtp(c, m, otp, true))
                .replace("OTP : ${esc(otp)}", "OTP : <tg-spoiler>${esc(otp)}</tg-spoiler>")
                .replace("PREFIX : ${n.take(4).ifEmpty { "-" }}", "PREFIX : <tg-spoiler>$prefix</tg-spoiler>")
            val b = JSONObject().put("chat_id", tujuan).put("text", teks.take(4000)).put("parse_mode", "HTML").put("reply_markup", markup)
            try { api(c, "sendMessage", b); true } catch (_: Throwable) { false }
        }
    }

    // kartu PM: nomor, OTP, service, prefix, isi SMS dalam kutipan
    private fun kirimKartuPm(c: Context, m: Map<String, Any>, otp: String): Boolean {
        var n = nomorSim(c, m["sim"]).removePrefix("+")
        if (n.startsWith("0")) n = "62" + n.drop(1)
        val app = layanan(m)
        val teks = "🗨️ <b>SMS RECEIVED</b>\n\n" +
            "📞 ɴᴜᴍʙᴇʀ: ${n.ifEmpty { "SIM ${m["sim"]}" }}\n" +
            "🔑 ᴏᴛᴘ: ${esc(otp)}\n" +
            "🏷 sɪᴅ: ${esc(app)} ${ikonApp[app] ?: "📱"}\n" +
            "🔢 ᴘʀᴇғɪx: ${n.take(6).ifEmpty { "-" }}\n" +
            "💬 sᴍs:\n" +
            "<blockquote>${esc((m["text"] as String).take(3000))}</blockquote>"
        val papan = JSONArray().put(JSONArray().put(JSONObject().put("text", otp).put("style", "success")
            .put("copy_text", JSONObject().put("text", otp))))
        val tombolGrup = tombolPesan(c, null, false)?.getJSONArray("inline_keyboard")?.getJSONArray(0)?.getJSONObject(0)
        if (tombolGrup != null) papan.put(JSONArray().put(tombolGrup.put("text", "💬 GRUP OTP")))
        return try {
            api(c, "sendMessage", JSONObject().put("chat_id", chat(c)).put("text", teks).put("parse_mode", "HTML")
                .put("reply_markup", JSONObject().put("inline_keyboard", papan)))
            true
        } catch (_: Throwable) { false }
    }

    // nomor SIM penerima: dari pengaturan, kalau kosong coba baca dari kartu
    private fun nomorSim(c: Context, slot: Any?): String = (slot as? Int)?.let { Sms.nomor(c, it) } ?: ""

    // TelephonyManager per subscription (API 26+); di bawah itu pakai TelephonyManager default (device, bukan per-SIM)
    private fun teleManager(c: Context, subId: Int): android.telephony.TelephonyManager? = try {
        val base = c.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
        if (Build.VERSION.SDK_INT >= 26) base.createForSubscriptionId(subId) else base
    } catch (_: Throwable) { null }

    // level sinyal 0 (tidak ada) .. 4 (sangat kuat), -1 kalau tidak bisa dibaca (API lama/izin)
    private fun levelSinyal(c: Context, subId: Int): Int = try {
        if (Build.VERSION.SDK_INT >= 29) teleManager(c, subId)?.signalStrength?.level ?: -1 else -1
    } catch (_: Throwable) { -1 }

    private fun kartuOtp(c: Context, m: Map<String, Any>, otp: String, untukGrup: Boolean): String {
        var n = nomorSim(c, m["sim"]).removePrefix("+")
        if (n.startsWith("0")) n = "62" + n.drop(1)
        val indo = n.startsWith("62")
        val tampilNomor = when {
            n.isEmpty() -> "SIM ${m["sim"]}"
            !untukGrup -> "+$n"
            n.length >= 8 -> n.take(4) + "OMG" + n.takeLast(3)
            else -> "OMG"
        }
        val garis = "━━━━━━━━━━━━━━━"
        return if (untukGrup) "🚨 OMG OTP PANEL 🚨\n$garis\n📱 SERVICE : ${layanan(m)}\n📞 NUMBER : $tampilNomor\n🔑 OTP : $otp\n🔢 PREFIX : ${n.take(4).ifEmpty { "-" }}\n$garis"
        else "🎉 NEW OTP RECEIVED\n$garis\n📞 $tampilNomor${if (indo) " #ID 🇮🇩" else ""}\n${ikonApp[layanan(m)] ?: "📱"} ${layanan(m)}\n🔑 OTP: $otp\n$garis"
    }

    private fun kirimPesan(c: Context, judul: String, m: Map<String, Any>, layar: Boolean = false) {
        val text = m["text"] as String
        val arah = if (m["me"] == true) "Ke" else "Dari"
        val otp = otpDari(text)
        val kartu = Sms.sims(c).firstOrNull { it["slot"] == m["sim"] }?.get("name") ?: "tidak diketahui"
        val id = say(c, listOf(
            "━━━ $judul ━━━",
            "SSID  : ${ssid(c)}",
            "Waktu : ${jam((m["time"] as String).toLong())}",
            "$arah  : ${samar(m["from"] as String)}",
            "SIM   : ${m["sim"]} ($kartu)",
            "",
            "Pesan:",
            text).joinToString("\n"),
            tombolPesan(c, otp))
        if (layar) catat(c, id)
    }

    private fun grup(c: Context) = prefs(c).getString("grup", "") ?: ""
    // grup tujuan per SIM: pakai override grup1/grup2 kalau diatur, kalau tidak pakai grup umum
    private fun grupUntuk(c: Context, slot: Any?): String =
        (slot as? Int)?.let { prefs(c).getString("grup$it", "")?.ifEmpty { null } } ?: grup(c)

    // kirim kartu OTP ke grup (tombol ke bot) dan ke chat bot (tombol ke grup)
    private fun kirimOtp(c: Context, m: Map<String, Any>): Boolean {
        val otp = otpDari(m["text"] as String) ?: return false
        kirimKartu(c, m, otp)
        if (chat(c) != grupUntuk(c, m["sim"])) kirimKartuPm(c, m, otp)
        return true
    }

    // copyMessage: teks, foto, video, file ikut terkirim tanpa label "diteruskan"
    private fun salinKeGrup(c: Context, idPesan: Long): Boolean = try {
        api(c, "copyMessage", JSONObject().put("chat_id", grup(c)).put("from_chat_id", chat(c)).put("message_id", idPesan))
        true
    } catch (_: Throwable) { false }

    private fun menuOtp(c: Context) {
        val aktif = prefs(c).getBoolean("otpfilter", false)
        fun ovr(slot: Int) = prefs(c).getString("grup$slot", "")?.ifEmpty { null } ?: "pakai ID grup umum"
        tampil(c, "🔐 OTP FILTER\n━━━━━━━━━━━━━━\nStatus : ${if (aktif) "🟢 AKTIF" else "🔴 mati"}\n👥 ID grup (umum) : ${grup(c).ifEmpty { "belum diatur" }}\n👥 Grup khusus SIM 1 : ${ovr(1)}\n👥 Grup khusus SIM 2 : ${ovr(2)}\n🤖 Link bot : ${prefs(c).getString("link", "")?.ifEmpty { null } ?: "otomatis"}\n💬 Link grup : ${prefs(c).getString("linkgrup", "")?.ifEmpty { null } ?: "belum diatur"}\n📞 SIM 1 : ${nomorSim(c, 1).ifEmpty { "belum diatur" }}\n📞 SIM 2 : ${nomorSim(c, 2).ifEmpty { "belum diatur" }}\n\nKirim /id di grup untuk melihat ID-nya.", keyboard(
            baris(tombol(if (aktif) "🔴 Matikan filter" else "🟢 Aktifkan filter", "otptoggle")),
            baris(tombol("👥 Set ID grup", "setgrup"), tombol("📞 Set nomor", "setnomor")),
            baris(tombol("👥 Grup SIM 1", "setgrup1"), tombol("👥 Grup SIM 2", "setgrup2")),
            baris(tombol("🤖 Set link bot", "setlink"), tombol("💬 Set link grup", "setlinkgrup")),
            baris(tombol("🧪 Tes kirim ke grup", "tesgrup")),
            baris(tombol("⬅️ Menu", "menu"))))
    }

    private const val TANYA_GRUP = "👥 Balas pesan ini: ID grup umum (contoh -1001234567890)"
    private const val TANYA_GRUP1 = "👥 Balas pesan ini: ID grup khusus SIM 1, atau - untuk pakai ID grup umum"
    private const val TANYA_GRUP2 = "👥 Balas pesan ini: ID grup khusus SIM 2, atau - untuk pakai ID grup umum"
    private const val TANYA_LINK = "🔗 Balas pesan ini: link (https://...) atau - untuk kembali ke link bot"
    private const val TANYA_LINKGRUP = "💬 Balas pesan ini: link grup (https://t.me/...) atau - untuk hapus"
    private const val TANYA_NOMOR = "📞 Balas pesan ini: slot|nomor (contoh 1|628123456789)"
    private const val TANYA_SATU = "✉️ Balas pesan ini: nomor|isi pesan"
    private const val TANYA_BULK = "📨 Balas pesan ini: nomor1,nomor2|isi pesan (maks. 50)"
    private const val TANYA_PESAN = "📢 Balas pesan ini: isi pesan untuk grup (teks, foto, video, atau file)"
    private const val TANYA_CARI = "🔍 Balas pesan ini: kata kunci yang dicari"

    private fun normNomor(n: String) = n.replace(Regex("[\\s-]"), "").replace(Regex("^\\+62"), "0")

    // cek status kirim beberapa detik setelah bot mengirim SMS
    private fun laporStatusKirim(c: Context, nomor: String, waktuKirim: Long) {
        liteThread("gw-status") {
            Thread.sleep(10000)
            val m = Sms.history(c, 30).firstOrNull { it["me"] == true && (it["time"] as String).toLong() >= waktuKirim && normNomor(it["from"] as String) == normNomor(nomor) }
            say(c, "Status kirim ke ${samar(nomor)}: " + when (m?.get("status")) {
                "terkirim" -> "terkirim"
                "gagal" -> "gagal, HP akan mencoba lagi"
                "mengirim" -> "masih dikirim, cek lagi nanti"
                else -> "belum ada laporan dari jaringan"
            })
        }
    }

    // /cari kata kunci
    private fun cari(c: Context, q: String) {
        if (q.isEmpty()) { tampil(c, "Format: /cari kata kunci"); return }
        val hasil = Sms.history(c, 500).filter { (it["from"] as String).contains(q, true) || (it["text"] as String).contains(q, true) }.take(15)
        tampil(c, if (hasil.isEmpty()) "Tidak ada SMS cocok \"$q\"" else hasil.joinToString("\n\n") {
            "${jam((it["time"] as String).toLong())} ${if (it["me"] == true) "ke" else "dari"} ${samar(it["from"] as String)}\n${(it["text"] as String).take(150)}"
        })
    }

    // laporan SMS masuk/terkirim/gagal hari ini
    private fun laporanHarian(c: Context, layar: Boolean = false) {
        val hariIni = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.US).format(java.util.Date())
        val h = Sms.history(c, 1000).filter { jam((it["time"] as String).toLong()).startsWith(hariIni) }
        val perLayanan = h.filter { it["me"] != true }.groupingBy { layanan(it) }.eachCount()
            .entries.sortedByDescending { it.value }.take(10)
            .joinToString("\n") { (nama, n) -> "${ikonApp[nama] ?: "📱"} $nama : $n" }.ifEmpty { "-" }
        val isi = "📊 Laporan harian $hariIni\n\nSMS masuk : ${h.count { it["me"] != true }}\nTerkirim  : ${h.count { it["status"] == "terkirim" }}\nGagal     : ${h.count { it["status"] == "gagal" }}\n\nPer layanan:\n$perLayanan"
        if (layar) tampil(c, isi) else say(c, isi)
    }

    // grafik batang teks 7 hari terakhir, dihitung dari SMS masuk
    private fun laporanMingguan(c: Context, layar: Boolean = false) {
        val now = System.currentTimeMillis()
        val h = Sms.history(c, 5000).filter { (it["time"] as String).toLongOrNull()?.let { t -> t >= now - 7L * 86_400_000 } == true && it["me"] != true }
        val fmtHari = java.text.SimpleDateFormat("dd/MM", java.util.Locale.US)
        val fmtTgl = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.US)
        val perHari = (6 downTo 0).map { d ->
            val cal = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -d) }
            fmtHari.format(cal.time) to h.count { jam((it["time"] as String).toLong()).startsWith(fmtTgl.format(cal.time)) }
        }
        val maks = (perHari.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)
        val grafik = perHari.joinToString("\n") { (l, n) -> "$l ${"█".repeat((n * 10 / maks).coerceAtLeast(if (n > 0) 1 else 0))} $n" }
        val isi = "📈 Statistik 7 hari terakhir\n━━━━━━━━━━━━━━\nSMS masuk per hari:\n$grafik\n\nTotal masuk : ${h.size}"
        if (layar) tampil(c, isi) else say(c, isi)
    }

    // dipanggil dari receiver (main thread), jadi jaringan harus di thread lain
    fun peringatan(c: Context, pesan: String) = liteThread("gw-warn") { say(c, "⚠️ PERINGATAN: $pesan") }

    private fun adminList(c: Context) = (prefs(c).getString("admin", "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
    // daftar admin kosong = semua anggota grup boleh kirim
    private fun isAdmin(c: Context, userId: Long) = adminList(c).let { it.isEmpty() || it.contains(userId.toString()) }

    // dipanggil dari aplikasi (tombol "Tes bot"), pakai token/chat yang sedang diketik, belum tentu sudah disimpan
    fun test(token: String, chat: String): String = try {
        val h = URL("https://api.telegram.org/bot${token.trim()}/sendMessage").openConnection() as HttpURLConnection
        h.connectTimeout = 8000; h.readTimeout = 8000; h.doOutput = true; h.requestMethod = "POST"
        h.setRequestProperty("Content-Type", "application/json")
        h.outputStream.use { it.write(JSONObject().put("chat_id", chat.trim()).put("text", "Tes koneksi SMS Gateway berhasil.").toString().toByteArray()) }
        if (h.responseCode in 200..299) "Berhasil, cek pesan di grup Telegram" else {
            val e = (h.errorStream ?: h.inputStream).bufferedReader().use { it.readText() }
            "Gagal: " + (try { JSONObject(e).optString("description", e) } catch (_: Exception) { e })
        }
    } catch (e: Exception) { "Gagal: ${e.message}" }

    // kirim file csv ke grup
    private fun kirimFile(c: Context, namaFile: String, isi: ByteArray, caption: String) {
        val bd = "gw" + System.currentTimeMillis()
        val h = URL("https://api.telegram.org/bot${token(c)}/sendDocument").openConnection() as HttpURLConnection
        h.doOutput = true; h.requestMethod = "POST"
        h.setRequestProperty("Content-Type", "multipart/form-data; boundary=$bd")
        h.outputStream.use { out ->
            fun field(n: String, v: String) = out.write("--$bd\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n$v\r\n".toByteArray())
            field("chat_id", chat(c)); field("caption", caption)
            out.write("--$bd\r\nContent-Disposition: form-data; name=\"document\"; filename=\"$namaFile\"\r\nContent-Type: text/csv\r\n\r\n".toByteArray())
            out.write(isi)
            out.write("\r\n--$bd--\r\n".toByteArray())
        }
        h.inputStream.use { it.readBytes() }
    }

    private fun csvHistory(c: Context): ByteArray {
        fun esc(x: String) = "\"" + x.replace("\"", "\"\"") + "\""
        val sb = StringBuilder("\uFEFFWaktu,Arah,Nomor,SIM,Status,Pesan\n")
        for (m in Sms.history(c, 1000)) sb.append(esc(jam((m["time"] as String).toLong()))).append(",")
            .append(if (m["me"] == true) "Keluar" else "Masuk").append(",")
            .append(esc(samar(m["from"] as String))).append(",").append(m["sim"]).append(",")
            .append(esc(m["status"] as? String ?: "")).append(",").append(esc(m["text"] as String)).append("\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private var pendingBulk: Triple<List<String>, String, Int>? = null

    private fun kirimBanyak(c: Context, nomor: List<String>, isi: String, sim: Int) {
        var ok = 0
        val waktuKirim = System.currentTimeMillis()
        for ((i, n) in nomor.withIndex()) {
            try { Sms.send(c, n, isi, sim); ok++; laporStatusKirim(c, n, waktuKirim) } catch (e: Throwable) { say(c, "$n gagal: ${e.message ?: e.javaClass.simpleName}") }
            if (i < nomor.size - 1) Thread.sleep(3000)
        }
        say(c, "Masuk antrean: $ok/${nomor.size}\nJam: ${jam(waktuKirim)}", kembali())
    }

    private fun handle(c: Context, u: JSONObject) {
        val cb = u.optJSONObject("callback_query")
        val msg = cb?.optJSONObject("message") ?: u.optJSONObject("message") ?: return
        val idChat = msg.getJSONObject("chat").getLong("id").toString()
        if (cb == null && msg.optString("text").substringBefore("@") == "/id") { say(c, "🆔 ID chat ini: $idChat", ke = idChat); return }
        // hanya chat id yang didaftarkan
        if (msg.getJSONObject("chat").getLong("id").toString() != chat(c)) return
        if (cb != null) {
            api(c, "answerCallbackQuery", JSONObject().put("callback_query_id", cb.getString("id")))
            val tanya = JSONObject().put("force_reply", true)
            hapus(c, msg.getLong("message_id"))
            when (cb.getString("data")) {
                "baru" -> {
                    Sms.inbox(c, 5).reversed().forEach { kirimPesan(c, "SMS MASUK", it, true) }
                    tampil(c, "📩 5 SMS terbaru")
                }
                "history" -> tampil(c, Sms.history(c, 15).joinToString("\n\n") {
                    "${jam((it["time"] as String).toLong())} ${if (it["me"] == true) "ke" else "dari"} ${samar(it["from"] as String)}\n${(it["text"] as String).take(150)}"
                }.ifEmpty { "📭 Belum ada SMS" }.let { "🗂 HISTORY SMS\n━━━━━━━━━━━━━━\n$it" })
                "satu" -> if (isAdmin(c, cb.getJSONObject("from").getLong("id"))) tampil(c, TANYA_SATU, tanya) else tampil(c, "Hanya admin yang boleh mengirim SMS.")
                "bulk" -> if (isAdmin(c, cb.getJSONObject("from").getLong("id"))) tampil(c, TANYA_BULK, tanya) else tampil(c, "Hanya admin yang boleh mengirim SMS.")
                "bulkkirim" -> pendingBulk?.let { (n, t, s) -> pendingBulk = null; kirimBanyak(c, n, t, s) } ?: tampil(c, "Tidak ada kiriman bulk yang tertunda.")
                "bulkbatal" -> { pendingBulk = null; tampil(c, "Kirim bulk dibatalkan.") }
                "export" -> try {
                    kirimFile(c, "history.csv", csvHistory(c), "Riwayat SMS")
                    tampil(c, "📄 File terkirim")
                } catch (e: Throwable) { tampil(c, "Gagal export: ${e.message ?: e.javaClass.simpleName}") }
                "cari" -> tampil(c, TANYA_CARI, tanya)
                "pesangrup" -> tampil(c, when {
                    !isAdmin(c, cb.getJSONObject("from").getLong("id")) -> "⛔ Hanya admin yang boleh mengirim ke grup."
                    grup(c).isEmpty() -> "⚠️ Set ID grup dulu di menu OTP Filter."
                    else -> TANYA_PESAN
                }, if (isAdmin(c, cb.getJSONObject("from").getLong("id")) && grup(c).isNotEmpty()) tanya else kembali())
                "laporan" -> laporanHarian(c, true)
                "minggu" -> laporanMingguan(c, true)
                "otp" -> menuOtp(c)
                "otptoggle", "setgrup", "setgrup1", "setgrup2", "setlink", "setlinkgrup", "setnomor", "tesgrup" -> {
                    if (!isAdmin(c, cb.getJSONObject("from").getLong("id"))) tampil(c, "⛔ Hanya admin yang boleh mengubah OTP filter.")
                    else when (cb.getString("data")) {
                        "setgrup" -> tampil(c, TANYA_GRUP, tanya)
                        "setgrup1" -> tampil(c, TANYA_GRUP1, tanya)
                        "setgrup2" -> tampil(c, TANYA_GRUP2, tanya)
                        "setlink" -> tampil(c, TANYA_LINK, tanya)
                        "setlinkgrup" -> tampil(c, TANYA_LINKGRUP, tanya)
                        "setnomor" -> tampil(c, TANYA_NOMOR, tanya)
                        "tesgrup" -> tampil(c, if (grupUntuk(c, Sms.sim(c)).isNotEmpty() && kirimKartu(c, mapOf("from" to "TES", "text" to "WhatsApp OTP 123456", "sim" to Sms.sim(c)), "123456"))
                            "✅ Terkirim ke grup" else "❌ Gagal. Cek ID grup dan pastikan bot sudah dimasukkan ke grup.")
                        else -> {
                            if (grup(c).isEmpty()) tampil(c, "⚠️ Set ID grup dulu.")
                            else { prefs(c).edit().putBoolean("otpfilter", !prefs(c).getBoolean("otpfilter", false)).apply(); menuOtp(c) }
                        }
                    }
                }
                "live" -> { prefs(c).edit().putBoolean("live", !prefs(c).getBoolean("live", false)).apply(); menu(c) }
                "menu" -> menu(c)
                "status" -> tampil(c, "ℹ️ STATUS\n━━━━━━━━━━━━━━\n🟢 Server aktif\n📶 SSID: ${ssid(c)}\n🕒 Jam: ${jam(System.currentTimeMillis())}\n💳 SIM kirim: ${Sms.sim(c)}")
                "seting" -> seting(c)
                "autosim" -> { prefs(c).edit().putBoolean("autosim", !prefs(c).getBoolean("autosim", false)).apply(); seting(c) }
                else -> if (cb.getString("data").startsWith("pilihsim")) {
                    Sms.setSim(c, cb.getString("data").substringAfter(":").toInt()); seting(c)
                }
            }
            return
        }
        val text = msg.optString("text")
        val asal = msg.optJSONObject("reply_to_message")?.optString("text")
        val idPesan = msg.getLong("message_id")
        if (asal == TANYA_CARI) { hapus(c, idPesan); cari(c, text.trim()); return }
        if (asal == TANYA_PESAN) {
            if (!isAdmin(c, msg.optJSONObject("from")?.optLong("id") ?: -1L)) { hapus(c, idPesan); tampil(c, "⛔ Hanya admin yang boleh mengirim ke grup."); return }
            // disalin dulu, baru dihapus: pesan yang sudah dihapus tidak bisa disalin
            val ok = salinKeGrup(c, idPesan)
            // kalau chat bot = grup itu sendiri, atau gagal, pesan asli jangan dihapus
            if (ok && chat(c) != grup(c)) hapus(c, idPesan) else hapus(c)
            tampil(c, if (ok) "✅ Pesan terkirim ke grup" else "❌ Gagal. Cek ID grup, pastikan bot sudah masuk grup dan boleh mengirim pesan.")
            return
        }
        if (asal == TANYA_GRUP || asal == TANYA_GRUP1 || asal == TANYA_GRUP2 || asal == TANYA_LINK || asal == TANYA_LINKGRUP || asal == TANYA_NOMOR) {
            hapus(c, idPesan)
            if (!isAdmin(c, msg.optJSONObject("from")?.optLong("id") ?: -1L)) { tampil(c, "⛔ Hanya admin yang boleh mengubah OTP filter."); return }
            var isian = text.trim()
            if (asal == TANYA_GRUP) {
                require(Regex("^-?\\d{5,}$").matches(isian)) { "ID grup harus angka, contoh -1001234567890" }
                prefs(c).edit().putString("grup", isian).apply()
            } else if (asal == TANYA_GRUP1 || asal == TANYA_GRUP2) {
                require(isian == "-" || Regex("^-?\\d{5,}$").matches(isian)) { "ID grup harus angka atau - , contoh -1001234567890" }
                prefs(c).edit().putString(if (asal == TANYA_GRUP1) "grup1" else "grup2", if (isian == "-") "" else isian).apply()
            } else if (asal == TANYA_NOMOR) {
                val cocok = Regex("^([12])\\|\\+?(\\d{8,15})$").find(isian.replace(" ", ""))
                require(cocok != null) { "Format: slot|nomor, contoh 1|628123456789" }
                prefs(c).edit().putString("nomor" + cocok.groupValues[1], cocok.groupValues[2]).apply()
            } else {
                if (isian.startsWith("t.me/")) isian = "https://$isian"
                require(isian == "-" || Regex("^https://[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(/\\S*)?$").matches(isian)) { "Link harus diawali https://" }
                prefs(c).edit().putString(if (asal == TANYA_LINK) "link" else "linkgrup", if (isian == "-") "" else isian).apply()
            }
            menuOtp(c)
            return
        }
        if (asal != TANYA_SATU && asal != TANYA_BULK) {
            when {
                text.startsWith("/cari") -> { hapus(c, idPesan); cari(c, text.removePrefix("/cari").trim()) }
                text.startsWith("/") -> { hapus(c, idPesan); menu(c) }
            }
            return
        }
        hapus(c, idPesan)
        val pengirimId = msg.optJSONObject("from")?.optLong("id") ?: -1L
        if (!isAdmin(c, pengirimId)) { say(c, "Hanya admin yang boleh mengirim SMS."); return }
        val nomor = text.substringBefore("|", "").split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val isi = text.substringAfter("|", "").trim()
        require(nomor.isNotEmpty() && isi.isNotEmpty()) { "Format: nomor|isi pesan" }
        val batasBulk = if (adminList(c).isEmpty()) 50 else 10000 // admin terdaftar -> bulk sepuasnya
        require(nomor.size <= if (asal == TANYA_SATU) 1 else batasBulk) { "Nomor terlalu banyak" }
        if (asal == TANYA_SATU) kirimBanyak(c, nomor, isi, Sms.sim(c))
        else {
            pendingBulk = Triple(nomor, isi, Sms.sim(c))
            tampil(c, "Kirim ke ${nomor.size} nomor berikut?\n\nIsi: ${isi.take(300)}", keyboard(baris(tombol("Kirim", "bulkkirim"), tombol("Batal", "bulkbatal"))))
        }
    }
}
