package com.gw.sms_gateway

import android.Manifest.permission.*
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.*
import kotlin.concurrent.thread

// UI Android asli (tanpa Flutter/AndroidX) supaya ringan di HP RAM kecil
class MainActivity : Activity() {
    private lateinit var body: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var tab = 0
    private var tujuan = ""
    private var draf = ""
    private var lihatToken = false
    private var inboxBox: LinearLayout? = null
    private var inboxLama: List<Map<String, Any>>? = null

    private val segarkan = object : Runnable {
        override fun run() {
            muatInbox()
            handler.postDelayed(this, 10000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Crash.install(this)
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nav = LinearLayout(this)
        listOf("Beranda", "Kirim", "Masuk").forEachIndexed { i, nama ->
            nav.addView(Button(this).apply { text = nama; setOnClickListener { buka(i) } },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (12 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(nav)
        setContentView(root)
        allowed()
    }

    override fun onResume() {
        super.onResume()
        buka(tab)
        handler.postDelayed(segarkan, 10000)
    }

    override fun onPause() {
        lihatToken = false
        handler.removeCallbacks(segarkan)
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) = buka(tab)

    private fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val need = mutableListOf(SEND_SMS, READ_SMS, READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) need.add(POST_NOTIFICATIONS)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        return missing.none { it != POST_NOTIFICATIONS }
    }

    private fun say(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun jalankan(aksi: () -> Unit) {
        try { aksi() } catch (e: Throwable) { say(e.message ?: e.javaClass.simpleName) }
    }

    private fun label(s: String) = TextView(this).apply { text = s; setPadding(0, 16, 0, 8) }.also { body.addView(it) }

    private fun tombol(s: String, aksi: () -> Unit) =
        Button(this).apply { text = s; setOnClickListener { jalankan(aksi) } }.also { body.addView(it) }

    private fun isian(petunjuk: String, isi: String, tipe: Int = InputType.TYPE_CLASS_TEXT) =
        EditText(this).apply { hint = petunjuk; inputType = tipe; setText(isi) }.also { body.addView(it) }

    private fun salin(s: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("gw", s))
        say("Disalin")
    }

    private fun buka(i: Int) {
        tab = i
        inboxBox = null
        inboxLama = null
        body.removeAllViews()
        jalankan {
            when (i) {
                0 -> beranda()
                1 -> kirim()
                else -> {
                    inboxBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { body.addView(it) }
                    muatInbox()
                }
            }
        }
    }

    private fun pilihSim() {
        label("Kirim pakai SIM")
        val sims = Sms.sims(this)
        if (sims.isEmpty()) { label("SIM belum terbaca. Pasang SIM dan beri izin aplikasi."); return }
        val grup = RadioGroup(this)
        sims.forEach { s ->
            val slot = s["slot"] as Int
            grup.addView(RadioButton(this).apply {
                id = slot
                text = "SIM $slot ${s["name"]}"
                isChecked = Sms.sim(this@MainActivity) == slot
                setOnClickListener { Sms.setSim(this@MainActivity, slot) }
            })
        }
        body.addView(grup)
        // info rinci: nomor (bisa disalin) dan sinyal per SIM
        sims.forEach { s ->
            val slot = s["slot"] as Int
            val nomor = (s["nomor"] as String).ifEmpty { "belum diatur" }
            body.addView(TextView(this).apply {
                text = "SIM $slot · ${s["sinyalTeks"]}\n📞 $nomor"
                setPadding(0, 4, 0, 4)
            })
            if ((s["nomor"] as String).isNotEmpty()) tombol("📋 Salin nomor SIM $slot") { salin(s["nomor"] as String) }
        }
    }

    private fun server(nyala: Boolean) {
        val svc = Intent(this, GatewayService::class.java)
        if (nyala) {
            if (!allowed()) { say("Beri izin dulu, lalu nyalakan lagi"); return }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
            GatewayReceiver.schedule(this)
        } else {
            stopService(svc)
            GatewayReceiver.cancel(this)
        }
        GatewayService.running = nyala
        getSharedPreferences("gw", MODE_PRIVATE).edit().putBoolean("want_running", nyala).apply()
    }

    private fun beranda() {
        body.addView(Switch(this).apply {
            text = if (GatewayService.running) "Server aktif" else "Server mati"
            textSize = 18f
            isChecked = GatewayService.running
            setOnCheckedChangeListener { _, v -> jalankan { server(v) }; handler.post { buka(0) } }
        })
        pilihSim()
        val token = Sms.token(this)
        label("Token web: " + if (lihatToken) token else "••••••")
        tombol(if (lihatToken) "Tutup token" else "Lihat token") { lihatToken = !lihatToken; buka(0) }
        tombol("Salin token") { salin(token) }
        tombol("Ganti token") { Sms.newToken(this); say("Token diganti. Login ulang di web"); buka(0) }
        tombol("Salin alamat web") { salin("http://127.0.0.1:8080") }

        label("Bot Telegram")
        val p = getSharedPreferences("gw", MODE_PRIVATE)
        val bot = isian("Token bot", p.getString("bot", "") ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        var lihatBot = false
        lateinit var mata: Button
        mata = tombol("Lihat token bot") {
            lihatBot = !lihatBot
            bot.transformationMethod = if (lihatBot) null else android.text.method.PasswordTransformationMethod.getInstance()
            mata.text = if (lihatBot) "Tutup token bot" else "Lihat token bot"
        }
        val chat = isian("Chat ID", p.getString("chat", "") ?: "")
        val grup = isian("ID grup (contoh -1001234567890)", p.getString("grup", "") ?: "")
        val admin = isian("ID admin (pisah koma, kosong = semua)", p.getString("admin", "") ?: "")
        tombol("Simpan bot") {
            Bot.save(this, bot.text.toString(), chat.text.toString(), admin.text.toString(), grup.text.toString())
            say("Bot disimpan. Kirim /menu di Telegram")
        }
        tombol("Tes bot") {
            val t = bot.text.toString()
            val c = chat.text.toString()
            thread { val hasil = Bot.test(t, c); runOnUiThread { say(hasil) } }
        }
    }

    private fun kirim() {
        pilihSim()
        val to = isian("Nomor tujuan (08xxxxxxxxxx)", tujuan, InputType.TYPE_CLASS_PHONE)
        val isi = isian("Isi pesan", draf,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        isi.minLines = 3
        to.addTextChangedListener(catat { tujuan = it })
        isi.addTextChangedListener(catat { draf = it })
        tombol("Kirim SMS") {
            Sms.send(this, to.text.toString(), isi.text.toString(), Sms.sim(this))
            isi.setText("")
            say("Masuk antrean kirim")
        }
    }

    private fun catat(f: (String) -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = f(s.toString())
        override fun afterTextChanged(s: android.text.Editable?) {}
    }

    // baca SMS di thread terpisah, gambar ulang hanya kalau isinya berubah
    private fun muatInbox() {
        val box = inboxBox ?: return
        thread {
            val data = try { Sms.inbox(this, 20) } catch (_: Throwable) { emptyList() }
            runOnUiThread {
                if (box !== inboxBox || data == inboxLama) return@runOnUiThread
                inboxLama = data
                box.removeAllViews()
                if (data.isEmpty()) box.addView(TextView(this).apply { text = "Belum ada SMS, atau izin SMS belum diberikan." })
                val fmt = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US)
                data.forEach { m ->
                    box.addView(TextView(this).apply {
                        val sim = if (m["sim"] == 0) "" else ", SIM ${m["sim"]}"
                        val waktu = fmt.format(java.util.Date((m["time"] as String).toLongOrNull() ?: 0L))
                        text = "${m["from"]}\n${m["text"]}\n$waktu$sim"
                        setPadding(0, 16, 0, 16)
                        setOnClickListener { tujuan = m["from"] as String; buka(1) }
                    })
                    box.addView(View(this).apply { setBackgroundColor(0x33888888) }, LinearLayout.LayoutParams(-1, 2))
                }
            }
        }
    }
}
