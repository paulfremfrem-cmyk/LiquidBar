package btm.m.liquidglass.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.view.WindowCompat
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

internal object GmailNavigation {
    const val PACKAGE = "com.google.android.gm"
    const val ACTIVITY = "com.google.android.apps.gmail.libraries.mailactivity.MailActivityGmail"
    const val MEET_ACTIVITY = "com.google.android.libraries.communications.conference.ui.largescreen.HomeActivity"
    const val COMPOSE_ACTIVITY = "com.google.android.gm.ComposeActivityGmail"
    private const val REAL_COMPOSE_ACTIVITY = "com.google.android.apps.gmail.libraries.compose.ComposeActivityGmail"

    data class Item(
        val view: View,
        val clickTarget: View,
        val label: String,
        val icon: ImageBitmap? = null,
        val selected: Boolean = false,
        val badge: Boolean = false
    )

    data class Bar(
        val container: ViewGroup,
        val items: List<Item>,
        val selectedIndex: Int
    )

    private var currentActivity: WeakReference<Activity>? = null
    private var composeButtonRef: WeakReference<View>? = null
    private var bottomNavRef: WeakReference<ViewGroup>? = null
    var selectedIndex: Int = 0
        private set

    @Volatile
    private var composeSheetHooksInstalled = false
    @Volatile
    private var pendingBackdropBitmap: Bitmap? = null
    private var launchingHostActivity: WeakReference<Activity>? = null

    private data class ComposeSheetState(
        val backdropImage: ImageView,
        val scrimView: View,
        val sheetTarget: View,
        val screenHeight: Int,
        var isDismissing: Boolean = false,
        var allowRealFinish: Boolean = false,
        var activeAnimator: ValueAnimator? = null
    )

    private val composeSheets = Collections.synchronizedMap(WeakHashMap<Activity, ComposeSheetState>())
    private val iosSheetInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private fun descendants(root: View): Sequence<View> = sequence {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                yield(child)
                yieldAll(descendants(child))
            }
        }
    }

    private fun isComposeIntent(intent: Intent?): Boolean {
        intent ?: return false
        val cls = intent.component?.className.orEmpty()
        val action = intent.action.orEmpty()
        return cls.contains("ComposeActivityGmail", ignoreCase = true) ||
            cls.contains("ComposeV2", ignoreCase = true) ||
            action == "com.android.mail.intent.action.LAUNCH_COMPOSE"
    }

    private fun isComposeActivity(activity: Activity?): Boolean {
        val name = activity?.javaClass?.name ?: return false
        return name.contains("ComposeActivityGmail", ignoreCase = true)
    }

    private fun captureHostSnapshot(activity: Activity): Bitmap? = runCatching {
        val decor = activity.window?.decorView ?: return@runCatching null
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return@runCatching null
        // Downscale slightly (0.75x) for ultra-fast <2ms capture while staying razor-sharp at 0.93x sheet scale
        val scale = 0.75f
        val bw = (w * scale).toInt().coerceAtLeast(1)
        val bh = (h * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        decor.draw(canvas)
        bitmap
    }.getOrNull()

    fun installComposeSheetHooks(module: XposedModule, loader: ClassLoader) {
        if (composeSheetHooksInstalled) return
        synchronized(this) {
            if (composeSheetHooksInstalled) return
            composeSheetHooksInstalled = true

            // 1. Intercept all startActivity calls inside Gmail targeting ComposeActivityGmail
            // so HyperOS never plays its cross-task new-window zoom animation.
            Instrumentation::class.java.declaredMethods
                .filter { it.name == "execStartActivity" }
                .forEach { method ->
                    method.isAccessible = true
                    val paramTypes = method.parameterTypes
                    val intentIdx = paramTypes.indexOfFirst { it == Intent::class.java }
                    val bundleIdx = paramTypes.indexOfLast { it == Bundle::class.java }
                    if (intentIdx < 0) return@forEach

                    module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val who = chain.getArg(0)
                            val intent = chain.getArg(intentIdx) as? Intent
                            if (isComposeIntent(intent)) {
                                val hostAct = (who as? Activity) ?: currentActivity?.get()
                                if (hostAct != null && !isComposeActivity(hostAct)) {
                                    launchingHostActivity = WeakReference(hostAct)
                                    captureHostSnapshot(hostAct)?.let { snap ->
                                        pendingBackdropBitmap = snap
                                    }
                                }
                                intent?.apply {
                                    removeFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                                    removeFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                                    addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                                }
                                if (bundleIdx >= 0 && hostAct != null) {
                                    val zeroAnim = runCatching {
                                        ActivityOptions.makeCustomAnimation(hostAct, 0, 0).toBundle()
                                    }.getOrNull()
                                    if (zeroAnim != null) {
                                        val args = Array(paramTypes.size) { idx ->
                                            if (idx == bundleIdx) {
                                                val existing = chain.getArg(idx) as? Bundle
                                                if (existing != null) Bundle(existing).apply { putAll(zeroAnim) } else zeroAnim
                                            } else {
                                                chain.getArg(idx)
                                            }
                                        }
                                        val res = chain.proceed(args)
                                        applyZeroWindowTransition(hostAct)
                                        return@intercept res
                                    }
                                }
                                val res = chain.proceed()
                                if (hostAct != null) applyZeroWindowTransition(hostAct)
                                return@intercept res
                            }
                            chain.proceed()
                        }
                }

            // 2. Hook ComposeActivityGmail lifecycle to render it as an iOS bottom sheet
            val onCreate = Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java).apply { isAccessible = true }
            module.hook(onCreate)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val act = chain.thisObject as? Activity
                    if (isComposeActivity(act) && act != null) {
                        applyZeroWindowTransition(act)
                        runCatching {
                            act.setTranslucent(true)
                            act.window.setWindowAnimations(0)
                            act.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                        }
                    }
                    val result = chain.proceed()
                    if (isComposeActivity(act) && act != null) {
                        applyZeroWindowTransition(act)
                        runCatching { act.setTranslucent(true) }
                        excludeComposeTaskFromRecents(act)
                        ImmersiveNavigationHooks.activate(act)
                        setupIosComposeSheet(act)
                        registerIosBackCallback(act)
                    }
                    result
                }

            val onResume = Activity::class.java.getDeclaredMethod("onResume").apply { isAccessible = true }
            module.hook(onResume)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val act = chain.thisObject as? Activity
                    if (isComposeActivity(act) && act != null) {
                        applyZeroWindowTransition(act)
                        excludeComposeTaskFromRecents(act)
                    }
                    result
                }

            // Hook back press on ComposeActivityGmail so system back triggers our smooth slide-down
            val onBackTargets = linkedSetOf<java.lang.reflect.Method>()
            runCatching { onBackTargets.add(Activity::class.java.getDeclaredMethod("onBackPressed").apply { isAccessible = true }) }
            runCatching {
                val composeCls = Class.forName(REAL_COMPOSE_ACTIVITY, false, loader)
                onBackTargets.add(composeCls.getDeclaredMethod("onBackPressed").apply { isAccessible = true })
            }
            onBackTargets.forEach { backMethod ->
                module.hook(backMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val act = chain.thisObject as? Activity
                        val state = if (act != null && isComposeActivity(act)) composeSheets[act] else null
                        if (act != null && state != null && !state.allowRealFinish) {
                            if (!state.isDismissing) animateDismissComposeSheet(act, state)
                            return@intercept null
                        }
                        chain.proceed()
                    }
            }

            // Hook finish() on both Activity and ComposeActivityGmail (which overrides finish() as final)
            val finishTargets = linkedSetOf<java.lang.reflect.Method>()
            runCatching {
                finishTargets.add(Activity::class.java.getDeclaredMethod("finish").apply { isAccessible = true })
            }
            runCatching {
                finishTargets.add(Activity::class.java.getDeclaredMethod("finishAfterTransition").apply { isAccessible = true })
            }
            runCatching {
                val composeCls = Class.forName(REAL_COMPOSE_ACTIVITY, false, loader)
                finishTargets.add(composeCls.getDeclaredMethod("finish").apply { isAccessible = true })
            }
            finishTargets.forEach { finishMethod ->
                module.hook(finishMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val act = chain.thisObject as? Activity
                        if (!isComposeActivity(act) || act == null) {
                            return@intercept chain.proceed()
                        }
                        val state = composeSheets[act]
                        if (state == null || state.allowRealFinish) {
                            applyZeroWindowTransition(act)
                            val res = chain.proceed()
                            applyZeroWindowTransition(act)
                            return@intercept res
                        }
                        if (!state.isDismissing) {
                            animateDismissComposeSheet(act, state)
                        }
                        null
                    }
            }
        }
    }

    private fun excludeComposeTaskFromRecents(activity: Activity) {
        runCatching {
            val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return
            am.appTasks.forEach { task ->
                val info = runCatching { task.taskInfo }.getOrNull() ?: return@forEach
                val baseCls = info.baseIntent?.component?.className.orEmpty()
                val topCls = info.topActivity?.className.orEmpty()
                if (baseCls.contains("Compose", ignoreCase = true) || topCls.contains("Compose", ignoreCase = true)) {
                    task.setExcludeFromRecents(true)
                }
            }
        }
    }

    private fun registerIosBackCallback(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val callback = android.window.OnBackInvokedCallback {
                val state = composeSheets[activity]
                if (state != null && !state.allowRealFinish) {
                    if (!state.isDismissing) animateDismissComposeSheet(activity, state)
                } else {
                    activity.finish()
                }
            }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                1000000, // PRIORITY_OVERLAY
                callback
            )
        }
    }

    private fun statusBarHeight(activity: Activity): Int {
        val insets = activity.window?.decorView?.rootWindowInsets
        if (insets != null) {
            val top = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
            if (top > 0) return top
        }
        val resId = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) activity.resources.getDimensionPixelSize(resId) else (28 * activity.resources.displayMetrics.density).toInt()
    }

    private fun setupIosComposeSheet(activity: Activity) {
        if (composeSheets.containsKey(activity)) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val density = activity.resources.displayMetrics.density
        val metrics = activity.resources.displayMetrics
        val screenHeight = metrics.heightPixels.takeIf { it > 0 } ?: 2400
        val cornerRadius = 26f * density

        decor.setBackgroundColor(Color.TRANSPARENT)
        content.setBackgroundColor(Color.TRANSPARENT)
        var parentView = content.parent as? ViewGroup
        while (parentView != null && parentView !== decor) {
            parentView.setBackgroundColor(Color.TRANSPARENT)
            parentView = parentView.parent as? ViewGroup
        }

        // Layer 0: iOS parent window backdrop + dim scrim inside decorView
        val backdropContainer = FrameLayout(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val backdropImage = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            pendingBackdropBitmap?.takeIf { !it.isRecycled }?.let(::setImageBitmap)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (view.width > 0 && view.height > 0) {
                        outline.setRoundRect(0, 0, view.width, view.height, 22f * density)
                    }
                }
            }
            clipToOutline = true
        }
        val scrimView = View(activity).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }
        backdropContainer.addView(
            backdropImage,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        backdropContainer.addView(
            scrimView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        decor.addView(
            backdropContainer,
            0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Status bar icons light over the dark iOS sheet header backdrop
        runCatching {
            WindowCompat.getInsetsController(activity.window, decor).isAppearanceLightStatusBars = false
        }

        // Attach grabber pill + rounded top sheet outline to content
        val isDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val grabberView = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                this.cornerRadius = 3f * density
                setColor(if (isDark) 0x66FFFFFF else 0x4D000000)
            }
            elevation = 24f * density
        }

        val sb = statusBarHeight(activity)
        val sheetTopOffset = sb + (18f * density).toInt()
        val sheetBgColor = if (isDark) 0xFF1B1B1D.toInt() else Color.WHITE
        val sheetTarget: View = content
        sheetTarget.setBackgroundColor(sheetBgColor)
        content.setPadding(content.paddingLeft, content.paddingTop + (18f * density).toInt(), content.paddingRight, content.paddingBottom)
        sheetTarget.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (view.width > 0 && view.height > 0) {
                    outline.setRoundRect(
                        0,
                        sheetTopOffset.coerceAtMost(view.height / 4),
                        view.width,
                        view.height + cornerRadius.toInt(),
                        cornerRadius
                    )
                }
            }
        }
        sheetTarget.clipToOutline = true
        sheetTarget.elevation = 20f * density

        content.post {
            if (!activity.isDestroyed && grabberView.parent == null) {
                content.addView(
                    grabberView,
                    FrameLayout.LayoutParams((38f * density).toInt(), (4.5f * density).toInt(), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        topMargin = (7f * density).toInt()
                    }
                )
            }
        }

        val state = ComposeSheetState(
            backdropImage = backdropImage,
            scrimView = scrimView,
            sheetTarget = sheetTarget,
            screenHeight = screenHeight
        )
        composeSheets[activity] = state

        // Install iOS interactive pull-down-to-dismiss gesture on the top header zone
        installSheetPullDownGesture(activity, content, state, density)

        // Animate entrance from bottom -> 0f with iOS sheet curve
        sheetTarget.translationY = screenHeight.toFloat()
        backdropImage.pivotX = metrics.widthPixels / 2f
        backdropImage.pivotY = sb * 0.5f

        val enterAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340L
            interpolator = iosSheetInterpolator
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                applySheetProgress(state, p, density)
            }
        }
        state.activeAnimator = enterAnimator
        enterAnimator.start()
    }

    /** progress = 0f (closed at bottom) .. 1f (fully open sheet) */
    private fun applySheetProgress(state: ComposeSheetState, progress: Float, density: Float) {
        val p = progress.coerceIn(0f, 1f)
        state.sheetTarget.translationY = (1f - p) * state.screenHeight
        val scale = 1f - 0.085f * p
        state.backdropImage.scaleX = scale
        state.backdropImage.scaleY = scale
        state.backdropImage.translationY = (6f * density) * p
        state.scrimView.alpha = 0.42f * p
    }

    private fun installSheetPullDownGesture(
        activity: Activity,
        content: ViewGroup,
        state: ComposeSheetState,
        density: Float
    ) {
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        val dragZoneHeight = { statusBarHeight(activity) + (68f * density).toInt() }
        var dragging = false
        var downY = 0f
        var downX = 0f
        var velocityTracker: VelocityTracker? = null

        val touchOverlay = object : FrameLayout(activity) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                return false
            }
        }
        // Intercept on decorView via a lightweight touch wrapper on content's parent if possible,
        // or attach a drag handle strip at the top of content (grabber zone) so Toolbar buttons still work!
        val dragStrip = View(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            elevation = 25f * density
            setOnTouchListener { _, event ->
                if (state.isDismissing) return@setOnTouchListener true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = event.rawY
                        downX = event.rawX
                        dragging = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dy = event.rawY - downY
                        val dx = event.rawX - downX
                        if (!dragging && dy > touchSlop && dy > kotlin.math.abs(dx)) {
                            dragging = true
                            state.activeAnimator?.cancel()
                            hideKeyboard(activity)
                        }
                        if (dragging) {
                            val clampedDy = dy.coerceAtLeast(0f)
                            val openFraction = (1f - clampedDy / state.screenHeight).coerceIn(0f, 1f)
                            applySheetProgress(state, openFraction, density)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vy = velocityTracker?.yVelocity ?: 0f
                        velocityTracker?.recycle()
                        velocityTracker = null
                        if (dragging) {
                            dragging = false
                            val currentTranslation = state.sheetTarget.translationY
                            if (currentTranslation > 130f * density || vy > 850f * density) {
                                animateDismissComposeSheet(activity, state)
                            } else {
                                val startProgress = (1f - currentTranslation / state.screenHeight).coerceIn(0f, 1f)
                                ValueAnimator.ofFloat(startProgress, 1f).apply {
                                    duration = 260L
                                    interpolator = iosSheetInterpolator
                                    addUpdateListener { a ->
                                        applySheetProgress(state, a.animatedValue as Float, density)
                                    }
                                    state.activeAnimator = this
                                    start()
                                }
                            }
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
        }
        content.post {
            if (!activity.isDestroyed && dragStrip.parent == null) {
                val sb = statusBarHeight(activity)
                // Center 55% width at the top of the sheet so left Close (X/arrow) and right Send/Menu buttons remain 100% clickable!
                val stripWidth = (activity.resources.displayMetrics.widthPixels * 0.52f).toInt()
                content.addView(
                    dragStrip,
                    FrameLayout.LayoutParams(stripWidth, dragZoneHeight() - sb / 2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        topMargin = sb / 2
                    }
                )
            }
        }
        touchOverlay.visibility = View.GONE
    }

    private fun hideKeyboard(activity: Activity) {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val token = activity.currentFocus?.windowToken ?: activity.window?.decorView?.windowToken
            if (token != null) imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun animateDismissComposeSheet(activity: Activity, state: ComposeSheetState) {
        if (state.isDismissing) return
        state.isDismissing = true
        state.activeAnimator?.cancel()
        hideKeyboard(activity)

        val density = activity.resources.displayMetrics.density
        val startProgress = (1f - state.sheetTarget.translationY / state.screenHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
        val anim = ValueAnimator.ofFloat(startProgress, 0f).apply {
            duration = (290L * startProgress).toLong().coerceIn(140L, 290L)
            interpolator = iosSheetInterpolator
            addUpdateListener { a ->
                applySheetProgress(state, a.animatedValue as Float, density)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    completeRealFinish(activity, state)
                }
            })
        }
        state.activeAnimator = anim
        anim.start()
    }

    private fun completeRealFinish(activity: Activity, state: ComposeSheetState) {
        state.allowRealFinish = true
        composeSheets.remove(activity)
        applyZeroWindowTransition(activity)
        runCatching {
            activity.finishAndRemoveTask()
        }.onFailure {
            runCatching { activity.finish() }
        }
        applyZeroWindowTransition(activity)
    }

    fun bindActivity(activity: Activity) {
        if (!isComposeActivity(activity)) {
            currentActivity = WeakReference(activity)
        }
        fixMeetTopBar(activity)
    }

    fun fixMeetTopBar(activity: Activity) {
        if (!activity.javaClass.name.contains("HomeActivity")) return
        try {
            val titleView = activity.findViewById<View>(android.R.id.title)
            val parent = titleView?.parent as? View
            if (parent != null && (parent.visibility != View.GONE || parent.layoutParams?.height != 0)) {
                titleView.visibility = View.GONE
                parent.visibility = View.GONE
                if (parent.layoutParams != null && parent.layoutParams.height != 0) {
                    parent.layoutParams.height = 0
                }
            }

            val isDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val topColor = if (isDark) 0xFF1D1910.toInt() else 0xFFFFFFFF.toInt()

            if (activity.window.statusBarColor != topColor) {
                activity.window.statusBarColor = topColor
            }

            val tbId = activity.resources.getIdentifier("home_toolbar", "id", PACKAGE)
            if (tbId != 0) {
                activity.findViewById<View>(tbId)?.let { tb ->
                    if (tb.background == null || (tb.background as? android.graphics.drawable.ColorDrawable)?.color != topColor) {
                        tb.setBackgroundColor(topColor)
                    }
                }
            }

            val placeholderId = activity.resources.getIdentifier("hub_toolbar_fragment_placeholder", "id", PACKAGE)
            if (placeholderId != 0) {
                activity.findViewById<View>(placeholderId)?.let { ph ->
                    if (ph.background == null || (ph.background as? android.graphics.drawable.ColorDrawable)?.color != topColor) {
                        ph.setBackgroundColor(topColor)
                    }
                }
            }

            val coverId = activity.resources.getIdentifier("loading_cover_placeholder", "id", PACKAGE)
            if (coverId != 0) {
                activity.findViewById<View>(coverId)?.apply {
                    if (visibility != View.GONE) visibility = View.GONE
                }
            }

            val listId = activity.resources.getIdentifier("home_list", "id", PACKAGE)
            if (listId != 0) {
                val list = activity.findViewById<View>(listId)
                if (list != null) {
                    runCatching {
                        list.javaClass.methods.firstOrNull { it.name == "setItemAnimator" }?.invoke(list, null)
                    }
                }
            }

            val fabId = activity.resources.getIdentifier("hub_fab", "id", PACKAGE)
            if (fabId != 0) {
                activity.findViewById<View>(fabId)?.apply {
                    if (visibility != View.GONE) visibility = View.GONE
                }
            }
        } catch (_: Throwable) {}
    }

    @Volatile
    var isTransitioning: Boolean = false
    var shouldAnimateMailEnter: Boolean = false
    var shouldAnimateMeetEnter: Boolean = false

    fun checkAndApplyPendingAnimation(activity: Activity) {
        fixMeetTopBar(activity)
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val child = content.getChildAt(0)
        if (child != null && child.translationX != 0f) {
            child.translationX = 0f
        }
    }

    fun applyZeroWindowTransition(activity: Activity) {
        try {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(0, 0)
        } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                activity.overrideActivityTransition(0, 0, 0)
                activity.overrideActivityTransition(1, 0, 0)
            } catch (_: Throwable) {}
        }
    }

    fun applyTabTransition(activity: Activity, movingRight: Boolean, isClosing: Boolean = false) {
        applyZeroWindowTransition(activity)
    }

    fun detect(activity: Activity? = null, content: ViewGroup, isMeet: Boolean = false): Bar? {
        val act = activity ?: currentActivity?.get()
        val isMeetActivity = isMeet ||
            (act?.javaClass?.name?.contains("HomeActivity") == true) ||
            content.context.javaClass.name.contains("HomeActivity") ||
            (content.context as? android.content.ContextWrapper)?.baseContext?.javaClass?.name?.contains("HomeActivity") == true

        val hubId = content.resources.getIdentifier("hub_tabs_nav_container", "id", PACKAGE)
        val container = (if (hubId != 0) content.findViewById<ViewGroup>(hubId) else null)
            ?: descendants(content).filterIsInstance<ViewGroup>().firstOrNull {
                it.id != View.NO_ID && runCatching { it.resources.getResourceEntryName(it.id) }.getOrNull() == "hub_tabs_nav_container"
            } ?: (if (isMeetActivity) content else return null)

        if (container !== content) {
            container.alpha = 0f
            container.visibility = View.GONE
            container.translationY = 5000f
        } else {
            content.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    if (child != null) {
                        val hId = content.resources.getIdentifier("hub_tabs_nav_container", "id", PACKAGE)
                        if (child.id == hId || runCatching { child.resources.getResourceEntryName(child.id) }.getOrNull() == "hub_tabs_nav_container") {
                            child.alpha = 0f
                            child.visibility = View.GONE
                            child.translationY = 5000f
                        }
                    }
                }
                override fun onChildViewRemoved(parent: View?, child: View?) {}
            })
        }

        val composeId = content.resources.getIdentifier("compose_button", "id", PACKAGE)
        val composeButton = (if (composeId != 0) content.findViewById<View>(composeId) else null)
            ?: descendants(content).firstOrNull {
                it.id != View.NO_ID && runCatching { it.resources.getResourceEntryName(it.id) }.getOrNull() == "compose_button"
            }
        composeButton?.let { btn ->
            composeButtonRef = WeakReference(btn)
            btn.alpha = 0f
            btn.scaleX = 0f
            btn.scaleY = 0f
            btn.translationY = 5000f
        }

        val navId = content.resources.getIdentifier("hub_tabs_nav", "id", PACKAGE)
        val navView = if (container !== content) {
            (if (navId != 0) container.findViewById<ViewGroup>(navId) else null)
                ?: descendants(container).filterIsInstance<ViewGroup>().firstOrNull {
                    it.id != View.NO_ID && runCatching { it.resources.getResourceEntryName(it.id) }.getOrNull() == "hub_tabs_nav"
                } ?: container
        } else container

        if (container !== content) {
            bottomNavRef = WeakReference(navView)
        }

        val mailView = descendants(navView).firstOrNull { it.contentDescription?.contains("Mail", true) == true }
        val meetView = descendants(navView).firstOrNull { it.contentDescription?.contains("Meet", true) == true }

        val meetSelected = meetView?.isSelected == true || isMeetActivity
        selectedIndex = if (meetSelected) 2 else 0

        val dummyComposeView = composeButton ?: container

        val items = listOf(
            Item(view = mailView ?: navView, clickTarget = mailView ?: navView, label = "Mail", selected = selectedIndex == 0),
            Item(view = dummyComposeView, clickTarget = dummyComposeView, label = "Rédiger", selected = false),
            Item(view = meetView ?: navView, clickTarget = meetView ?: navView, label = "Meet", selected = selectedIndex == 2)
        )

        return Bar(container, items, selectedIndex)
    }

    fun click(index: Int, hostActivity: Activity? = null): Boolean {
        val act = hostActivity ?: currentActivity?.get() ?: return false
        return when (index) {
            0 -> {
                if (act.javaClass.name.contains("HomeActivity")) {
                    isTransitioning = false
                    try {
                        val intent = Intent().setClassName(PACKAGE, "com.google.android.gm.ConversationListActivityGmail")
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        act.startActivity(intent)
                        applyZeroWindowTransition(act)
                    } catch (_: Throwable) {
                        act.finish()
                        applyZeroWindowTransition(act)
                    }
                } else {
                    val nav = bottomNavRef?.get()
                    if (nav != null) {
                        val mailView = descendants(nav).firstOrNull { it.contentDescription?.contains("Mail", true) == true }
                        mailView?.performClick()
                    }
                }
                selectedIndex = 0
                true
            }
            1 -> {
                launchingHostActivity = WeakReference(act)
                captureHostSnapshot(act)?.let { snap ->
                    pendingBackdropBitmap = snap
                }
                val btn = composeButtonRef?.get()
                if (btn != null && btn.isAttachedToWindow && !act.javaClass.name.contains("HomeActivity")) {
                    val clicked = btn.performClick()
                    if (!clicked) btn.callOnClick()
                } else {
                    try {
                        val intent = Intent("com.android.mail.intent.action.LAUNCH_COMPOSE")
                            .setClassName(PACKAGE, COMPOSE_ACTIVITY)
                            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        val opts = ActivityOptions.makeCustomAnimation(act, 0, 0).toBundle()
                        act.startActivity(intent, opts)
                        applyZeroWindowTransition(act)
                    } catch (_: Throwable) {
                    }
                }
                true
            }
            2 -> {
                if (!act.javaClass.name.contains("HomeActivity")) {
                    isTransitioning = false
                    try {
                        val intent = Intent().setClassName(PACKAGE, MEET_ACTIVITY)
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        act.startActivity(intent)
                        applyZeroWindowTransition(act)
                    } catch (_: Throwable) {
                    }
                }
                selectedIndex = 2
                true
            }
            else -> false
        }
    }
}
