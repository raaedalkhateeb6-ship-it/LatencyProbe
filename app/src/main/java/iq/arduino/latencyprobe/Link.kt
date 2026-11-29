package iq.arduino.latencyprobe

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * الاتصال بين الموبايلين برسائل UDP سريعة.
 * محتوى الرسالة: رمز التعريف (4) + مصدرها (1) + رقمها التسلسلي (4) + وقت إرسالها بالنانوثانية (8)
 *
 * المحطة: تستمع على المنفذ وتتعلّم عنوان الموقع البعيد من أول رسالة تصلها.
 * الموقع البعيد: يرسل إلى عنوان المحطة، وهذا يفتح الطريق في شبكة الجيل الرابع لردود المحطة.
 */
class Link(
    private val isStation: Boolean,
    private val host: String,
    private val port: Int,
    private val intervalMs: Long,
    private val clock: GpsClock,
    private val onSample: (seq: Long, txNs: Long, rxNs: Long) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    companion object {
        const val MAGIC = 0x52544C31
        const val SIZE = 17
    }

    @Volatile private var running = false
    @Volatile var peer: InetSocketAddress? = null
        private set
    @Volatile var sentCount = 0L
        private set
    private var socket: DatagramSocket? = null
    private var sender: ScheduledExecutorService? = null
    private var seq = 0L
    private val myId: Byte = if (isStation) 1 else 0

    fun start() {
        running = true
        Thread {
            try {
                val s = if (isStation) DatagramSocket(port) else DatagramSocket()
                s.soTimeout = 1000
                socket = s
                if (isStation) {
                    onStatus("بانتظار اتصال الموقع البعيد على المنفذ $port")
                } else {
                    peer = InetSocketAddress(InetAddress.getByName(host), port)
                    onStatus("يرسل إلى المحطة ${peer!!.address.hostAddress}:$port")
                }
                sender = Executors.newSingleThreadScheduledExecutor().also {
                    it.scheduleAtFixedRate({ sendProbe() }, 0, intervalMs, TimeUnit.MILLISECONDS)
                }
                receiveLoop(s)
            } catch (e: Exception) {
                if (running) onStatus("خطأ في الشبكة: ${e.message}")
            }
        }.apply { priority = Thread.MAX_PRIORITY }.start()
    }

    private fun sendProbe() {
        try {
            val s = socket ?: return
            val p = peer ?: return
            val buf = ByteBuffer.allocate(SIZE)
            buf.putInt(MAGIC).put(myId).putInt(seq.toInt())
            val now = clock.nowNs() ?: return       // لا نرسل بدون توقيت أقمار صالح
            buf.putLong(now)
            s.send(DatagramPacket(buf.array(), SIZE, p))
            seq++
            sentCount++
        } catch (ignored: Throwable) {
            // أي خطأ هنا يجب ألا يوقف الإرسال الدوري
        }
    }

    private fun receiveLoop(s: DatagramSocket) {
        val data = ByteArray(64)
        val pkt = DatagramPacket(data, data.size)
        while (running) {
            try {
                pkt.length = data.size
                s.receive(pkt)
            } catch (ignored: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (running) onStatus("خطأ في الاستلام: ${e.message}")
                break
            }
            val rx = clock.nowNs()                   // أول شيء بعد الاستلام مباشرة
            if (pkt.length != SIZE) continue
            val bb = ByteBuffer.wrap(data, 0, SIZE)
            if (bb.int != MAGIC) continue
            val from = bb.get()
            if (from == myId) continue
            val rseq = bb.int.toLong() and 0xFFFFFFFFL
            val tx = bb.long

            if (isStation) {
                val addr = pkt.socketAddress as InetSocketAddress
                if (addr != peer) {
                    peer = addr
                    onStatus("متصل بالموقع البعيد: ${addr.address.hostAddress}:${addr.port}")
                }
            }
            if (rx != null) onSample(rseq, tx, rx)
        }
    }

    fun stop() {
        running = false
        sender?.shutdownNow()
        socket?.close()
    }
}
