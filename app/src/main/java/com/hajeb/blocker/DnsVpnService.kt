package com.hajeb.blocker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Local, on-device DNS filter.
 *
 * The VPN only takes traffic aimed at one address inside the tunnel
 * (10.111.222.2, declared as the system DNS server), so ordinary traffic keeps
 * using the normal network path and nothing is proxied. DNS queries that arrive
 * are checked against the blocklist: blocked names get an NXDOMAIN answer
 * straight away, everything else is forwarded to an upstream resolver.
 */
class DnsVpnService : VpnService() {

    companion object {
        const val TAG = "Hajeb"

        const val ACTION_START = "com.hajeb.blocker.action.START"
        const val ACTION_STOP = "com.hajeb.blocker.action.STOP"

        const val PREFS = "hajeb_prefs"
        const val KEY_ENABLED = "vpn_enabled"
        const val KEY_BLOCKED = "blocked_total"
        const val KEY_LAST_BLOCKED = "last_blocked_domain"
        const val KEY_RULES = "rules_loaded"

        private const val CHANNEL_ID = "hajeb_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val VPN_ADDRESS = "10.111.222.1"
        private const val DNS_ADDRESS = "10.111.222.2"
        private const val DNS_PORT = 53
        private const val UPSTREAM_TIMEOUT_MS = 4000

        private val UPSTREAM_SERVERS = arrayOf("1.1.1.1", "9.9.9.9")
        private val DNS_SERVER_BYTES = byteArrayOf(10, 111, 222.toByte(), 2)
    }

    private var tun: ParcelFileDescriptor? = null
    private var worker: Thread? = null

    @Volatile
    private var running = false

    private val pool = Executors.newFixedThreadPool(4)
    private val writeLock = Any()

    private var blocklist: DomainBlocklist? = null
    private var blockedTotal: Long = 0L
    private var lastBlocked: String = ""
    private var lastFlush: Long = 0L

    override fun onCreate() {
        super.onCreate()
        blocklist = DomainBlocklist(this)
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        blockedTotal = prefs.getLong(KEY_BLOCKED, 0L)
        lastBlocked = prefs.getString(KEY_LAST_BLOCKED, "") ?: ""
        prefs.edit().putInt(KEY_RULES, blocklist?.size() ?: 0).apply()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && intent.action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }
        startVpn()
        return START_STICKY
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- lifecycle

    private fun startVpn() {
        if (running) return

        // establish() only works for a package that has been prepared. With the
        // ACTIVATE_VPN appop granted (adb shell appops set com.hajeb.blocker
        // ACTIVATE_VPN allow) prepare() returns null and no dialog is needed.
        val consent = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            Log.e(TAG, "VpnService.prepare failed: " + e.message)
            null
        }
        if (consent != null) {
            Log.e(TAG, "VPN consent is missing: prepare() returned an Intent, so no tunnel was built. " +
                "Grant it with: adb shell appops set com.hajeb.blocker ACTIVATE_VPN allow")
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            stopSelf()
            return
        }

        val builder = Builder()
        builder.setSession(getString(R.string.app_name))
        builder.addAddress(VPN_ADDRESS, 32)
        builder.addDnsServer(DNS_ADDRESS)
        builder.addRoute(DNS_ADDRESS, 32)
        builder.setBlocking(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        var fd: ParcelFileDescriptor? = null
        try {
            fd = builder.establish()
        } catch (e: Exception) {
            fd = null
        }
        if (fd == null) {
            Log.e(TAG, "establish() returned null, so no tunnel was built (consent or another VPN)")
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            stopSelf()
            return
        }

        tun = fd
        running = true
        Log.i(TAG, "local filter started, rules=" + (blocklist?.size() ?: 0))
        startForegroundCompat(buildNotification(blockedTotal))
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, true).apply()

        val thread = Thread { packetLoop(fd) }
        thread.isDaemon = true
        thread.start()
        worker = thread
    }

    private fun stopVpn() {
        val wasRunning = running
        running = false
        worker?.interrupt()
        worker = null
        try {
            tun?.close()
        } catch (e: Exception) {
            // already gone
        }
        tun = null
        if (wasRunning) {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
        }
        try {
            stopForegroundCompat()
        } catch (e: Exception) {
            // not in foreground
        }
        stopSelf()
    }

    // ------------------------------------------------------------- packet pump

    private fun packetLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buffer = ByteArray(32767)
        while (running) {
            val read = try {
                input.read(buffer)
            } catch (e: Exception) {
                break
            }
            if (read <= 0) {
                if (!running) break
                continue
            }
            val packet = buffer.copyOf(read)
            try {
                pool.execute { handlePacket(packet, output) }
            } catch (e: Exception) {
                // pool shut down while stopping
            }
        }
        try {
            input.close()
        } catch (e: Exception) {
            // ignore
        }
        try {
            output.close()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun handlePacket(packet: ByteArray, out: FileOutputStream) {
        if (packet.size < 28) return
        val version = (packet[0].toInt() shr 4) and 0x0F
        if (version != 4) return
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl + 8) return
        val protocol = packet[9].toInt() and 0xFF
        if (protocol != 17) return

        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        if (dstPort != DNS_PORT) return

        val udpLength = ((packet[ihl + 4].toInt() and 0xFF) shl 8) or (packet[ihl + 5].toInt() and 0xFF)
        if (udpLength < 20 || packet.size < ihl + udpLength) return

        val query = packet.copyOfRange(ihl + 8, ihl + udpLength)
        val qEnd = questionEnd(query) ?: return
        val name = questionName(query) ?: return
        val clientIp = packet.copyOfRange(12, 16)
        val list = blocklist ?: return

        if (list.isBlocked(name)) {
            recordBlocked(name)
            val answer = buildNxDomain(query, qEnd)
            writePacket(out, buildUdpPacket(DNS_SERVER_BYTES, clientIp, DNS_PORT, srcPort, answer))
            return
        }

        val answer = forwardUpstream(query) ?: return
        writePacket(out, buildUdpPacket(DNS_SERVER_BYTES, clientIp, DNS_PORT, srcPort, answer))
    }

    private fun writePacket(out: FileOutputStream, packet: ByteArray) {
        synchronized(writeLock) {
            try {
                out.write(packet)
            } catch (e: Exception) {
                // tun closed
            }
        }
    }

    private fun recordBlocked(name: String) {
        blockedTotal += 1
        lastBlocked = name
        Log.i(TAG, "blocked " + name)
        val now = System.currentTimeMillis()
        if (now - lastFlush > 1500) {
            lastFlush = now
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_BLOCKED, blockedTotal)
                .putString(KEY_LAST_BLOCKED, lastBlocked)
                .apply()
        }
    }

    // ------------------------------------------------------------------- DNS

    private fun forwardUpstream(query: ByteArray): ByteArray? {
        val socket = DatagramSocket()
        try {
            if (!protect(socket)) return null
            socket.soTimeout = UPSTREAM_TIMEOUT_MS
            for (server in UPSTREAM_SERVERS) {
                try {
                    val address = InetAddress.getByName(server)
                    socket.send(DatagramPacket(query, query.size, address, DNS_PORT))
                    val responseBuffer = ByteArray(4096)
                    val response = DatagramPacket(responseBuffer, responseBuffer.size)
                    socket.receive(response)
                    if (response.length >= 12) {
                        return response.data.copyOf(response.length)
                    }
                } catch (e: Exception) {
                    // try the next resolver
                }
            }
            return null
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /** Index just past the question section (name + type + class). */
    private fun questionEnd(dns: ByteArray): Int? {
        if (dns.size < 12) return null
        var pos = 12
        while (pos < dns.size) {
            val labelLength = dns[pos].toInt() and 0xFF
            if (labelLength == 0) {
                val end = pos + 1 + 4
                return if (end <= dns.size) end else null
            }
            if ((labelLength and 0xC0) != 0) return null
            pos += 1 + labelLength
        }
        return null
    }

    /** The queried name, lower-cased, without the trailing dot. */
    private fun questionName(dns: ByteArray): String? {
        if (dns.size < 12) return null
        var pos = 12
        val builder = StringBuilder()
        while (pos < dns.size) {
            val labelLength = dns[pos].toInt() and 0xFF
            if (labelLength == 0) {
                return if (builder.isEmpty()) null else builder.toString().lowercase()
            }
            if ((labelLength and 0xC0) != 0) return null
            if (pos + 1 + labelLength > dns.size) return null
            if (builder.isNotEmpty()) builder.append('.')
            for (i in 1..labelLength) {
                builder.append((dns[pos + i].toInt() and 0xFF).toChar())
            }
            if (builder.length > 253) return null
            pos += 1 + labelLength
        }
        return null
    }

    /** NXDOMAIN answer that echoes the question, so the client fails fast. */
    private fun buildNxDomain(query: ByteArray, questionEnd: Int): ByteArray {
        val answer = query.copyOfRange(0, questionEnd)
        answer[2] = 0x81.toByte() // QR=1, opcode=0, RD=1
        answer[3] = 0x83.toByte() // RA=1, rcode=3 (NXDOMAIN)
        for (i in 6..11) answer[i] = 0
        return answer
    }

    // -------------------------------------------------------------- IP packet

    private fun buildUdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLength = 8 + payload.size
        val totalLength = 20 + udpLength
        val packet = ByteArray(totalLength)

        packet[0] = 0x45
        packet[1] = 0
        packet[2] = ((totalLength shr 8) and 0xFF).toByte()
        packet[3] = (totalLength and 0xFF).toByte()
        packet[4] = 0
        packet[5] = 0
        packet[6] = 0x40 // don't fragment
        packet[7] = 0
        packet[8] = 64 // ttl
        packet[9] = 17 // udp
        packet[10] = 0
        packet[11] = 0
        System.arraycopy(srcIp, 0, packet, 12, 4)
        System.arraycopy(dstIp, 0, packet, 16, 4)

        val ipChecksum = checksum(packet, 0, 20)
        packet[10] = ((ipChecksum shr 8) and 0xFF).toByte()
        packet[11] = (ipChecksum and 0xFF).toByte()

        packet[20] = ((srcPort shr 8) and 0xFF).toByte()
        packet[21] = (srcPort and 0xFF).toByte()
        packet[22] = ((dstPort shr 8) and 0xFF).toByte()
        packet[23] = (dstPort and 0xFF).toByte()
        packet[24] = ((udpLength shr 8) and 0xFF).toByte()
        packet[25] = (udpLength and 0xFF).toByte()
        packet[26] = 0
        packet[27] = 0
        System.arraycopy(payload, 0, packet, 28, payload.size)

        val udpChecksum = udpChecksum(srcIp, dstIp, packet, 20, udpLength)
        packet[26] = ((udpChecksum shr 8) and 0xFF).toByte()
        packet[27] = (udpChecksum and 0xFF).toByte()
        return packet
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum shr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun udpChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        packet: ByteArray,
        udpOffset: Int,
        udpLength: Int
    ): Int {
        var sum = 0
        var i = 0
        while (i < 4) {
            sum += ((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)
            sum += ((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)
            i += 2
        }
        sum += 17
        sum += udpLength

        var j = udpOffset
        val end = udpOffset + udpLength
        while (j + 1 < end) {
            sum += ((packet[j].toInt() and 0xFF) shl 8) or (packet[j + 1].toInt() and 0xFF)
            j += 2
        }
        if (j < end) {
            sum += (packet[j].toInt() and 0xFF) shl 8
        }
        while ((sum shr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        val result = sum.inv() and 0xFFFF
        return if (result == 0) 0xFFFF else result
    }

    // ----------------------------------------------------------- notification

    private fun buildNotification(blocked: Long): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.vpn_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
                channel.setShowBadge(false)
                manager.createNotificationChannel(channel)
            }
        }

        @Suppress("DEPRECATION")
        val builder: Notification.Builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        builder.setContentTitle(getString(R.string.app_name))
            .setContentText("Filtering DNS, blocked $blocked so far")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
        return builder.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
