package com.example.handcursor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.*
import android.hardware.camera2.CaptureRequest
import android.util.Range
import androidx.camera.camera2.interop.Camera2Interop
import com.google.mediapipe.tasks.core.Delegate
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.Executors
import kotlin.math.*

/** One Euro filter: นิ่งตอนมือช้า ตามทันตอนมือเร็ว */
class OneEuro {
    private var value: Float? = null
    private var speed = 0f
    private fun alpha(cut: Float, dt: Float) = 1f / (1f + 1f / (2f * PI.toFloat() * cut * dt))
    fun filter(v: Float, dt: Float, minCut: Float): Float {
        val old = value ?: v
        speed += alpha(1f, dt) * ((v - old) / dt - speed)
        return (old + alpha(minCut + 4f * abs(speed), dt) * (v - old)).also { value = it }
    }
    fun reset() { value = null; speed = 0f }
}

class Info(
    val image: Bitmap?, val points: List<PointF>, val px: Float, val py: Float,
    val pinch: Boolean?, val text: List<String>
)

class CursorService : AccessibilityService(), LifecycleOwner, Choreographer.FrameCallback {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val worker = Executors.newSingleThreadExecutor()
    private var landmarker: HandLandmarker? = null
    private var analysis: ImageAnalysis? = null
    private var overlay: Overlay? = null

    // ใช้ใน worker thread
    private val fx = OneEuro()
    private val fy = OneEuro()
    private var seen = 0
    private var lost = 0
    private var pinchCount = 0
    private var openCount = 0
    private var pinch = false
    private var lastTime = 0L
    private var pose = 0      // 1 = กำมือ, 2 = สองนิ้ว
    private var poseAt = 0L
    private var poseDone = false

    // ใช้ใน main thread
    private var info: Info? = null
    private var x = 0f
    private var y = 0f
    private var tx = 0f
    private var ty = 0f
    private var frameNanos = 0L
    private var down = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var blocked = false
    private var lastX = 0f
    private var lastY = 0f
    private var stroke: GestureDescription.StrokeDescription? = null
    private var busy = false
    private val log = ArrayDeque<String>()

    override fun onServiceConnected() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != 0) {
            Toast.makeText(this, "กรุณาอนุญาตกล้องในแอปก่อน", Toast.LENGTH_LONG).show()
            disableSelf()
            return
        }
        val params = WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        overlay = Overlay(this).also { getSystemService(WindowManager::class.java).addView(it, params) }
        worker.execute { createLandmarker(true) } // GPU ต้องสร้างและใช้บน thread เดียวกัน
        registry.currentState = Lifecycle.State.RESUMED
        Choreographer.getInstance().postFrameCallback(this)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val builder = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            // ล็อก 30 FPS กันกล้องลดเฟรมเองในที่แสงน้อย
            Camera2Interop.Extender(builder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            val a = builder.build()
            analysis = a
            a.setAnalyzer(worker, ::analyze)
            future.get().bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, a)
        }, mainExecutor)
    }

    private var gpu = false

    private fun createLandmarker(useGpu: Boolean) {
        try {
            landmarker = HandLandmarker.createFromOptions(
                this,
                HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task")
                        .setDelegate(if (useGpu) Delegate.GPU else Delegate.CPU).build())
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumHands(1)
                    .setMinHandDetectionConfidence(0.6f)
                    .setMinHandPresenceConfidence(0.6f)
                    .setMinTrackingConfidence(0.5f)
                    .build()
            )
            gpu = useGpu
        } catch (e: Exception) {
            if (useGpu) createLandmarker(false) else throw e
        }
    }

    private fun screen(): Point {
        val p = Point()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    private fun analyze(image: ImageProxy) {
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?.let { analysis?.targetRotation = it.rotation }
        val time = SystemClock.uptimeMillis()
        val dt = ((time - lastTime) / 1000f).coerceIn(0.01f, 0.5f)
        lastTime = time
        val m = Matrix().apply {
            postRotate(image.imageInfo.rotationDegrees.toFloat())
            postScale(-1f, 1f)
        }
        val raw = image.toBitmap()
        image.close()
        val frame = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        val result = try {
            landmarker?.detectForVideo(BitmapImageBuilder(frame).build(), time) ?: return
        } catch (e: Exception) {
            if (gpu) { landmarker?.close(); createLandmarker(false) }
            return
        }
        val ms = SystemClock.uptimeMillis() - time
        val hand = result.landmarks().firstOrNull()

        var px = -1f
        var py = -1f
        var state: Boolean? = null
        val text = mutableListOf("FPS ${(1 / dt).toInt()}  ประมวลผล ${ms}ms ${if (gpu) "GPU" else "CPU"}", "ภาพ ${frame.width}x${frame.height}")

        if (hand == null) {
            pose = 0
            seen = 0
            pinchCount = 0
            if (++lost > 10) { pinch = false; state = false; fx.reset(); fy.reset() }
            text.add("ไม่พบมือ ($lost เฟรม)")
        } else {
            lost = 0
            seen++
            fun dist(a: Int, b: Int) = hypot(
                (hand[a].x() - hand[b].x()) * frame.width,
                (hand[a].y() - hand[b].y()) * frame.height
            )
            val palm = dist(0, 9).coerceAtLeast(1f)
            val ratio = dist(4, 8) / palm
            // นับนิ้วกลาง นาง ก้อย ที่เหยียด (กำมือ = 0)
            val open = listOf(12 to 10, 16 to 14, 20 to 18).count { dist(0, it.first) > dist(0, it.second) * 1.1f }
            val on = 0.2f + prefs.getInt("pinch", 40) * 0.0025f
            val valid = seen >= 3 && palm > frame.height * 0.07f

            if (!pinch) {
                pinchCount = if (valid && ratio < on && open >= 1) pinchCount + 1 else 0
                if (pinchCount >= 2) { pinch = true; openCount = 0 }
            } else {
                openCount = if (ratio > on + 0.15f) openCount + 1 else 0
                if (openCount >= 3) { pinch = false; pinchCount = 0 }
            }
            if (valid) {
                val cut = 3f - prefs.getInt("smooth", 50) * 0.027f
                px = fx.filter(((hand[5].x() - 0.2f) / 0.6f).coerceIn(0f, 1f), dt, cut)
                py = fy.filter(((hand[5].y() - 0.2f) / 0.6f).coerceIn(0f, 1f), dt, cut)
                state = pinch
            }
            val score = result.handednesses().firstOrNull()?.firstOrNull()?.score() ?: 0f
            // ค้างท่าครึ่งวินาที ทำครั้งเดียว ต้องเลิกท่าก่อนจึงทำซ้ำได้
            fun up(tip: Int) = dist(0, tip) > dist(0, tip - 2) * 1.1f
            val now = when {
                !valid || pinch -> 0
                !up(8) && !up(12) && !up(16) && !up(20) -> 1
                up(8) && up(12) && !up(16) && !up(20) && ratio > on + 0.2f -> 2
                else -> 0
            }
            if (now != pose) { pose = now; poseAt = time; poseDone = false }
            if (pose != 0 && !poseDone && time - poseAt >= 500) {
                poseDone = true
                val key = if (pose == 1) "fist" else "peace"
                val def = if (pose == 1) 0 else 1
                mainExecutor.execute { action(prefs.getInt(key, def)) }
            }
            text.add("ท่า: " + listOf("-", "กำมือ", "สองนิ้ว")[pose])
            text.add("จีบ %.2f (ติดเมื่อ < %.2f)".format(ratio, on))
            text.add("นิ้วเหยียด $open/3 (ต้อง 1)")
            text.add("ขนาดมือ ${palm.toInt()}px  มั่นใจซ้าย/ขวา %.2f".format(score))
            text.add(if (valid) "สถานะ: ${if (pinch) "จีบ" else "ปล่อย"}" else "รอยืนยันมือ / มือเล็กเกิน")
        }
        val debug = prefs.getBoolean("debug", true)
        val small = if (debug) Bitmap.createScaledBitmap(frame, 320, 320 * frame.height / frame.width, true) else null
        val points = hand?.map { PointF(it.x(), it.y()) } ?: emptyList()
        val data = Info(small, points, px, py, state, text)
        mainExecutor.execute { apply(data) }
    }

    private fun apply(data: Info) {
        if (overlay == null) return
        info = data
        if (data.px >= 0) {
            val s = screen()
            tx = data.px * (s.x - 1)
            ty = data.py * (s.y - 1)
        }
        val p = data.pinch ?: return
        if (!p) blocked = false
        if (p && !down && !blocked) {
            down = true; dragging = false; downX = x; downY = y; downAt = SystemClock.uptimeMillis()
            note("กด (${x.toInt()}, ${y.toInt()})")
        } else if (!p && down) {
            down = false
            if (stroke == null && !busy) release() else note("ปล่อย")
        }
    }

    // วาดทุกเฟรมจอ เคอร์เซอร์จึงลื่นกว่าความเร็วกล้อง
    override fun doFrame(now: Long) {
        val view = overlay ?: return
        val dt = if (frameNanos == 0L) 0.016f else (now - frameNanos) / 1e9f
        frameNanos = now
        val a = 1f - exp(-dt / 0.05f)
        x += (tx - x) * a
        y += (ty - y) * a
        pump()
        view.invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    // จีบ = แตะนิ้วลง, ขยับ = ลาก, ปล่อย = ยกนิ้ว
    private fun pump() {
        if (busy) return
        val old = stroke
        val slop = 24 * resources.displayMetrics.density
        // จีบสั้น ๆ จะส่งเป็นคลิกตอนปล่อย; เริ่มกดค้างเมื่อขยับหรือจีบเกินครึ่งวินาที
        if (old == null && (!down || SystemClock.uptimeMillis() - downAt < 450)) return
        if (old != null && !dragging && hypot(x - downX, y - downY) > slop) { dragging = true; note("เริ่มลาก") }
        val s = screen()
        val nx = if (dragging) x.coerceIn(0f, s.x - 2f) else downX.coerceIn(0f, s.x - 2f)
        val ny = if (dragging) y.coerceIn(0f, s.y - 2f) else downY.coerceIn(0f, s.y - 2f)
        val sx = if (old == null) nx else lastX
        val sy = if (old == null) ny else lastY
        val ex = if (abs(nx - sx) < 0.1f && abs(ny - sy) < 0.1f) sx + 0.2f else nx
        val path = Path().apply { moveTo(sx, sy); lineTo(ex, ny) }
        val keep = down
        val next = old?.continueStroke(path, 0, 30, keep)
            ?: GestureDescription.StrokeDescription(path, 0, 30, true)
        lastX = ex; lastY = ny
        stroke = if (old == null || keep) next else null
        busy = true
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(next).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { busy = false }
                override fun onCancelled(g: GestureDescription?) { fail("ท่าทางถูกยกเลิก") }
            }, null
        )
        if (!ok) fail("ส่งท่าทางไม่สำเร็จ")
    }

    // ถ้าท่าทางล้มเหลว ต้องปล่อยจีบก่อนจึงกดใหม่ได้ (กันสีกระพริบรัว ๆ)
    private fun fail(why: String) { busy = false; stroke = null; down = false; blocked = true; note(why) }

    // ปล่อยเร็ว: ขยับไกล = ปัด, ไม่ขยับ = คลิก
    private fun release() {
        val dx = tx - downX
        val dy = ty - downY
        val moved = hypot(dx, dy)
        if (moved < 40 * resources.displayMetrics.density) { tap(); return }
        val s = screen()
        // ยืดระยะปัดให้ยาวพอเลื่อนฟีด
        val k = max(1f, min(s.x, s.y) * 0.5f / moved)
        val path = Path().apply {
            moveTo(downX.coerceIn(0f, s.x - 2f), downY.coerceIn(0f, s.y - 2f))
            lineTo((downX + dx * k).coerceIn(0f, s.x - 2f), (downY + dy * k).coerceIn(0f, s.y - 2f))
        }
        val ok = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 120)).build(), null, null
        )
        note(if (ok) "ปัด" else "ปัดไม่สำเร็จ")
    }

    private fun tap() {
        val path = Path().apply { moveTo(downX.coerceAtLeast(0f), downY.coerceAtLeast(0f)) }
        val ok = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null
        )
        note(if (ok) "คลิก" else "คลิกไม่สำเร็จ")
    }

    private fun action(choice: Int) {
        if (down || overlay == null) return
        val (id, name) = when (choice) {
            0 -> GLOBAL_ACTION_HOME to "หน้าโฮม"
            1 -> GLOBAL_ACTION_BACK to "ย้อนกลับ"
            2 -> GLOBAL_ACTION_RECENTS to "แอปล่าสุด"
            else -> return
        }
        performGlobalAction(id)
        note(name)
    }

    private fun note(s: String) {
        log.addLast(s)
        while (log.size > 4) log.removeFirst()
    }

    private inner class Overlay(c: Context) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val at = IntArray(2)

        override fun onDraw(c: Canvas) {
            getLocationOnScreen(at)
            val d = resources.displayMetrics.density
            if (prefs.getBoolean("debug", true)) drawDebug(c, d)
            val cx = this@CursorService.x - at[0]
            val cy = this@CursorService.y - at[1]
            paint.style = Paint.Style.FILL
            paint.color = if (dragging && down) Color.BLUE else if (down) Color.GREEN else Color.RED
            if ((info?.px ?: -1f) < 0) paint.color = Color.GRAY
            c.drawCircle(cx, cy, 12 * d, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3 * d
            paint.color = Color.WHITE
            c.drawCircle(cx, cy, 12 * d, paint)
        }

        private fun drawDebug(c: Canvas, d: Float) {
            val data = info ?: return
            val corner = prefs.getInt("corner", 0)
            val w = min(width, height) * (0.25f + prefs.getInt("size", 40) * 0.004f)
            val img = data.image
            val h = if (img == null) w * 0.75f else w * img.height / img.width
            val lines = data.text + "จอ (${this@CursorService.x.toInt()}, ${this@CursorService.y.toInt()})" + log
            val line = w / 20
            val total = h + line * 1.4f * (lines.size + 1)
            val left = if (corner % 2 == 0) width - w - 8 * d else 8 * d
            val top = if (corner < 2) 32 * d else height - total - 48 * d
            paint.style = Paint.Style.FILL
            paint.color = 0xCC000000.toInt()
            c.drawRect(left, top, left + w, top + total, paint)
            if (img != null) c.drawBitmap(img, null, RectF(left, top, left + w, top + h), paint)
            // กรอบเหลือง = พื้นที่ที่แมปเป็นเต็มจอ
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * d
            paint.color = Color.YELLOW
            c.drawRect(left + w * 0.2f, top + h * 0.2f, left + w * 0.8f, top + h * 0.8f, paint)
            fun px(i: Int) = left + data.points[i].x * w
            fun py(i: Int) = top + data.points[i].y * h
            if (data.points.size == 21) {
                paint.color = Color.CYAN
                for (finger in 0..4) {
                    var prev = 0
                    for (i in finger * 4 + 1..finger * 4 + 4) {
                        c.drawLine(px(prev), py(prev), px(i), py(i), paint)
                        prev = i
                    }
                }
                paint.color = if (down) Color.GREEN else Color.MAGENTA
                c.drawLine(px(4), py(4), px(8), py(8), paint)
                paint.style = Paint.Style.FILL
                for (i in 0..20) c.drawCircle(px(i), py(i), 2.5f * d, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textSize = line
            lines.forEachIndexed { i, s -> c.drawText(s, left + 6 * d, top + h + line * 1.4f * (i + 1), paint) }
        }
    }

    override fun onDestroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        Choreographer.getInstance().removeFrameCallback(this)
        overlay?.let { getSystemService(WindowManager::class.java).removeView(it) }
        overlay = null
        worker.execute { landmarker?.close(); landmarker = null }
        worker.shutdown()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
