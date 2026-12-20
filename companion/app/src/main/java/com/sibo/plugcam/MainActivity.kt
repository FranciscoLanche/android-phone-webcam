package com.sibo.plugcam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Tiny status screen. The desktop starts it with `scid` and camera extras. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private var pending: Intent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        val stop = Button(this).apply {
            text = "Detener"
            setOnClickListener {
                stopService(Intent(this@MainActivity, StreamService::class.java))
                status.text = "Detenido. Esperando a Plugcam en el PC…"
            }
        }
        root.addView(status)
        root.addView(stop)
        root.setBackgroundColor(Color.BLACK)
        setContentView(root)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val scid = intent?.getStringExtra("scid")
        if (scid.isNullOrEmpty()) {
            status.text = "Plugcam Companion\n\nConecta el cable USB y pulsa «Cámara» en Plugcam del PC."
            return
        }
        status.text = "Conectando con el PC…"
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pending = intent
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        startStream(intent)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val intent = pending
        pending = null
        if (intent != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startStream(intent)
        } else {
            status.text = "Permiso de cámara denegado."
        }
    }

    private fun startStream(intent: Intent) {
        val svc = Intent(this, StreamService::class.java)
            .putExtras(intent)
            .setAction("com.sibo.plugcam.START")
        startForegroundService(svc)
        status.text = "Transmitiendo · cámara ${intent.getStringExtra("camera_id") ?: "0"} · " +
            "${intent.getIntExtra("width", 1920)}x${intent.getIntExtra("height", 1080)}"
    }
}
