package iq.arduino.latencyprobe

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var clock: GpsClock
    private var link: Link? = null
    private val stats = Stats()
    private val logLines = ArrayDeque<String>()
    private var csv: BufferedWriter? = null
    private var csvFile: File? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var statusText = ""
    private val ui = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private lateinit var rbStation: RadioButton
    private lateinit var rbRemote: RadioButton
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etInterval: EditText
    private lateinit var btnStart: Button
    private lateinit var tvClock: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvLog: TextView

    private val running get() = link != null
    private val isStation get() = rbStation.isChecked
    private val direction get() =
        if (isStation) "من الموقع البعيد إلى المحطة"
        else "من المحطة إلى الموقع البعيد (الاتجاه المهم)"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        clock = GpsClock(this)
        buildUi()
        loadPrefs()
        askPermission()
        ui.post(refresher)
    }

    // ======================= الواجهة =======================
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun field(hint: String, type: Int) = EditText(this).apply {
        this.hint = hint
        inputType = type
        textDirection = View.TEXT_DIRECTION_LTR
    }

    private fun box(tv: TextView) = tv.apply {
        setBackgroundColor(Color.parseColor("#F1F3F4"))
        setPadding(dp(10), dp(10), dp(10), dp(10))
        textSize = 14f
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        root.addView(label("دور هذا الموبايل", bold = true))
        rbStation = RadioButton(this).apply { text = "المحطة (عند السيرفر)"; id = View.generateViewId() }
        rbRemote = RadioButton(this).apply { text = "الموقع البعيد (عند المرسل)"; id = View.generateViewId() }
        val rg = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(rbStation); addView(rbRemote)
        }
        rg.setOnCheckedChangeListener { _, _ -> etHost.isEnabled = !isStation }
        root.addView(rg)

        root.addView(label("عنوان المحطة العام (للموقع البعيد فقط)"))
        etHost = field("مثال: 203.0.113.10", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        root.addView(etHost)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val col1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val col2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col1.addView(label("المنفذ"))
        etPort = field("5005", InputType.TYPE_CLASS_NUMBER); col1.addView(etPort)
        col2.addView(label("الفاصل بين الرسائل (ملي ثانية)"))
        etInterval = field("200", InputType.TYPE_CLASS_NUMBER); col2.addView(etInterval)
        row.addView(col1, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(col2, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)

        btnStart = Button(this).apply { text = "بدء القياس"; textSize = 17f }
        btnStart.setOnClickListener { if (running) stopTest() else startTest() }
        root.addView(btnStart)

        root.addView(label("توقيت الأقمار", bold = true))
        tvClock = box(TextView(this)); root.addView(tvClock)

        root.addView(label("حالة الاتصال", bold = true))
        tvStatus = box(TextView(this)); root.addView(tvStatus)

        root.addView(label("الإحصاءات", bold = true))
        tvStats = box(TextView(this)); root.addView(tvStats)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnShare = Button(this).apply { text = "مشاركة التقرير" }
        btnShare.setOnClickListener { shareReport() }
        val btnSave = Button(this).apply { text = "حفظ السجل الكامل" }
        btnSave.setOnClickListener { exportCsv() }
        btnRow.addView(btnShare, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(btnSave, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(btnRow)

        root.addView(label("آخر الرسائل المستلمة", bold = true))
        tvLog = box(TextView(this)).apply { typeface = Typeface.MONOSPACE; textSize = 12f }
        root.addView(tvLog)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        if (p.getBoolean("station", true)) rbStation.isChecked = true else rbRemote.isChecked = true
        etHost.setText(p.getString("host", ""))
        etPort.setText(p.getString("port", "5005"))
        etInterval.setText(p.getString("interval", "200"))
        etHost.isEnabled = !isStation
    }

    private fun savePrefs() {
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putBoolean("station", isStation)
            .putString("host", etHost.text.toString().trim())
            .putString("port", etPort.text.toString().trim())
            .putString("interval", etInterval.text.toString().trim())
            .apply()
    }

    // ======================= الصلاحيات =======================
    private fun askPermission() {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        } else {
            clock.start()
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) clock.start()
        else toast("التطبيق يحتاج صلاحية الموقع الدقيق لقراءة توقيت الأقمار")
    }

    // ======================= بدء وإيقاف القياس =======================
    private fun startTest() {
        val port = etPort.text.toString().trim().toIntOrNull()
        val interval = etInterval.text.toString().trim().toLongOrNull()
        val host = etHost.text.toString().trim()
        if (port == null || port !in 1..65535) { toast("رقم المنفذ غير صحيح"); return }
        if (interval == null || interval < 20) { toast("الفاصل يجب أن يكون 20 ملي ثانية أو أكثر"); return }
        if (!isStation && host.isEmpty()) { toast("أدخل عنوان المحطة"); return }
        savePrefs()

        stats.reset()
        synchronized(logLines) { logLines.clear() }
        openCsv()
        acquireWifiLock()

        link = Link(isStation, host, port, interval, clock,
            onSample = { seq, tx, rx -> onSample(seq, tx, rx) },
            onStatus = { statusText = it }
        ).also { it.start() }

        btnStart.text = "إيقاف القياس"
        rbStation.isEnabled = false; rbRemote.isEnabled = false
    }

    private fun stopTest() {
        link?.stop(); link = null
        synchronized(this) { csv?.flush(); csv?.close(); csv = null }
        wifiLock?.let { if (it.isHeld) it.release() }
        btnStart.text = "بدء القياس"
        rbStation.isEnabled = true; rbRemote.isEnabled = true
        statusText = "متوقف"
    }

    private fun acquireWifiLock() {
        // يمنع الواي فاي من الدخول في وضع توفير الطاقة الذي يضيف تأخيراً كبيراً
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                   else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "latency-probe").apply { setReferenceCounted(false); acquire() }
    }

    private fun onSample(seq: Long, txNs: Long, rxNs: Long) {
        val ms = (rxNs - txNs) / 1_000_000.0
        stats.add(seq, ms)
        val txT = timeFmt.format(Date(txNs / 1_000_000))
        val rxT = timeFmt.format(Date(rxNs / 1_000_000))
        synchronized(this) {
            csv?.write("$seq,$txNs,$rxNs,${"%.3f".format(Locale.US, ms)}\n")
        }
        val line = "#%-6d إرسال %s  استلام %s  تأخير %7.1f".format(Locale.US, seq, txT, rxT, ms)
        synchronized(logLines) {
            logLines.addFirst(line)
            while (logLines.size > 30) logLines.removeLast()
        }
    }

    // ======================= تحديث الشاشة =======================
    private val refresher = object : Runnable {
        override fun run() {
            val now = clock.nowNs()
            tvClock.text = if (now == null) {
                "بانتظار توقيت الأقمار...\nضع الموبايل قرب نافذة أو في مكان مكشوف\nالمصدر: ${clock.sourceName}"
            } else {
                val diffMs = (System.currentTimeMillis() * 1_000_000L - now) / 1_000_000.0
                "الوقت حسب الأقمار: ${timeFmt.format(Date(now / 1_000_000))}\n" +
                "المصدر: ${clock.sourceName}\n" +
                "فرق ساعة الموبايل العادية عن الأقمار: ${"%.1f".format(diffMs)} ملي ثانية"
            }

            val l = link
            tvStatus.text = if (l == null) {
                "متوقف"
            } else {
                "$statusText\nالرسائل المرسلة: ${l.sentCount}" +
                (if (now == null) "\nالإرسال متوقف حتى يتوفر توقيت الأقمار" else "")
            }

            tvStats.text = stats.report(direction)
            tvLog.text = synchronized(logLines) { logLines.joinToString("\n") }

            if (l != null) synchronized(this@MainActivity) { csv?.flush() }
            ui.postDelayed(this, 500)
        }
    }

    // ======================= السجل والتقرير =======================
    private fun openCsv() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val role = if (isStation) "station" else "remote"
        val f = File(dir, "latency_${role}_${fileFmt.format(Date())}.csv")
        csvFile = f
        csv = BufferedWriter(FileWriter(f)).apply { write("seq,tx_unix_ns,rx_unix_ns,delay_ms\n") }
    }

    private fun fullReport(): String {
        val role = if (isStation) "المحطة" else "الموقع البعيد"
        return "تقرير قياس التأخير — $role\n" +
               "التاريخ: ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}\n" +
               "مصدر التوقيت: ${clock.sourceName}\n" +
               "الفاصل بين الرسائل: ${etInterval.text} ملي ثانية\n" +
               stats.report(direction)
    }

    private fun shareReport() {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, fullReport())
        }
        startActivity(Intent.createChooser(i, "مشاركة التقرير"))
    }

    private fun exportCsv() {
        val f = csvFile
        if (f == null || !f.exists()) { toast("لا يوجد سجل بعد"); return }
        synchronized(this) { csv?.flush() }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception("تعذر إنشاء الملف")
                contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                toast("تم الحفظ في مجلد التنزيلات: ${f.name}")
            } catch (e: Exception) {
                toast("فشل الحفظ: ${e.message}")
            }
        } else {
            toast("السجل محفوظ في:\n${f.absolutePath}")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        ui.removeCallbacks(refresher)
        if (running) stopTest()
        clock.stop()
        super.onDestroy()
    }
}
