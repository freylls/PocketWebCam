package com.example.pocketcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors

class WebCamService : LifecycleService() {

    companion object {
        const val CHANNEL_ID = "PocketCamChannel"
        const val NOTIF_ID = 101
        const val ACTION_STOP = "com.example.pocketcam.STOP_SERVICE"
        const val PORT = 8080
    }

    inner class LocalBinder : Binder() {
        fun getService(): WebCamService = this@WebCamService
    }

    private val binder = LocalBinder()
    private var camera: Camera? = null
    private var previewUseCase: Preview? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK

    private lateinit var webServer: WebCamServer
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile var rotationDegrees = 0f
    @Volatile var isMirrored = false
    @Volatile var isFlipped = false
    @Volatile var torchPercent = 0

    var onStateChanged: (() -> Unit)? = null

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLocks()

        webServer = WebCamServer(
            port = PORT,
            onTorchChange = { level -> setFlashlightLevel(level) },
            onTransformChange = { action -> applyTransform(action) },
            onSwitchCamera = { switchCamera() }
        )
        webServer.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        startCamera()
        return START_STICKY
    }

    fun attachPreview(provider: Preview.SurfaceProvider?) {
        surfaceProvider = provider
        previewUseCase?.setSurfaceProvider(provider)
    }

    fun applyTransform(action: String) {
        when (action) {
            "rotate" -> rotationDegrees = (rotationDegrees + 90f) % 360f
            "mirror" -> isMirrored = !isMirrored
            "flip" -> isFlipped = !isFlipped
        }
        onStateChanged?.invoke()
    }

    fun switchCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        setFlashlightLevel(0)
        ContextCompat.getMainExecutor(this).execute { startCamera() }
    }

    fun setFlashlightLevel(percent: Int) {
        torchPercent = percent.coerceIn(0, 100)
        onStateChanged?.invoke()

        if (torchPercent == 0) {
            camera?.cameraControl?.enableTorch(false)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lensFacing == CameraSelector.LENS_FACING_BACK) {
            try {
                val camManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val backCamId = camManager.cameraIdList.firstOrNull { id ->
                    camManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                }
                if (backCamId != null) {
                    val maxLevel = camManager.getCameraCharacteristics(backCamId)
                        .get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                    if (maxLevel > 1) {
                        val targetStrength = ((torchPercent / 100f) * maxLevel).toInt().coerceIn(1, maxLevel)
                        camManager.turnOnTorchWithStrengthLevel(backCamId, targetStrength)
                        return
                    }
                }
            } catch (_: Exception) {
            }
        }
        camera?.cameraControl?.enableTorch(true)
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(surfaceProvider)
            }
            previewUseCase = preview

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { image -> processFrame(image) }
                }

            val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalyzer)
                if (torchPercent > 0) setFlashlightLevel(torchPercent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processFrame(image: ImageProxy) {
        try {
            val bitmap = image.toBitmap()
            val matrix = Matrix()
            val totalRotation = (image.imageInfo.rotationDegrees + rotationDegrees) % 360f
            matrix.postRotate(totalRotation)
            matrix.postScale(if (isMirrored) -1f else 1f, if (isFlipped) -1f else 1f)

            val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            val stream = ByteArrayOutputStream()
            transformed.compress(Bitmap.CompressFormat.JPEG, 70, stream)
            webServer.latestFrame = stream.toByteArray()
        } finally {
            image.close()
        }
    }

    fun getServerUrl(): String {
        val ip = getLocalIpAddress()
        return if (ip != null) "http://$ip:$PORT" else "Connect to Wi-Fi & Restart"
    }

    private fun getLocalIpAddress(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (intf in interfaces) {
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun acquireLocks() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCam::StreamWakeLock").apply {
            acquire()
        }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifiManager.createWifiLock(mode, "PocketCam::WifiLock").apply {
            acquire()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PocketCam Background Stream",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, WebCamService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PocketCam Active")
            .setContentText("Streaming at ${getServerUrl()}")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Streaming", stopIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        webServer.stop()
        cameraExecutor.shutdown()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (wifiLock?.isHeld == true) wifiLock?.release()
    }
}
