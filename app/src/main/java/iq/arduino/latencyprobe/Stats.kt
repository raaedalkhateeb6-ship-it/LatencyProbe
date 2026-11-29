package iq.arduino.latencyprobe

import kotlin.math.ceil

/** إحصاءات التأخير: خانات بدقة 1 ملي ثانية حتى 3 ثوانٍ */
class Stats {
    private val maxBin = 3000
    private val hist = IntArray(maxBin + 1)
    var count = 0L; private set
    var lost = 0L; private set
    var negative = 0L; private set
    private var sum = 0.0
    var min = Double.MAX_VALUE; private set
    var max = -Double.MAX_VALUE; private set
    private var lastSeq = -1L

    @Synchronized
    fun add(seq: Long, ms: Double) {
        if (lastSeq >= 0) {
            if (seq > lastSeq + 1) lost += seq - lastSeq - 1
            if (seq < lastSeq - 1000) lastSeq = -1      // الطرف الآخر أعيد تشغيله
        }
        if (seq > lastSeq) lastSeq = seq
        if (ms < 0) { negative++; return }
        val b = ms.toInt().coerceAtMost(maxBin)
        hist[b]++
        count++
        sum += ms
        if (ms < min) min = ms
        if (ms > max) max = ms
    }

    @Synchronized
    fun reset() {
        hist.fill(0); count = 0; lost = 0; negative = 0; sum = 0.0
        min = Double.MAX_VALUE; max = -Double.MAX_VALUE; lastSeq = -1
    }

    @Synchronized
    fun percentile(p: Double): Int {
        if (count == 0L) return -1
        val target = ceil(p * count).toLong()
        var acc = 0L
        for (i in 0..maxBin) {
            acc += hist[i]
            if (acc >= target) return i + 1
        }
        return maxBin
    }

    @Synchronized
    fun report(direction: String): String {
        val sb = StringBuilder()
        sb.append("الاتجاه: ").append(direction).append('\n')
        if (count == 0L) {
            sb.append("لا توجد قياسات بعد")
            return sb.toString()
        }
        val all = count + lost
        sb.append("المستلمة: $count   الضائعة: $lost (${"%.3f".format(100.0 * lost / all)}٪)\n")
        sb.append("أقل: ${"%.1f".format(min)}   متوسط: ${"%.1f".format(sum / count)}   أعلى: ${"%.1f".format(max)}  ملي ثانية\n")
        sb.append("50٪ من الرسائل خلال: ${percentile(0.50)} ملي ثانية\n")
        sb.append("99٪ من الرسائل خلال: ${percentile(0.99)} ملي ثانية\n")
        sb.append("99.9٪ من الرسائل خلال: ${percentile(0.999)} ملي ثانية")
        if (negative > 0) sb.append("\nتحذير: $negative قياس سالب — توقيت أحد الموبايلين غير دقيق")
        return sb.toString()
    }
}
