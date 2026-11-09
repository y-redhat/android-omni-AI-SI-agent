package com.example.aiagent

import android.app.ActivityManager
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Animatable2
import android.graphics.drawable.Drawable
import android.os.Build
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.min

enum class SleepState { AWAKE, DROWSY, SLEEPING }

class MascotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val AWAKE_MS = 3 * 60 * 1000L
        private const val DROWSY_MS = 10 * 60 * 1000L
        private const val BLINK_FRAME_MS = 40L
        private const val CHECK_INTERVAL_MS = 1000L
        // Animated WebP assets are large; keep decoded frames small and leave
        // enough headroom for the rest of the agent and Android's graphics buffers.
        private const val ANIMATION_TARGET_EDGE = 192
        private const val MIN_ANIMATION_DECODE_GAP_MS = 1500L
        private const val MIN_AVAILABLE_MEMORY_BYTES = 384L * 1024L * 1024L
    }

    var mascotType: MascotType = MascotType.POPPO
        set(value) {
            if (field == value) return
            field = value
            loadImagesForType()
            refreshFrame()
        }

    var agentState: AgentState = AgentState.IDLE
        set(value) {
            if (field == value) return
            field = value
            if (value != AgentState.IDLE) onUserInteraction()
        }

    @Volatile var imageAspectRatio: Float = 1f
        private set

    var onImagesLoaded: (() -> Unit)? = null

    fun isOpaqueAt(x: Float, y: Float): Boolean {
        val bitmap = imgIdleBase ?: return true
        if (width <= 0 || height <= 0) return true
        val bitmapX = (x / width * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val bitmapY = (y / height * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        return android.graphics.Color.alpha(bitmap.getPixel(bitmapX, bitmapY)) > 40
    }

    fun setTalking(on: Boolean) {
        if (isTalking == on) return
        isTalking = on
        if (on) {
            stopWebpAnimation()
            breatheAnimator?.cancel()
            externalControlled = true
            if (AgentSettings.firstSpeechCompleted) {
                playWebpAnimation("talk_fixed.webp", loop = true, scale = 1f)
            } else {
                imageView.setImageBitmap(imgIdleBase)
            }
        } else {
            stopWebpAnimation()
        }
    }

    fun showSquatSequence() {
        playWebpAnimation("squat_fixed.webp", loop = false) {
            playWebpAnimation("squat_pingpong.webp", loop = true)
        }
    }

    fun onUserInteraction() {
        lastInteractionTime = System.currentTimeMillis()
        if (sleepState != SleepState.AWAKE && !isWakingUp) {
            wakeUp()
        }
    }

    @Volatile private var sleepState: SleepState = SleepState.AWAKE
    @Volatile private var lastInteractionTime: Long = System.currentTimeMillis()
    @Volatile private var isBlinking = false
    @Volatile private var isTalking = false
    @Volatile private var isWakingUp = false
    @Volatile private var isDetached = false
    @Volatile var externalControlled: Boolean = false


    private var imgIdleBase: Bitmap? = null
    private var webpDrawable: Drawable? = null
    private val animationDecodeMutex = Mutex()
    @Volatile private var webpAnimationName: String? = null
    @Volatile private var animationDecodingDisabled = false
    @Volatile private var lastAnimationDecodeAt = 0L
    private val viewScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var imageLoadJob: Job? = null
    private var webpLoadJob: Job? = null
    private var idleAnimationJob: Job? = null
    private var imageLoadGeneration = 0
    private var webpLoadGeneration = 0

    private val imageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        isClickable = false
        isFocusable = false
        isDuplicateParentStateEnabled = false
    }

    private val zzzView = TextView(context).apply {
        text = "z Z"
        setTextColor(0xFF7A8FA6.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        typeface = Typeface.MONOSPACE
        alpha = 0f
        isClickable = false
        isFocusable = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var breatheAnimator: ValueAnimator? = null
    private var zzzAnimator: ValueAnimator? = null


    init {
        addView(
            imageView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val zzzLp = LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        zzzLp.gravity = Gravity.TOP or Gravity.END
        zzzLp.topMargin = 8
        zzzLp.marginEnd = 8
        addView(zzzView, zzzLp)

        loadImagesForType()
        startSleepCycle()
        startZzzAnimation()
        updateBreatheAnimation()
        refreshFrame()

        post { onImagesLoaded?.invoke() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        imageView.pivotY = h.toFloat()
        imageView.pivotX = w / 2f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val bmp = imgIdleBase
        if (bmp != null && bmp.width > 0 && bmp.height > 0) {
            val aspect = bmp.width.toFloat() / bmp.height.toFloat()
            val h = MeasureSpec.getSize(heightMeasureSpec)
            if (h > 0) {
                val w = (h * aspect).toInt()
                setMeasuredDimension(w, h)


                measureChildren(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
                )
                return
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }


    private fun loadImagesForType() {
        if (imgIdleBase != null || isDetached) return
        imageLoadJob?.cancel()
        val generation = ++imageLoadGeneration
        imageLoadJob = viewScope.launch {
            val bitmap = withContext(Dispatchers.IO) { loadRaw("frame_0001.png") }
            if (!isActive || generation != imageLoadGeneration) return@launch
            if (bitmap == null) {
                AppLogger.log("MascotView: frame_0001.png NOT FOUND")
                onImagesLoaded?.invoke()
                return@launch
            }
            imgIdleBase = bitmap
            imageAspectRatio = bitmap.width.toFloat() / bitmap.height.toFloat()
            if (webpDrawable == null) {
                imageView.setImageBitmap(bitmap)
                if (externalControlled) updateBreatheAnimation()
            }
            AppLogger.log("MascotView: base image loaded frame_0001.png ${bitmap.width}x${bitmap.height}")
            requestLayout()
            onImagesLoaded?.invoke()
        }
    }


    private fun loadRaw(name: String, targetEdge: Int = 400): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.assets.open(name).use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                AppLogger.log("MascotView: invalid image bounds for $name")
                return null
            }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetEdge) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = context.assets.open(name).use { BitmapFactory.decodeStream(it, null, options) }
            AppLogger.log("MascotView: asset OK $name → ${bmp?.width}x${bmp?.height} (sample=$sample)")
            bmp
        } catch (e: Throwable) {
            AppLogger.log("MascotView: asset MISS $name (${e.message})")
            null
        }
    }

    private fun refreshFrame() {
        if (isBlinking) return
        if (externalControlled) return

        imgIdleBase?.let {
            imageView.scaleX = 1f
            imageView.scaleY = 1f
            imageView.setImageBitmap(it)
        }
    }


    fun playWebpAnimation(name: String, loop: Boolean = true, scale: Float = 1f, onAnimationEnd: (() -> Unit)? = null) {
        if (isTalking && name != "talk_fixed.webp") return
        if (webpAnimationName == name && (webpLoadJob?.isActive == true || webpDrawable != null)) return
        if (animationDecodingDisabled || !hasMemoryForAnimation()) {
            stopWebpAnimation()
            return
        }
        externalControlled = true
        stopWebpAnimation()
        webpAnimationName = name
        breatheAnimator?.cancel()
        imageView.scaleX = scale
        imageView.scaleY = scale
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val generation = ++webpLoadGeneration
            webpLoadJob = viewScope.launch {
                try {
                    val drawable = animationDecodeMutex.withLock {
                        waitForDecodeSlot()
                        try {
                            withContext(Dispatchers.IO) {
                                val source = ImageDecoder.createSource(context.assets, name)
                                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                                    val sourceWidth = info.size.width
                                    val sourceHeight = info.size.height
                                    val scaleFactor = min(1f, ANIMATION_TARGET_EDGE / maxOf(sourceWidth, sourceHeight).toFloat())
                                    if (scaleFactor < 1f) {
                                        decoder.setTargetSize(
                                            (sourceWidth * scaleFactor).toInt().coerceAtLeast(1),
                                            (sourceHeight * scaleFactor).toInt().coerceAtLeast(1)
                                        )
                                    }
                                }
                            }
                        } finally {
                            lastAnimationDecodeAt = SystemClock.elapsedRealtime()
                        }
                    }
                    if (!isActive || generation != webpLoadGeneration || isDetached) return@launch
                    if (drawable is AnimatedImageDrawable) {
                        drawable.repeatCount = if (loop) AnimatedImageDrawable.REPEAT_INFINITE else 0
                        if (!loop && onAnimationEnd != null) {
                            drawable.registerAnimationCallback(object : Animatable2.AnimationCallback() {
                                override fun onAnimationEnd(d: Drawable?) {
                                    if (!isDetached && generation == webpLoadGeneration) onAnimationEnd.invoke()
                                }
                            })
                        }
                        imageView.setImageDrawable(drawable)
                        drawable.start()
                    } else {
                        imageView.setImageDrawable(drawable)
                        onAnimationEnd?.invoke()
                    }
                    webpDrawable = drawable
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OutOfMemoryError) {
                    animationDecodingDisabled = true
                    webpDrawable = null
                    webpAnimationName = null
                    imageView.setImageBitmap(imgIdleBase)
                    AppLogger.log("MascotView: animation decode disabled after memory pressure")
                } catch (e: Throwable) {
                    AppLogger.log("MascotView: playWebpAnimation failed $name (${e.message})")
                    if (generation == webpLoadGeneration) onAnimationEnd?.invoke()
                }
            }
        } else {
            val generation = ++webpLoadGeneration
            webpLoadJob = viewScope.launch {
                val bitmap = try {
                    animationDecodeMutex.withLock {
                        waitForDecodeSlot()
                        try {
                            withContext(Dispatchers.IO) { loadRaw(name, ANIMATION_TARGET_EDGE) }
                        } finally {
                            lastAnimationDecodeAt = SystemClock.elapsedRealtime()
                        }
                    }
                } catch (e: OutOfMemoryError) {
                    animationDecodingDisabled = true
                    webpAnimationName = null
                    imageView.setImageBitmap(imgIdleBase)
                    return@launch
                }
                if (!isActive || generation != webpLoadGeneration || isDetached) return@launch
                if (bitmap != null) imageView.setImageBitmap(bitmap)
                onAnimationEnd?.invoke()
            }
        }
        imageView.scaleX = scale
        imageView.scaleY = scale
        AppLogger.log("MascotView: externalControlled=$externalControlled playWebpAnimation $name")
    }

    private suspend fun waitForDecodeSlot() {
        val elapsed = SystemClock.elapsedRealtime() - lastAnimationDecodeAt
        if (elapsed < MIN_ANIMATION_DECODE_GAP_MS) delay(MIN_ANIMATION_DECODE_GAP_MS - elapsed)
    }

    private fun hasMemoryForAnimation(): Boolean = try {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        !info.lowMemory && info.availMem >= MIN_AVAILABLE_MEMORY_BYTES
    } catch (_: Throwable) {
        false
    }

    fun stopWebpAnimation() {
        webpLoadGeneration++
        webpLoadJob?.cancel()
        webpLoadJob = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (webpDrawable as? AnimatedImageDrawable)?.stop()
        }
        webpDrawable = null
        webpAnimationName = null
        imageView.setImageBitmap(imgIdleBase)
    }

    private fun scheduleNextBlink() {

    return
}

    private fun blink() {

    return
}

    private fun startSleepCycle() {
        val tick = object : Runnable {
            override fun run() {
                if (isDetached) return

                val idle = System.currentTimeMillis() - lastInteractionTime
                val newState = when {
                    idle >= DROWSY_MS -> SleepState.SLEEPING
                    idle >= AWAKE_MS  -> SleepState.DROWSY
                    else              -> SleepState.AWAKE
                }

                if (newState != sleepState && !isWakingUp) {
                    AppLogger.log("MascotView: state ${sleepState} -> ${newState}")
                    sleepState = newState
                    if (!externalControlled) {
                        refreshFrame()
                        updateZzzVisibility()
                        updateBreatheAnimation()
                    }
                }

                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
        handler.postDelayed(tick, CHECK_INTERVAL_MS)
    }

    private fun wakeUp() {
    if (externalControlled) return
    if (sleepState == SleepState.AWAKE) return

    isWakingUp = true
    handler.postDelayed({
        isWakingUp = false
        sleepState = SleepState.AWAKE
        lastInteractionTime = System.currentTimeMillis()
        refreshFrame()
        updateZzzVisibility()
        updateBreatheAnimation()
        AppLogger.log("MascotView: woke up -> AWAKE")
    }, 100L)
}

    private fun updateZzzVisibility() {
        val target = if (sleepState == SleepState.SLEEPING) 1f else 0f
        zzzView.animate().alpha(target).setDuration(400L).start()
    }

    private fun startZzzAnimation() {
        zzzAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                if (isDetached) return@addUpdateListener
                val t = it.animatedValue as Float
                zzzView.translationY = -14f * t
            }
            start()
        }
    }

    private fun updateBreatheAnimation(baseScale: Float = 1f) {
        breatheAnimator?.cancel()

        val params: Pair<Long, Float> = when {
            isTalking                          -> 280L  to 0.068f
            sleepState == SleepState.SLEEPING  -> 4500L to 0.048f
            else                               -> 3200L to 0.028f
        }
        val (duration, ampY) = params

        imageView.scaleX = baseScale

        breatheAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                if (isDetached) return@addUpdateListener
                val t = anim.animatedValue as Float
                imageView.scaleY = baseScale * (1f + ampY * t)
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        isDetached = true
        imageLoadJob?.cancel()
        webpLoadJob?.cancel()
        viewScope.cancel()
        handler.removeCallbacksAndMessages(null)
        breatheAnimator?.cancel()
        zzzAnimator?.cancel()
        breatheAnimator = null
        zzzAnimator = null
        super.onDetachedFromWindow()
    }
}