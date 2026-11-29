package iq.arduino.latencyprobe

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssMeasurementsEvent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * ساعة مضبوطة على توقيت الأقمار الصناعية.
 * تحسب الفرق بين ساعة الأقمار وساعة الموبايل الداخلية (التي لا تتأثر بتغيير الوقت يدوياً أو من الشبكة)،
 * ثم تعطي الوقت العالمي الحالي بالنانوثانية.
 *
 * المصدر الأول: ساعة الأقمار الخام (أندرويد 10 فما فوق) — دقة أقل من 1 ملي ثانية.
 * المصدر الاحتياطي: وقت قراءة الموقع — دقة بضعة ملي ثوانٍ.
 */
class GpsClock(context: Context) {

    @Volatile var offsetNs: Long = 0L          // الوقت العالمي - ساعة الموبايل الداخلية
        private set
    @Volatile var valid = false
        private set
    @Volatile var sourceName = "لا يوجد توقيت أقمار بعد"
        private set
    @Volatile var isRawSource = false
        private set
    @Volatile private var lastUpdateMs = 0L
    @Volatile private var lastRawMs = 0L

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private val window = ArrayDeque<Long>()
    private var currentSource = ""

    private val GPS_EPOCH_UNIX_NS = 315_964_800_000_000_000L   // 6 كانون الثاني 1980

    private val locListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            // إذا كانت الساعة الخام تعمل نتجاهل هذا المصدر الأقل دقة
            if (SystemClock.elapsedRealtime() - lastRawMs < 3000) return
            if (loc.provider != LocationManager.GPS_PROVIDER) return
            val off = loc.time * 1_000_000L - loc.elapsedRealtimeNanos
            push(off, "وقت قراءة الموقع (دقة تقريبية: بضعة ملي ثوانٍ)", false)
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val measCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(ev: GnssMeasurementsEvent) {
            if (Build.VERSION.SDK_INT < 29) return
            val c = ev.clock
            if (!c.hasFullBiasNanos() || !c.hasElapsedRealtimeNanos()) return
            val bias = if (c.hasBiasNanos()) c.biasNanos.toLong() else 0L
            // توقيت الأقمار = الساعة الداخلية للشريحة - (الانحراف الكامل + الانحراف الجزئي)
            val gpsNs = c.timeNanos - c.fullBiasNanos - bias
            val leap = if (c.hasLeapSecond()) c.leapSecond else 18
            val unixNs = gpsNs + GPS_EPOCH_UNIX_NS - leap * 1_000_000_000L
            val off = unixNs - c.elapsedRealtimeNanos
            lastRawMs = SystemClock.elapsedRealtime()
            push(off, "ساعة الأقمار الخام (دقة أقل من 1 ملي ثانية)", true)
        }
    }

    @Synchronized
    private fun push(off: Long, name: String, raw: Boolean) {
        if (name != currentSource) { window.clear(); currentSource = name }
        window.addLast(off)
        while (window.size > 15) window.removeFirst()
        val sorted = window.sorted()
        offsetNs = sorted[sorted.size / 2]          // الوسيط لإزالة القراءات الشاذة
        sourceName = name
        isRawSource = raw
        valid = true
        lastUpdateMs = SystemClock.elapsedRealtime()
    }

    /** الوقت العالمي الحالي بالنانوثانية، أو null إذا لم يكن التوقيت صالحاً */
    fun nowNs(): Long? {
        if (!valid) return null
        if (SystemClock.elapsedRealtime() - lastUpdateMs > 5000) return null
        return SystemClock.elapsedRealtimeNanos() + offsetNs
    }

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper())
            @Suppress("DEPRECATION")
            lm.registerGnssMeasurementsCallback(measCallback, handler)
        } catch (e: SecurityException) {
            sourceName = "لا توجد صلاحية الموقع"
        }
    }

    fun stop() {
        try {
            lm.removeUpdates(locListener)
            lm.unregisterGnssMeasurementsCallback(measCallback)
        } catch (ignored: Exception) {}
    }
}
