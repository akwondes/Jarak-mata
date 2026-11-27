package com.akwondes.jarakmata

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import kotlin.random.Random

class DistanceService : LifecycleService() {

    private lateinit var wm: WindowManager
    private lateinit var executor: ExecutorService
    private val handler = Handler(Looper.getMainLooper())
    private var detector: FaceDetector? = null
    private var provider: ProcessCameraProvider? = null
    private var overlay: LinearLayout? = null
    private var distText: TextView? = null

    private var focalMm: Float? = null
    private var sensorLongMm: Float? = null

    @Volatile private var lastTs = 0L
    @Volatile private var bindTs = 0L
    @Volatile private var paused = false
    private var sleeping = false
    private var lastNearTs = 0L
    private var lastMsg = -1
    private var closeCount = 0
    private var farCount = 0

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_SCREEN_ON -> onScreenOn()
            }
        }
    }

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
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        startCamera()
        Monitor.running.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel("jarak")
        nm.createNotificationChannel(
            NotificationChannel("jarak_min", "Pemantau jarak layar (senyap)", NotificationManager.IMPORTANCE_MIN)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, "jarak_min")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Pemantau jarak layar aktif")
            .setContentText("Peringatan jika kurang dari ${Prefs.threshold(this).toInt()} cm")
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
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
        if (paused) return
        sleeping = false
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (paused) return@addListener
            val p = future.get()
            provider = p
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(320, 240)) // cukup untuk deteksi mata, lebih hemat
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { proxy -> analyze(proxy) }
            p.unbindAll()
            bindTs = SystemClock.elapsedRealtime()
            p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun onScreenOff() {
        paused = true
        handler.removeCallbacksAndMessages(null)
        provider?.unbindAll()
        hideOverlay()
        closeCount = 0
        farCount = 0
    }

    private fun onScreenOn() {
        paused = false
        startCamera()
    }

    /** Mode hemat: matikan kamera sebentar saat wajah jauh, lalu cek lagi. */
    private fun maybeSleep(near: Boolean) {
        if (!Prefs.eco(this) || near || overlay != null || sleeping || paused) return
        sleeping = true
        handler.post {
            provider?.unbindAll()
            handler.postDelayed({ startCamera() }, SLEEP_MS)
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val img = proxy.image
        // lewati frame awal setelah kamera menyala (eksposur belum stabil)
        if (paused || now - bindTs < 700 || now - lastTs < 400 || img == null) {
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
                    val rawCm = focalPx * Prefs.ipd(this) / ipdPx / 10f
                    handle(rawCm)
                } else {
                    handle(null)
                }
            }
            .addOnFailureListener { handle(null) }
            .addOnCompleteListener { proxy.close() }
    }

    private fun handle(rawCm: Float?) {
        if (paused) return
        val now = SystemClock.elapsedRealtime()
        val cm = rawCm?.times(Prefs.calib(this))
        Monitor.raw.value = rawCm
        Monitor.distance.value = cm
        val th = Prefs.threshold(this)

        if (cm != null && cm < th + 3f) lastNearTs = now
        val recentlyNear = now - lastNearTs < 2000

        if (cm != null) {
            if (cm < th) {
                closeCount++; farCount = 0
            } else if (cm >= th + 2f) {
                farCount++; closeCount = 0
            }
        } else {
            // Wajah tidak terbaca. Jika baru saja sangat dekat, kemungkinan wajah
            // terlalu dekat sampai terpotong di kamera, jadi dianggap terlalu dekat.
            if (overlay != null) {
                if (now - lastNearTs > 15000) farCount++
            } else if (recentlyNear) {
                closeCount++; farCount = 0
            } else {
                farCount++; closeCount = 0
            }
        }

        if (overlay == null && closeCount >= 2) showOverlay()
        if (overlay != null && farCount >= 2) hideOverlay()
        if (overlay != null) {
            distText?.text = if (cm != null) {
                "Jarak sekarang ${"%.0f".format(cm)} cm (minimal ${th.toInt()} cm)"
            } else {
                "Wajah terlalu dekat sampai tidak terbaca"
            }
        }

        val near = recentlyNear || overlay != null || (cm != null && cm < th + 5f)
        maybeSleep(near)
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        val pesan = pickMessage()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(240, 190, 25, 25))
            setPadding(48, 48, 48, 48)
        }
        val title = TextView(this).apply {
            text = pesan.first
            textSize = 32f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val sub = TextView(this).apply {
            text = pesan.second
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

    /** Pilih pesan acak, tidak sama dengan pesan sebelumnya. */
    private fun pickMessage(): Pair<String, String> {
        var i: Int
        do {
            i = Random.nextInt(PESAN.size)
        } while (i == lastMsg && PESAN.size > 1)
        lastMsg = i
        return PESAN[i]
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
        runCatching { unregisterReceiver(screenReceiver) }
        handler.removeCallbacksAndMessages(null)
        hideOverlay()
        detector?.close()
        executor.shutdown()
        Monitor.running.value = false
        Monitor.distance.value = null
        super.onDestroy()
    }

    companion object {
        private const val SLEEP_MS = 3000L

        private val PESAN = listOf(
            "MATAMU MINTA CUTI!" to "Jauhkan layar sedikit, biar matamu tidak juling.",
            "AWAS, HIDUNG NEMPEL LAYAR!" to "Layarnya tidak akan kabur, tenang saja.",
            "LAYAR BUKAN BANTAL!" to "Mundur dulu ya, mata butuh ruang bernapas.",
            "KAMU LAGI CIUM LAYAR?" to "Mundur dikit, nanti layarnya baper.",
            "MUNDUR, KAPTEN!" to "Jarak aman sudah terlewati, mundur tiga langkah.",
            "MATA LAGI TERIAK MINTA TOLONG!" to "Jauhkan HP, kasihan mata kecilmu.",
            "HP-NYA GAK AKAN LARI!" to "Pegang agak jauh, tontonannya tetap seru.",
            "PERINGATAN: MATA PANDA MENDEKAT" to "Jauhkan layar sebelum matamu jadi kotak.",
            "HALO, ADA YANG KEDEKETAN!" to "Layar dan matamu butuh jaga jarak.",
            "WOY, INI BUKAN KACA PEMBESAR!" to "Semua tetap kelihatan kok dari jauh.",
            "ALARM MATA BERBUNYI!" to "Tiut tiut tiut, mundur sedikit ya.",
            "LAYARNYA MALU DIDEKATIN!" to "Beri dia ruang, mundur sedikit.",
            "MATAMU BUKAN KAMERA MACRO!" to "Fokus dari jauh juga bisa kok.",
            "AWAS, LAYARNYA MASUK MATA!" to "Mundur satu jengkal, ya.",
            "JARAK AMAN DILANGGAR!" to "Polisi mata siap menilang. Mundur dulu!",
            "MATAMU LAGI LEMBUR NIH!" to "Kasih istirahat dengan menjauhkan layar.",
            "TOLONG, LAYARNYA SESAK NAPAS!" to "Mundur dikit biar dia bisa bernapas.",
            "KAMU HAMPIR MASUK KE DALAM HP!" to "Tahan, jangan ikut masuk. Mundur ya.",
            "SI MATA BILANG: JAUHAN DIKIT DONG" to "Nanti dia berterima kasih, janji.",
            "ZONA BAHAYA MATA!" to "Segera mundur sampai zona aman."
        )
    }
}
