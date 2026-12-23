// language: Kotlin, file: MainActivity.kt, target: Android 10+ (API 29+)
// Всё в одном файле: MainActivity + MegaBrainService + DodgeAccessibilityService + AdaptiveDetector + SmartDodge

package com.megabrain.dodge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.*
import android.content.*
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

// ============================================================
// 1. MAIN ACTIVITY
// ============================================================
class MainActivity : Activity() {

    private lateinit var status: TextView
    private val REQ_CAPTURE = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val ll = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        status = TextView(this).apply { text = "MegaBrain\n\n1. Включи Accessibility\n2. Нажми Старт\n3. Дай захват экрана" }
        val btnAcc = Button(this).apply { text = "Открыть Accessibility" }
        val btnStart = Button(this).apply { text = "Старт" }

        btnAcc.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btnStart.setOnClickListener {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }

        ll.addView(status); ll.addView(btnAcc); ll.addView(btnStart)
        setContentView(ll)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, MegaBrainService::class.java).apply {
                putExtra("resultCode", resultCode)
                putExtra("data", data)
            }
            startForegroundService(i)
            status.text = "MegaBrain запущен. Играй."
        }
    }
}

// ============================================================
// 2. ACCESSIBILITY SERVICE — рука (свайпы)
// ============================================================
class DodgeAccessibilityService : AccessibilityService() {

    companion object {
        var instance: DodgeAccessibilityService? = null
    }

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun swipe(dx: Float, dy: Float, durationMs: Long = 50) {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels * 0.78f
        val path = Path().apply {
            moveTo(cx, cy)
            lineTo(cx + dx, cy + dy)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }
}

// ============================================================
// 3. DETECTOR — адаптивный, без калибровки
// ============================================================
class AdaptiveDetector(private val w: Int, private val h: Int) {

    data class Blob(val cx: Float, val cy: Float, val count: Int)

    fun detect(image: Image): List<Blob> {
        val planes = image.planes
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        val uStride = planes[1].rowStride
        val vStride = planes[2].rowStride
        val uPix = planes[1].pixelStride
        val vPix = planes[2].pixelStride

        // проход 1: среднее
        var sumU = 0L; var sumV = 0L; var n = 0
        var y = 0
        while (y < h step 8) {
            val rowU = (y / 2) * uStride
            val rowV = (y / 2) * vStride
            var x = 0
            while (x < w step 8) {
                val ui = rowU + (x / 2) * uPix
                val vi = rowV + (x / 2) * vPix
                if (ui < uBuf.limit() && vi < vBuf.limit()) {
                    sumU += uBuf.get(ui).toInt() and 0xFF
                    sumV += vBuf.get(vi).toInt() and 0xFF
                    n++
                }
                x += 8
            }
            y += 8
        }
        if (n == 0) return emptyList()
        val meanU = sumU.toFloat() / n
        val meanV = sumV.toFloat() / n

        // проход 2: дисперсия
        var varU = 0.0; var varV = 0.0
        y = 0
        while (y < h step 8) {
            val rowU = (y / 2) * uStride
            val rowV = (y / 2) * vStride
            var x = 0
            while (x < w step 8) {
                val ui = rowU + (x / 2) * uPix
                val vi = rowV + (x / 2) * vPix
                if (ui < uBuf.limit() && vi < vBuf.limit()) {
                    val du = (uBuf.get(ui).toInt() and 0xFF) - meanU
                    val dv = (vBuf.get(vi).toInt() and 0xFF) - meanV
                    varU += du * du; varV += dv * dv
                }
                x += 8
            }
            y += 8
        }
        val stdU = sqrt(varU / n).toFloat().coerceAtLeast(4f)
        val stdV = sqrt(varV / n).toFloat().coerceAtLeast(4f)

        // проход 3: выбросы → сетка 16x16
        val threshU = 2.5f * stdU
        val threshV = 2.5f * stdV
        val grid = HashMap<Int, IntArray>()
        val gw = w / 16 + 1
        y = 0
        while (y < h step 4) {
            val rowU = (y / 2) * uStride
            val rowV = (y / 2) * vStride
            var x = 0
            while (x < w step 4) {
                val ui = rowU + (x / 2) * uPix
                val vi = rowV + (x / 2) * vPix
                if (ui < uBuf.limit() && vi < vBuf.limit()) {
                    val u = uBuf.get(ui).toInt() and 0xFF
                    val v = vBuf.get(vi).toInt() and 0xFF
                    val du = u - meanU
                    val dv = v - meanV
                    if (abs(du) > threshU || abs(dv) > threshV) {
                        val key = (y / 16) * gw + (x / 16)
                        val acc = grid.getOrPut(key) { IntArray(3) }
                        acc[0] += x; acc[1] += y; acc[2] += 1
                    }
                }
                x += 4
            }
            y += 4
        }
        val out = mutableListOf<Blob>()
        for ((_, acc) in grid) {
            if (acc[2] < 8) continue
            out.add(Blob(acc[0].toFloat() / acc[2] / w, acc[1].toFloat() / acc[2] / h, acc[2]))
        }
        return out
    }
}

// ============================================================
// 4. SMART DODGE — трекер + решатель
// ============================================================
class SmartDodge(private val w: Int, private val h: Int) {

    data class Track(
        var id: Int, var cx: Float, var cy: Float,
        var vx: Float, var vy: Float, var age: Int, var lastSeen: Long
    )

    private var nextId = 0
    private val tracks = mutableListOf<Track>()
    private val maxAge = 400L
    private val matchR = 0.09f

    fun update(dets: List<AdaptiveDetector.Blob>, now: Long) {
        for (d in dets) {
            var best: Track? = null
            var bestDist = matchR
            for (t in tracks) {
                val dist = hypot(t.cx - d.cx, t.cy - d.cy)
                if (dist < bestDist) { bestDist = dist; best = t }
            }
            if (best != null) {
                val dt = ((now - best.lastSeen) / 1000f).coerceAtLeast(0.016f)
                best.vx = (d.cx - best.cx) / dt
                best.vy = (d.cy - best.cy) / dt
                best.cx = d.cx; best.cy = d.cy
                best.lastSeen = now
                best.age++
            } else {
                tracks.add(Track(nextId++, d.cx, d.cy, 0f, 0f, 1, now))
            }
        }
        tracks.removeAll { now - it.lastSeen > maxAge }
    }

    fun solve(now: Long): Pair<Float, Float>? {
        var danger = false
        var bestTti = Float.MAX_VALUE
        var vx = 0f; var vy = 0f

        for (t in tracks) {
            val speed = hypot(t.vx, t.vy)
            if (speed < 0.05f) continue
            val dist = hypot(t.cx - 0.5f, t.cy - 0.78f)
            val tti = dist / speed
            if (tti > 0.55f) continue
            danger = true
            if (tti < bestTti) {
                bestTti = tti
                val px = -t.vy / speed
                val py = t.vx / speed
                val sign = if (px < 0f) (if (0.5f > 0.2f) 1f else -1f)
                           else (if (0.5f < 0.8f) 1f else -1f)
                vx = px * sign
                vy = py * sign
            }
        }
        return if (danger) Pair(vx, vy) else null
    }
}

// ============================================================
// 5. FOREGROUND SERVICE — захват + цикл
// ============================================================
class MegaBrainService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var detector: AdaptiveDetector
    private lateinit var dodge: SmartDodge
    private var lastSwipe = 0L
    private val cooldown = 80L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("resultCode", 0) ?: 0
        val data: Intent? = intent?.getParcelableExtra("data") ?: return START_NOT_STICKY

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { cleanup() }
        }, null)

        val dm = resources.displayMetrics
        val w = dm.widthPixels / 2
        val h = dm.heightPixels / 2
        detector = AdaptiveDetector(w, h)
        dodge = SmartDodge(w, h)

        imageReader = ImageReader.newInstance(w, h, android.graphics.ImageFormat.YUV_420_888, 1)
        virtualDisplay = projection?.createVirtualDisplay(
            "megabrain", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                val dets = detector.detect(image)
                dodge.update(dets, now)
                val vec = dodge.solve(now)
                if (vec != null && now - lastSwipe > cooldown) {
                    lastSwipe = now
                    DodgeAccessibilityService.instance?.swipe(vec.first * w * 0.35f, vec.second * h * 0.35f)
                }
            } catch (e: Exception) {
                Log.e("MegaBrain", "frame err", e)
            } finally {
                image.close()
            }
        }, null)

        startForeground(1, buildNotification())
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val ch = "megabrain"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(ch, "MegaBrain", NotificationManager.IMPORTANCE_LOW))
        }
        return Notification.Builder(this, ch)
            .setContentTitle("MegaBrain")
            .setContentText("автододж активен")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
    }

    private fun cleanup() {
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
    }
}
