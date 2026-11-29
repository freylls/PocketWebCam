package com.example.pocketcam

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.WindowManager
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var ipTextView: TextView
    private lateinit var torchLabel: TextView
    private lateinit var torchSeekBar: SeekBar

    private var webCamService: WebCamService? = null
    private var isBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as WebCamService.LocalBinder
            webCamService = binder.getService()
            isBound = true

            webCamService?.attachPreview(previewView.surfaceProvider)
            webCamService?.onStateChanged = { runOnUiThread { syncUiFromService() } }
            syncUiFromService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            webCamService = null
        }
    }

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true) {
            startAndBindService()
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        ipTextView = findViewById(R.id.ipTextView)
        torchLabel = findViewById(R.id.torchLabel)
        torchSeekBar = findViewById(R.id.torchSeekBar)

        torchSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) webCamService?.setFlashlightLevel(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnRotate).setOnClickListener { webCamService?.applyTransform("rotate") }
        findViewById<Button>(R.id.btnMirror).setOnClickListener { webCamService?.applyTransform("mirror") }
        findViewById<Button>(R.id.btnFlip).setOnClickListener { webCamService?.applyTransform("flip") }
        findViewById<Button>(R.id.btnSwitchCam).setOnClickListener { webCamService?.switchCamera() }
        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            stopService(Intent(this, WebCamService::class.java))
            finish()
        }

        checkPermissionsAndStart()
    }

    private fun checkPermissionsAndStart() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startAndBindService()
        } else {
            requestPermissions.launch(missing.toTypedArray())
        }
    }

    private fun startAndBindService() {
        val serviceIntent = Intent(this, WebCamService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun syncUiFromService() {
        val svc = webCamService ?: return
        ipTextView.text = "Connect Browser:\n${svc.getServerUrl()}"
        torchSeekBar.progress = svc.torchPercent
        torchLabel.text = "Flashlight Level: ${svc.torchPercent}%"
        previewView.rotation = svc.rotationDegrees
        previewView.scaleX = if (svc.isMirrored) -1f else 1f
        previewView.scaleY = if (svc.isFlipped) -1f else 1f
    }

    override fun onStart() {
        super.onStart()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            bindService(Intent(this, WebCamService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isBound) {
            webCamService?.attachPreview(null)
            webCamService?.onStateChanged = null
            unbindService(connection)
            isBound = false
        }
    }
}
