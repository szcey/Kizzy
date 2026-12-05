package com.my.kizzy.feature_rpc_base.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.my.kizzy.data.rpc.CommonRpc
import com.my.kizzy.data.rpc.KizzyRPC
import com.my.kizzy.data.rpc.RpcImage
import com.my.kizzy.data.utils.toRpcImage
import com.my.kizzy.feature_rpc_base.Constants
import com.my.kizzy.resources.R
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.inject.Inject

/**
 * Listens on 127.0.0.1:8765 for POST /state from a browser userscript
 * and mirrors it as a Discord Rich Presence.
 */
@AndroidEntryPoint
class ChessBridgeService : Service() {

    @Inject lateinit var kizzyRPC: KizzyRPC
    @Inject lateinit var scope: CoroutineScope
    @Inject lateinit var notificationBuilder: Notification.Builder
    @Inject lateinit var notificationManager: NotificationManager

    private var server: ServerSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var started = false
    @Volatile private var lastSeen = 0L
    private var lastState = ""
    private var sessionStart = 0L
    private var lastOpp = ""
    private var lastImage: RpcImage? = null

    @SuppressLint("WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Constants.ACTION_STOP_SERVICE) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (server != null) return START_STICKY

        val notification = notificationBuilder
            .setContentTitle("Chess.com bridge")
            .setContentText("Listening on localhost:$PORT")
            .setSmallIcon(R.drawable.ic_rpc_placeholder)
            .build()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            startForeground(Constants.NOTIFICATION_ID, notification)
        } else {
            startForeground(
                Constants.NOTIFICATION_ID, notification, FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kizzy:ChessBridge")
        wakeLock?.acquire()

        scope.launch { runServer() }
        scope.launch { watchdog() }
        return START_STICKY
    }

    private fun runServer() {
        try {
            val s = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
            server = s
            while (scope.isActive && !s.isClosed) {
                val client = s.accept()
                scope.launch { handle(client) }
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun handle(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val requestLine = reader.readLine() ?: return
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("content-length:", ignoreCase = true))
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            }
            if (requestLine.startsWith("POST") && contentLength > 0) {
                val buf = CharArray(contentLength.coerceAtMost(4096))
                var read = 0
                while (read < buf.size) {
                    val n = reader.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                try {
                    val json = JSONObject(String(buf, 0, read))
                    onState(json)
                } catch (_: Exception) {
                }
            }
            val response = "HTTP/1.1 204 No Content\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Methods: POST, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: *\r\n" +
                    "Connection: close\r\n\r\n"
            sock.getOutputStream().apply {
                write(response.toByteArray())
                flush()
            }
        }
    }

    private suspend fun onState(json: JSONObject) {
        lastSeen = System.currentTimeMillis()
        val playing = json.optString("state", "browsing") == "playing"
        val me = json.optString("me").trim()
        val myElo = json.optString("myElo").trim()
        val opp = json.optString("opp").trim()
        val oppElo = json.optString("oppElo").trim()
        val image = json.optString("image").trim()

        fun fmt(name: String, elo: String) =
            if (elo.isNotEmpty()) "$name ($elo)" else name

        val details: String
        val state: String
        if (playing && opp.isNotEmpty()) {
            details = "${fmt(me.ifEmpty { "Ben" }, myElo)} vs ${fmt(opp, oppElo)}"
            state = "Satranç oynuyor"
        } else if (playing) {
            details = "Satranç oynuyor"
            state = ""
        } else {
            details = "Chess.com'da geziyor"
            state = ""
        }
        val key = "$playing|$me|$myElo|$opp|$oppElo"
        val largeImage = image.takeIf { it.isNotEmpty() }?.toRpcImage()

        if (!started) {
            sessionStart = lastSeen
            lastState = key
            kizzyRPC.apply {
                setName("Chess.com")
                setDetails(details)
                setState(state.ifEmpty { null })
                setType(0)
                setStatus("online")
                setStartTimestamps(sessionStart)
                setLargeImage(largeImage, "Chess.com")
                build()
            }
            started = true
            lastImage = largeImage
        } else if (key != lastState) {
            // the timer restarts only when a new game begins
            if (playing != lastState.startsWith("true") || opp != lastOpp) {
                sessionStart = lastSeen
                kizzyRPC.setStartTimestamps(sessionStart)
            }
            lastState = key
            lastOpp = opp
            lastImage = largeImage ?: lastImage
            kizzyRPC.updateRPC(
                CommonRpc(
                    name = "Chess.com",
                    details = details,
                    state = state,
                    type = 0,
                    largeImage = lastImage,
                    largeText = "Chess.com"
                )
            )
        }
        lastOpp = opp
    }

    /** Clears the presence if the userscript stops reporting (tab closed). */
    private suspend fun watchdog() {
        while (scope.isActive) {
            delay(10_000)
            if (started && System.currentTimeMillis() - lastSeen > 45_000) {
                kizzyRPC.closeRPC()
                started = false
            }
        }
    }

    override fun onDestroy() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        scope.cancel()
        kizzyRPC.closeRPC()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val PORT = 8765
    }
}
