package com.example.aiagent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.File

class OverlayCameraController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onCaptured: (Bitmap, File) -> Unit,
    private val onCancel: () -> Unit
) {

    private var rootView: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var imageCapture: ImageCapture? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val lifecycleOwner = object : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun onCreate() { registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE) }
        fun onStart() { registry.handleLifecycleEvent(Lifecycle.Event.ON_START) }
        fun onStop() { registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP) }
        fun onDestroy() { registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY) }
    }.also { it.onCreate(); it.onStart() }

    @SuppressLint("ClickableViewAccessibility")
    fun open() {
        if (rootView != null) return

        val density = context.resources.displayMetrics.density

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#CC000000"))
        }

        val previewView = PreviewView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(previewView)

        // シャッターボタン
        val shutter = Button(context).apply {
            text = "◉"
            textSize = 32f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FFFFFF33"))
                setStroke((3 * density).toInt(), Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(
                (80 * density).toInt(), (80 * density).toInt()
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = (40 * density).toInt()
            }
        }
        shutter.isEnabled = false
        root.addView(shutter)

        // キャンセルボタン
        val cancel = Button(context).apply {
            text = "✕"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = null
            layoutParams = FrameLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = (24 * density).toInt()
                marginEnd = (16 * density).toInt()
            }
        }
        root.addView(cancel)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        try {
            windowManager.addView(root, lp)
        } catch (e: Exception) {
            AppLogger.log("Camera overlay addView失敗: ${e.message}")
            return
        }
        rootView = root
        params = lp

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                imageCapture = capture

                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture
                )
                shutter.isEnabled = true
            } catch (e: Exception) {
                AppLogger.log("CameraX bind失敗: ${e.message}")
                close()
                onCancel()
            }
        }, ContextCompat.getMainExecutor(context))

        shutter.setOnClickListener {
            shutter.isEnabled = false
            capturePhoto()
        }
        cancel.setOnClickListener {
            close()
            onCancel()
        }
    }

    private fun capturePhoto() {
        val cap = imageCapture ?: return
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val file = File(dir, "cap_${System.currentTimeMillis()}.jpg")
        val opts = ImageCapture.OutputFileOptions.Builder(file).build()

        cap.takePicture(opts, ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                    close()
                    if (bmp != null) onCaptured(bmp, file)
                    else onCancel()
                }
                override fun onError(exc: ImageCaptureException) {
                    AppLogger.log("撮影失敗: ${exc.message}")
                    close()
                    onCancel()
                }
            })
    }

    fun close() {
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try { future.get().unbindAll() } catch (_: Exception) {}
            }, ContextCompat.getMainExecutor(context))
        } catch (_: Exception) {}

        mainHandler.post {
            try {
                lifecycleOwner.onStop()
                lifecycleOwner.onDestroy()
            } catch (_: Exception) {}
            rootView?.let {
                try { windowManager.removeView(it) } catch (_: Exception) {}
            }
            rootView = null
            params = null
        }
    }
}
