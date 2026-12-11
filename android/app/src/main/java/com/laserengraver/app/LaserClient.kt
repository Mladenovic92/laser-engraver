package com.laserengraver.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume

class LaserException(message: String) : Exception(message)

/** One parsed GRBL status report, e.g. <Run|MPos:1.0,2.0,0.0|FS:60,0|Pn:P|SD:15.6,/job.nc> */
data class LaserStatus(
    val state: String,
    val x: Double,
    val y: Double,
    val pins: String,
    /** Percent of the SD file read; only present in some reports while a file runs from the SD card. */
    val sdPercent: Double?,
    /** Laser output enabled (status field A:S), e.g. the aiming dot. */
    val laserOn: Boolean = false,
) {
    val idle get() = state == "Idle"
    val alarm get() = state.startsWith("Alarm")
    val onLimitSwitch get() = pins.contains('X') || pins.contains('Y')

    companion object {
        fun parse(raw: String): LaserStatus {
            val parts = raw.trim().removePrefix("<").removeSuffix(">").split("|")
            var x = 0.0
            var y = 0.0
            var pins = ""
            var sd: Double? = null
            var laserOn = false
            var haveMPos = false
            for (p in parts.drop(1)) {
                val key = p.substringBefore(":")
                val value = p.substringAfter(":", "")
                when (key) {
                    "MPos", "WPos" -> if (key == "MPos" || !haveMPos) {
                        haveMPos = key == "MPos"
                        val c = value.split(",")
                        x = c.getOrNull(0)?.toDoubleOrNull() ?: 0.0
                        y = c.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                    }
                    "Pn" -> pins = value
                    "SD" -> sd = value.substringBefore(",").toDoubleOrNull()
                    "A" -> laserOn = value.contains('S') || value.contains('C')
                }
            }
            return LaserStatus(parts[0], x, y, pins, sd, laserOn)
        }
    }
}

/**
 * Talks to the Two Trees TTS-20 Pro (GRBL 1.1h on an MKS DLC32) over its own WiFi network:
 *  - raw GRBL stream on TCP port 8080 (commands, status, real-time pause/stop),
 *  - HTTP on port 80 to upload job files to the SD card.
 * All traffic is bound to the WiFi network, because Android otherwise routes it over mobile data
 * when the laser's WiFi has no internet.
 */
class LaserClient(context: Context) {
    companion object {
        const val HOST = "192.168.4.1"
        const val TELNET_PORT = 8080
    }

    private val app = context.applicationContext
    private fun str(@StringRes id: Int, vararg args: Any): String = app.getString(id, *args)

    /** Human-readable meaning of a GRBL error/alarm reply. */
    fun explain(reply: String): String = when (reply.trim().replace(' ', ':')) {
        "error:8" -> str(R.string.err_busy_reply)
        // Grbl_ESP32: a job from the SD card is open (running or paused), so other commands are refused
        "error:120" -> str(R.string.err_sd_busy)
        "error:9" -> str(R.string.err_locked)
        "error:15" -> str(R.string.err_out_of_area)
        "ALARM:1" -> str(R.string.alarm_1)
        "ALARM:2" -> str(R.string.alarm_2)
        "ALARM:3" -> str(R.string.alarm_3)
        "ALARM:8", "ALARM:9" -> str(R.string.alarm_homing)
        else -> reply
    }

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commandLock = Mutex()
    private val writeLock = Any()

    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var network: Network? = null
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var readerJob: Job? = null
    private var pollJob: Job? = null

    private val _status = MutableStateFlow<LaserStatus?>(null)
    val status: StateFlow<LaserStatus?> = _status

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val _messages = MutableSharedFlow<String>(
        extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Every non-status line from the laser: ok, error:N, ALARM:N, [MSG:...], "SD Print Finish!"... */
    val messages: SharedFlow<String> = _messages

    suspend fun connect() = withContext(Dispatchers.IO) {
        closeAll()
        val net = findWifi()
        try {
            val s = net.socketFactory.createSocket()
            s.connect(InetSocketAddress(HOST, TELNET_PORT), 5000)
            s.tcpNoDelay = true
            socket = s
            output = s.getOutputStream()
            network = net
        } catch (e: Exception) {
            releaseWifi()
            throw LaserException(str(R.string.err_unreachable, HOST))
        }
        _connected.value = true
        val s = socket!!
        readerJob = scope.launch { readLoop(s) }
        pollJob = scope.launch {
            while (isActive) {
                runCatching { writeRaw(byteArrayOf('?'.code.toByte())) }
                delay(500)
            }
        }
        writeRaw("\n".toByteArray()) // finish any half-typed line on the controller
        delay(400)                   // let its "ok" pass before anyone waits for answers
    }

    fun disconnect() = closeAll()

    /** Real-time single-byte commands: '!' pause, '~' resume, 0x18 reset. Safe at any moment. */
    suspend fun realtime(c: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching { writeRaw(byteArrayOf(c.toByte())) }.isSuccess
    }

    /** Pause, then reset: stops motion and laser and cancels any job (also SD jobs). */
    suspend fun emergencyStop() {
        realtime('!'.code)
        delay(200)
        realtime(0x18)
    }

    /** Send one line and wait for "ok". Returns the lines that came before it. */
    suspend fun command(line: String, timeoutMs: Long = 5000): List<String> = commandLock.withLock {
        withContext(Dispatchers.IO) {
            coroutineScope {
                val collected = mutableListOf<String>()
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    _messages.first { m ->
                        if (m == "ok" || m.startsWith("error") || m.startsWith("ALARM")) true
                        else { collected.add(m); false }
                    }
                }
                writeRaw((line + "\n").toByteArray())
                val end = withTimeoutOrNull(timeoutMs) { waiter.await() }
                if (end == null) {
                    waiter.cancel()
                    throw LaserException(str(R.string.err_no_answer, line))
                }
                if (end != "ok") throw LaserException(explain(end))
                collected
            }
        }
    }

    /** Send a line without waiting for an answer (used for [ESP220] which doesn't reply "ok"). */
    suspend fun send(line: String) = withContext(Dispatchers.IO) { writeRaw((line + "\n").toByteArray()) }

    /** Wait until queued motion has finished. Throws if the laser goes into alarm. */
    suspend fun waitIdle(timeoutMs: Long = 180_000) {
        delay(700) // make sure we look at a status taken after the motion started
        val st = withTimeoutOrNull(timeoutMs) {
            status.first { it == null || it.idle || it.alarm }
        } ?: throw LaserException(str(R.string.err_not_finished))
        if (st == null) throw LaserException(str(R.string.err_lost))
        if (st.alarm) throw LaserException(str(R.string.err_alarm_unlock))
    }

    /** Upload a job file to the root of the laser's SD card (same request as its built-in web page). */
    suspend fun upload(name: String, data: ByteArray, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val net = network ?: throw LaserException(str(R.string.err_not_connected))
        val boundary = "----laserapp" + System.currentTimeMillis()
        val head = ("--$boundary\r\nContent-Disposition: form-data; name=\"path\"\r\n\r\n/\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"/${name}S\"\r\n\r\n${data.size}\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"myfile[]\"; filename=\"/$name\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        val conn = net.openConnection(URL("http://$HOST/upload")) as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 5000
            conn.readTimeout = 120_000
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setFixedLengthStreamingMode(head.size + data.size + tail.size)
            conn.outputStream.use { out ->
                out.write(head)
                var off = 0
                while (off < data.size) {
                    val n = minOf(16 * 1024, data.size - off)
                    out.write(data, off, n)
                    off += n
                    onProgress(off.toFloat() / data.size)
                }
                out.write(tail)
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299 || !body.contains("\"$name\"")) {
                throw LaserException(str(R.string.err_upload, code))
            }
        } finally {
            conn.disconnect()
        }
    }

    suspend fun deleteFile(name: String) = withContext(Dispatchers.IO) {
        val net = network ?: return@withContext
        runCatching {
            val q = URLEncoder.encode(name, "UTF-8")
            val conn = net.openConnection(URL("http://$HOST/upload?path=/&action=delete&filename=$q")) as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 10_000
            conn.inputStream.use { it.readBytes() }
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------ internals

    private suspend fun findWifi(): Network {
        val net = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(n: Network) {
                        if (cont.isActive) cont.resume(n)
                    }

                    override fun onLost(n: Network) {
                        if (n == network) onConnectionLost(str(R.string.wifi_lost))
                    }
                }
                netCallback = cb
                cm.requestNetwork(request, cb)
            }
        }
        if (net == null) {
            releaseWifi()
            throw LaserException(str(R.string.err_no_wifi))
        }
        return net
    }

    private suspend fun readLoop(s: Socket) {
        val input = s.getInputStream()
        val buf = ByteArray(4096)
        val line = StringBuilder()
        try {
            while (currentCoroutineContext().isActive) {
                val n = input.read(buf)
                if (n < 0) break
                for (i in 0 until n) {
                    val c = (buf[i].toInt() and 0xFF).toChar()
                    when (c) {
                        '\n' -> { handleLine(line.toString().trim()); line.setLength(0) }
                        '\r' -> {}
                        else -> line.append(c)
                    }
                }
            }
        } catch (_: Exception) {
        }
        onConnectionLost(str(R.string.conn_closed))
    }

    private fun handleLine(l: String) {
        if (l.isEmpty()) return
        if (l.startsWith("<") && l.endsWith(">")) _status.value = LaserStatus.parse(l)
        else _messages.tryEmit(l)
    }

    private fun writeRaw(bytes: ByteArray) {
        val out = output ?: throw LaserException(str(R.string.err_not_connected))
        synchronized(writeLock) {
            out.write(bytes)
            out.flush()
        }
    }

    private fun onConnectionLost(reason: String) {
        if (!_connected.value) return
        closeAll()
        _messages.tryEmit(str(R.string.msg_app, reason))
    }

    private fun closeAll() {
        _connected.value = false
        pollJob?.cancel(); pollJob = null
        readerJob?.cancel(); readerJob = null
        runCatching { socket?.close() }
        socket = null
        output = null
        releaseWifi()
        _status.value = null
    }

    private fun releaseWifi() {
        netCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        netCallback = null
        network = null
    }
}
