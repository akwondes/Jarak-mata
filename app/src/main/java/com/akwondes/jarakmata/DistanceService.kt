package com.akwondes.jarakmata

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Size
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max

class DistanceService : LifecycleService() {

    private lateinit var wm: WindowManager
    private lateinit var executor: ExecutorService
    private var detector: FaceDetector? = null
    private var overlay: LinearLayout? = null
    private var distText: TextView? = null

    private var focalMm: Float? = null
    private var sensorLongMm: Float? = null

    private var lastTs = 0L
    private var closeCount = 0
    private var farCount = 0

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        executor = Executors.newSingleThreadExecutor()
        startInForeground()
        detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .build()
        )
        readCameraInfo()
        startCamera()
        Monitor.running.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("jarak", "Pemantau jarak layar", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, "jarak")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Pemantau jarak layar aktif")
            .setContentText("Peringatan jika kurang dari ${Prefs.threshold(this).toInt()} cm")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(1, n)
        }
    }

    private fun readCameraInfo() {
        try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            for (id in cm.cameraIdList) {
                val ch = cm.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                    focalMm = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                    val sz = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    if (sz != null) sensorLongMm = max(sz.width, sz.height)
                    break
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(640, 480))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { proxy -> analyze(proxy) }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val img = proxy.image
        if (now - lastTs < 400 || img == null) { // sekitar 2-3 sampel per detik
            proxy.close()
            return
        }
        lastTs = now
        val input = InputImage.fromMediaImage(img, proxy.imageInfo.rotationDegrees)
        val longSidePx = max(proxy.width, proxy.height).toFloat()
        detector!!.process(input)
            .addOnSuccessListener { faces ->
                val face = faces.maxByOrNull { it.boundingBox.width() }
                val l = face?.getLandmark(FaceLandmark.LEFT_EYE)?.position
                val r = face?.getLandmark(FaceLandmark.RIGHT_EYE)?.position
                if (l != null && r != null) {
                    val ipdPx = hypot(l.x - r.x, l.y - r.y)
                    val fm = focalMm
                    val sm = sensorLongMm
                    val focalPx = if (fm != null && sm != null) fm / sm * longSidePx else 0.62f * longSidePx
                    val rawCm = focalPx * IPD_MM / ipdPx / 10f
                    handle(rawCm)
                } else {
                    handle(null)
                }
            }
            .addOnFailureListener { handle(null) }
            .addOnCompleteListener { proxy.close() }
    }

    private fun handle(rawCm: Float?) {
        val cm = rawCm?.times(Prefs.calib(this))
        Monitor.raw.value = rawCm
        Monitor.distance.value = cm
        val th = Prefs.threshold(this)

        if (cm != null && cm < th) {
            closeCount++; farCount = 0
        } else if (cm == null || cm >= th + 2f) {
            farCount++; closeCount = 0
        }

        if (overlay == null && closeCount >= 2) showOverlay()
        if (overlay != null && farCount >= 2) hideOverlay()
        if (overlay != null && cm != null) {
            distText?.text = "Jarak sekarang ${"%.0f".format(cm)} cm (minimal ${th.toInt()} cm)"
        }
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(240, 190, 25, 25))
            setPadding(48, 48, 48, 48)
        }
        val title = TextView(this).apply {
            text = "JAUHKAN LAYAR"
            textSize = 36f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val sub = TextView(this).apply {
            text = "Layar terlalu dekat dengan mata"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 24)
        }
        val dist = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        root.addView(title)
        root.addView(sub)
        root.addView(dist)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        try {
            wm.addView(root, lp)
            overlay = root
            distText = dist
            vibrateOnce()
        } catch (_: Exception) {
        }
    }

    private fun hideOverlay() {
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
        distText = null
    }

    private fun vibrateOnce() {
        val v = getSystemService(Vibrator::class.java)
        v?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun onDestroy() {
        hideOverlay()
        detector?.close()
        executor.shutdown()
        Monitor.running.value = false
        Monitor.distance.value = null
        super.onDestroy()
    }

    companion object {
        private const val IPD_MM = 63f // rata-rata jarak pupil dewasa
    }
}
