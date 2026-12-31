package com.example.handcursor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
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
import kotlin.math.hypot

class CursorService : AccessibilityService(), LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val worker = Executors.newSingleThreadExecutor()
    private var landmarker: HandLandmarker? = null
    private var cursor: View? = null
    private val size = 60
    private var x = 0f
    private var y = 0f
    private var pinched = false

    private val params = WindowManager.LayoutParams(
        size, size,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.LEFT }

    override fun onServiceConnected() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != 0) {
            Toast.makeText(this, "กรุณาอนุญาตกล้องในแอปก่อน", Toast.LENGTH_LONG).show()
            disableSelf()
            return
        }
        cursor = View(this).also {
            it.background = dot(Color.RED)
            getSystemService(WindowManager::class.java).addView(it, params)
        }
        landmarker = HandLandmarker.createFromOptions(
            this,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(1)
                .build()
        )
        registry.currentState = Lifecycle.State.RESUMED
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val analysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            this.analysis = analysis
            analysis.setAnalyzer(worker, ::analyze)
            future.get().bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
        }, mainExecutor)
    }

    private var analysis: ImageAnalysis? = null

    private fun analyze(image: ImageProxy) {
        // ปรับภาพตามการหมุนจอ (แนวตั้ง/แนวนอน)
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?.let { analysis?.targetRotation = it.rotation }
        val time = image.imageInfo.timestamp / 1_000_000
        val m = Matrix().apply {
            postRotate(image.imageInfo.rotationDegrees.toFloat())
            postScale(-1f, 1f) // กลับซ้ายขวาเหมือนกระจก
        }
        val raw = image.toBitmap()
        image.close()
        val frame = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        val hand = landmarker?.detectForVideo(BitmapImageBuilder(frame).build(), time)
            ?.landmarks()?.firstOrNull() ?: run { pinched = false; return }

        fun dist(a: Int, b: Int) = hypot(
            (hand[a].x() - hand[b].x()) * frame.width,
            (hand[a].y() - hand[b].y()) * frame.height
        )
        val ratio = dist(4, 8) / dist(0, 9)
        // ใช้โคนนิ้วชี้เป็นตำแหน่ง เคอร์เซอร์จะได้ไม่ขยับตอนจีบ
        val px = ((hand[5].x() - 0.2f) / 0.6f).coerceIn(0f, 1f)
        val py = ((hand[5].y() - 0.2f) / 0.6f).coerceIn(0f, 1f)
        mainExecutor.execute { update(px, py, ratio) }
    }

    private fun update(px: Float, py: Float, ratio: Float) {
        val view = cursor ?: return
        val screen = Point()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(screen)
        x += (px * (screen.x - 1) - x) * 0.35f // ลดอาการสั่น
        y += (py * (screen.y - 1) - y) * 0.35f
        params.x = x.toInt() - size / 2
        params.y = y.toInt() - size / 2
        getSystemService(WindowManager::class.java).updateViewLayout(view, params)

        if (!pinched && ratio < 0.25f) {
            pinched = true
            view.background = dot(Color.GREEN)
            val path = Path().apply { moveTo(x, y) }
            dispatchGesture(
                GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null
            )
        } else if (pinched && ratio > 0.4f) {
            pinched = false
            view.background = dot(Color.RED)
        }
    }

    private fun dot(c: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(c)
        setStroke(6, Color.WHITE)
    }

    override fun onDestroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        cursor?.let { getSystemService(WindowManager::class.java).removeView(it) }
        cursor = null
        worker.execute { landmarker?.close(); landmarker = null }
        worker.shutdown()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
