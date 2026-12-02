package dev.perapp.adblock

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.os.Build
import android.system.OsConstants
import androidx.core.app.ServiceCompat
import java.util.concurrent.ConcurrentHashMap
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

object Prefs {
    fun load(c: Context): Set<String> =
        c.getSharedPreferences("p", 0).getStringSet("apps", emptySet())!!.toSet()
    fun autoStart(c: Context): Boolean = c.getSharedPreferences("p", 0).getBoolean("auto", false)
    fun setAutoStart(c: Context, v: Boolean) = c.getSharedPreferences("p", 0).edit().putBoolean("auto", v).apply()
    fun save(c: Context, s: Set<String>) =
        c.getSharedPreferences("p", 0).edit().putStringSet("apps", s.toSet()).apply()
}

/** VPN local : seules les apps choisies y passent, leurs requêtes DNS vont vers AdGuard. */
class AdVpnService : VpnService() {
    companion object {
        const val ACTION_STOP = "dev.perapp.adblock.STOP"
        const val VIRTUAL_DNS = "10.111.222.2"
        const val UPSTREAM = "94.140.14.14" // AdGuard DNS (dns.adguard.com)
        val running = MutableStateFlow(false)
    }

    private var tun: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    private val pool = Executors.newCachedThreadPool()
    private val cache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (intent?.action == ACTION_STOP) {
            stopVpn(); return START_NOT_STICKY
        }
        startVpn()
        return START_STICKY
    }

    /** Service au premier plan : Android ne le met plus en veille quand l'app est fermée. */
    private fun goForeground() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("vpn", "Protection DNS", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("AdGuard par app actif")
            .setOngoing(true).setContentIntent(open).build()
        ServiceCompat.startForeground(this, 1, n,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else 0)
    }

    private fun startVpn() {
        closeTunnel()
        val b = Builder().setSession("AdGuard par app").setMtu(1500)
            .addAddress("10.111.222.1", 32)
            .addDnsServer(VIRTUAL_DNS)
            .addRoute(VIRTUAL_DNS, 32)
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6) // sinon l'IPv6 de l'app est bloqué (lenteurs)
        var n = 0
        for (p in Prefs.load(this)) {
            try { b.addAllowedApplication(p); n++ } catch (_: PackageManager.NameNotFoundException) {}
        }
        if (n == 0) { stopVpn(); return } // sans app autorisée, le VPN toucherait tout le système
        val fd = b.establish() ?: run { stopVpn(); return }
        tun = fd
        running.value = true
        worker = Thread { loop(fd) }.also { it.start() }
    }

    private fun loop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(32767)
        try {
            while (!Thread.currentThread().isInterrupted) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) handle(buf.copyOf(n), output)
            }
        } catch (_: Exception) {}
    }

    private fun u16(p: ByteArray, i: Int) = ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)

    private fun handle(p: ByteArray, out: FileOutputStream) {
        if (p.size < 28 || (p[0].toInt() shr 4) != 4 || p[9].toInt() != 17) return
        val ihl = (p[0].toInt() and 0x0f) * 4
        if (p.size < ihl + 8 || u16(p, ihl + 2) != 53) return
        val src = p.copyOfRange(12, 16)
        val dst = p.copyOfRange(16, 20)
        val srcPort = u16(p, ihl)
        val query = p.copyOfRange(ihl + 8, p.size)
        if (query.size < 12) return
        pool.execute {
            try {
                val key = String(query, 2, query.size - 2, Charsets.ISO_8859_1)
                val hit = cache[key]
                val resp = if (hit != null && hit.second > System.currentTimeMillis()) {
                    hit.first.copyOf().also { it[0] = query[0]; it[1] = query[1] }
                } else forward(query)?.also {
                    if (it.size > 12 && (it[3].toInt() and 0x0f) == 0) {
                        if (cache.size > 500) cache.clear()
                        cache[key] = it to System.currentTimeMillis() + 60_000
                    }
                }
                if (resp != null) synchronized(out) { out.write(build(dst, src, srcPort, resp)) }
            } catch (_: Exception) {}
        }
    }

    private fun forward(q: ByteArray): ByteArray? {
        repeat(2) {
            try {
                DatagramSocket().use { s ->
                    protect(s)
                    s.soTimeout = 2000
                    s.send(DatagramPacket(q, q.size, InetAddress.getByName(UPSTREAM), 53))
                    val rb = ByteArray(4096)
                    val rp = DatagramPacket(rb, rb.size)
                    s.receive(rp)
                    return rb.copyOf(rp.length)
                }
            } catch (_: Exception) {}
        }
        return null
    }

    /** Paquet IPv4/UDP de réponse : src = faux DNS, dst = l'app. */
    private fun build(srcIp: ByteArray, dstIp: ByteArray, dstPort: Int, data: ByteArray): ByteArray {
        val total = 28 + data.size
        val b = ByteArray(total)
        b[0] = 0x45; b[6] = 0x40; b[8] = 64; b[9] = 17
        b[2] = (total shr 8).toByte(); b[3] = total.toByte()
        srcIp.copyInto(b, 12); dstIp.copyInto(b, 16)
        var sum = 0
        for (i in 0 until 20 step 2) sum += u16(b, i)
        while (sum shr 16 != 0) sum = (sum and 0xffff) + (sum shr 16)
        val ck = sum.inv() and 0xffff
        b[10] = (ck shr 8).toByte(); b[11] = ck.toByte()
        b[21] = 53 // port source 53
        b[22] = (dstPort shr 8).toByte(); b[23] = dstPort.toByte()
        val ul = 8 + data.size
        b[24] = (ul shr 8).toByte(); b[25] = ul.toByte()
        data.copyInto(b, 28)
        return b
    }

    private fun closeTunnel() {
        worker?.interrupt()
        runCatching { tun?.close() }
        tun = null; worker = null
    }

    private fun stopVpn() {
        closeTunnel()
        running.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() { stopVpn() }
    override fun onDestroy() { closeTunnel(); running.value = false; pool.shutdownNow(); super.onDestroy() }
}
