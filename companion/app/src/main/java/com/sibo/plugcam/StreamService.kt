package com.sibo.plugcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import java.io.InputStream

/**
 * One streaming session per start command: connects two abstract sockets to the desktop
 * (`plugcam_<scid>`), sends the scrcpy-compatible handshake and streams encoded video.
 */
class StreamService : Service() {
    private var streamer: CameraStreamer? = null
    private var videoSocket: LocalSocket? = null
    private var controlSocket: LocalSocket? = null
    @Volatile private var running = false
    private var worker: Thread? = null
    private val sessionLock = Any()
    private var sessionGeneration = 0

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Plugcam Companion", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSession()
            stopSelf()
            return START_NOT_STICKY
        }
        val scid = intent?.getStringExtra("scid")
        if (scid.isNullOrEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val cameraId = intent.getStringExtra("camera_id") ?: "0"
        val physicalId = intent.getStringExtra("physical_id")
        val width = intent.getIntExtra("width", 1920)
        val height = intent.getIntExtra("height", 1080)
        val fps = intent.getIntExtra("fps", 30)
        val bitrate = intent.getIntExtra("bitrate", 8_000_000)
        val codec = intent.getStringExtra("codec") ?: "h264"

        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Plugcam Companion")
            .setContentText("Transmitiendo ${width}x$height · cámara $cameraId")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)

        val generation = synchronized(sessionLock) {
            stopSessionLocked()
            running = true
            sessionGeneration
        }
        worker = Thread({ runSession(generation, scid, cameraId, physicalId, width, height, fps, bitrate, codec) }, "plugcam-session").apply { start() }
        return START_NOT_STICKY
    }

    private fun runSession(generation: Int, scid: String, cameraId: String, physicalId: String?, width: Int, height: Int, fps: Int, bitrate: Int, codec: String) {
        try {
            val name = "plugcam_$scid"
            val video = connectWithRetry(name, generation)
            if (!registerSocket(generation, video, true)) return
            val control = connectWithRetry(name, generation)
            if (!registerSocket(generation, control, false)) return
            Log.i(TAG, "connected to $name")

            val videoOut = video.outputStream
            Proto.writeDeviceName(videoOut, "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim())
            Proto.writeCodecId(videoOut, codec)
            videoOut.flush()

            val controlOut = control.outputStream
            controlOut.write((CameraStreamer.capabilities(this, cameraId, physicalId).toString() + "\n").toByteArray(Charsets.UTF_8))
            controlOut.flush()

            val s = CameraStreamer(this, cameraId, physicalId, width, height, fps, bitrate, codec, videoOut, controlOut) { message ->
                if (isCurrent(generation)) {
                    Log.e(TAG, "fatal: $message")
                    stopSelf()
                }
            }
            val size = s.prepare()
            if (!registerStreamer(generation, s)) {
                s.stop()
                return
            }
            Proto.writeSession(videoOut, size.width, size.height)
            videoOut.flush()
            s.startCamera()
            updateNotification("Transmitiendo ${size.width}x${size.height} · cámara $cameraId")

            readControl(generation, control.inputStream, s)
        } catch (e: Exception) {
            if (isCurrent(generation)) Log.e(TAG, "session failed: ${e.message}", e)
        } finally {
            if (finishSession(generation)) stopSelf()
        }
    }

    private fun connectWithRetry(name: String, generation: Int): LocalSocket {
        var last: Exception? = null
        for (attempt in 0 until 20) {
            if (!isCurrent(generation)) break
            try {
                val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
                socket.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                return socket
            } catch (e: Exception) {
                last = e
                Thread.sleep(100)
            }
        }
        throw IllegalStateException("cannot connect to $name: ${last?.message}")
    }

    private fun registerSocket(generation: Int, socket: LocalSocket, video: Boolean): Boolean {
        synchronized(sessionLock) {
            if (!running || sessionGeneration != generation) {
                socket.close()
                return false
            }
            if (video) videoSocket = socket else controlSocket = socket
            return true
        }
    }

    private fun registerStreamer(generation: Int, s: CameraStreamer): Boolean {
        synchronized(sessionLock) {
            if (!running || sessionGeneration != generation) return false
            streamer = s
            return true
        }
    }

    private fun isCurrent(generation: Int): Boolean =
        synchronized(sessionLock) { running && sessionGeneration == generation }

    private fun finishSession(generation: Int): Boolean = synchronized(sessionLock) {
        if (!running || sessionGeneration != generation) return@synchronized false
        stopSessionLocked()
        true
    }

    private fun readControl(generation: Int, input: InputStream, s: CameraStreamer) {
        while (isCurrent(generation)) {
            val b = input.read()
            if (b < 0) break
            if (b == '{'.code) {
                val sb = StringBuilder("{")
                while (true) {
                    val c = input.read()
                    if (c < 0 || c == '\n'.code) break
                    sb.append(c.toChar())
                }
                try {
                    s.onCommand(JSONObject(sb.toString()))
                } catch (e: Exception) {
                    Log.w(TAG, "bad command: ${e.message}")
                }
            } else if (b == 18) {
                val on = input.read()
                s.setTorch(on == 1)
            } else if (b == 19) {
                s.zoomBy(1.1f)
            } else if (b == 20) {
                s.zoomBy(1f / 1.1f)
            }
        }
    }

    private fun updateNotification(text: String) {
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Plugcam Companion")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    private fun stopSession() {
        synchronized(sessionLock) { stopSessionLocked() }
    }

    private fun stopSessionLocked() {
        sessionGeneration++
        running = false
        try { streamer?.stop() } catch (_: Exception) {}
        streamer = null
        try { videoSocket?.close() } catch (_: Exception) {}
        try { controlSocket?.close() } catch (_: Exception) {}
        videoSocket = null
        controlSocket = null
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PlugcamCompanion"
        private const val CHANNEL = "stream"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "com.sibo.plugcam.STOP"
    }
}
