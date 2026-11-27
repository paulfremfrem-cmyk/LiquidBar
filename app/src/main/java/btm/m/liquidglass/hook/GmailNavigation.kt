package btm.m.liquidglass.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.view.WindowCompat
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

internal object GmailNavigation {
    const val PACKAGE = "com.google.android.gm"
    const val ACTIVITY = "com.google.android.apps.gmail.libraries.mailactivity.MailActivityGmail"
    const val MEET_ACTIVITY = "com.google.android.libraries.communications.conference.ui.largescreen.HomeActivity"
    const val COMPOSE_ACTIVITY = "com.google.android.gm.ComposeActivityGmail"
    private const val REAL_COMPOSE_ACTIVITY = "com.google.android.apps.gmail.libraries.compose.ComposeActivityGmail"
    private const val REAL_COMPOSE_EXTERNAL_ACTIVITY = "com.google.android.apps.gmail.libraries.compose.ComposeActivityGmailExternal"

    // Standard-launchMode, non-document, default-taskAffinity ("com.google.android.gm") host activities
    // declared in Gmail's AndroidManifest.xml with enableOnBackInvokedCallback=false.
    // Routing Compose intents through one of these prevents system_server from creating a second
    // com.google.android.gm.compose document Task/Window!
    private val PROXY_HOST_CANDIDATES = arrayOf(
        "com.android.email.activity.setup.EmailFolderSettingsActivity",
        "com.google.android.apps.gmail.libraries.settings.LabelSettingsActivity"
    )
    private const val EXTRA_REAL_COMPOSE_INTENT = "__liquidbar_real_compose_intent__"
    private const val EXTRA_REAL_COMPOSE_CLASS = "__liquidbar_real_compose_class__"
    private const val EXTRA_PROXIED_COMPOSE = "__liquidbar_proxied_compose__"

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
    private var activeComposeActivity: WeakReference<Activity>? = null
    private var composeButtonRef: WeakReference<View>? = null
    private var bottomNavRef: WeakReference<ViewGroup>? = null
    var selectedIndex: Int = 0
        private set

    @Volatile
    var isComposeOpenOrOpening: Boolean = false
        private set

    @Volatile
    private var composeLaunchPending: Boolean = false

    @Volatile
    private var composeStateListener: (() -> Unit)? = null

    fun setComposeStateListener(listener: (() -> Unit)?) {
        composeStateListener = listener
    }

    fun desiredTabIndex(activity: Activity): Int {
        if (isComposeOpenOrOpening) return 1
        return if (activity.javaClass.name.contains("HomeActivity")) 2 else 0
    }

    private fun markComposeOpening() {
        if (!isComposeOpenOrOpening) {
            isComposeOpenOrOpening = true
            composeStateListener?.invoke()
        }
    }

    private fun markComposeClosed() {
        composeLaunchPending = false
        if (isComposeOpenOrOpening) {
            isComposeOpenOrOpening = false
            composeStateListener?.invoke()
        }
    }

    @Volatile
    private var composeSheetHooksInstalled = false
    @Volatile
    private var cachedProxyHostClass: String? = null
    @Volatile
    private var pendingBackdropBitmap: Bitmap? = null
    @Volatile
    private var pendingRealComposeIntent: Intent? = null
    private var launchingHostActivity: WeakReference<Activity>? = null

    private data class ComposeSheetState(
        val backdropBgView: View,
        val backdropImage: ImageView,
        val hasBackdrop: Boolean,
        val scrimView: View,
        val sheetTarget: View,
        val screenHeight: Int,
        val statusBarHeight: Int,
        val sheetTopOffset: Int,
        val isProxiedSameTask: Boolean,
        var backdropCornerRadius: Float = 0f,
        var isDismissing: Boolean = false,
        var allowRealFinish: Boolean = false,
        var activeAnimator: ValueAnimator? = null,
        var isDraggingSheet: Boolean = false,
        var touchInDragZone: Boolean = false,
        var downRawX: Float = 0f,
        var downRawY: Float = 0f,
        var velocityTracker: VelocityTracker? = null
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

    private fun unwrapActivity(context: Context?): Activity? {
        var cur = context
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    private fun resolveProxyHostActivity(context: Context): String? {
        cachedProxyHostClass?.let { return it }
        val pm = context.packageManager
        for (candidate in PROXY_HOST_CANDIDATES) {
            val ok = runCatching {
                val info = pm.getActivityInfo(ComponentName(PACKAGE, candidate), 0)
                info.enabled && info.documentLaunchMode == 0 && info.launchMode == 0
            }.getOrDefault(false)
            if (ok) {
                cachedProxyHostClass = candidate
                return candidate
            }
        }
        return null
    }

    private fun isComposeIntent(intent: Intent?, loader: ClassLoader? = null): Boolean {
        intent ?: return false
        val cls = intent.component?.className.orEmpty()
        if (cls in PROXY_HOST_CANDIDATES) return false
        val action = intent.action.orEmpty()
        val matchesTarget = cls.contains("ComposeActivityGmail", ignoreCase = true) ||
            cls.contains("ComposeV2", ignoreCase = true) ||
            action == "com.android.mail.intent.action.LAUNCH_COMPOSE"
        if (!matchesTarget) return false
        if (loader != null) {
            runCatching { intent.setExtrasClassLoader(loader) }
        }
        return runCatching { !intent.hasExtra(EXTRA_REAL_COMPOSE_INTENT) }.getOrDefault(true)
    }

    private fun targetRealComposeClass(intent: Intent): String {
        val cls = intent.component?.className.orEmpty()
        return if (cls.contains("External", ignoreCase = true)) {
            REAL_COMPOSE_EXTERNAL_ACTIVITY
        } else {
            REAL_COMPOSE_ACTIVITY
        }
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
        val scale = 0.75f
        val bw = (w * scale).toInt().coerceAtLeast(1)
        val bh = (h * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        decor.draw(canvas)
        bitmap
    }.getOrNull()

    private fun buildSameTaskProxyIntent(proxyClass: String, original: Intent): Intent {
        val clonedOriginal = Intent(original)
        val realClass = targetRealComposeClass(original)
        if (clonedOriginal.component == null || clonedOriginal.component?.className?.contains("ComposeV2") == true) {
            clonedOriginal.component = ComponentName(PACKAGE, realClass)
        }
        pendingRealComposeIntent = Intent(clonedOriginal)
        val keptFlags = original.flags and (
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        return Intent()
            .setClassName(PACKAGE, proxyClass)
            .addFlags(keptFlags or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            .apply {
                if (original.clipData != null) {
                    clipData = original.clipData
                }
                putExtra(EXTRA_REAL_COMPOSE_CLASS, realClass)
                putExtra(EXTRA_REAL_COMPOSE_INTENT, clonedOriginal)
            }
    }

    fun installComposeSheetHooks(module: XposedModule, loader: ClassLoader) {
        if (composeSheetHooksInstalled) return
        synchronized(this) {
            if (composeSheetHooksInstalled) return
            composeSheetHooksInstalled = true

            // 1. Intercept all startActivity calls inside Gmail targeting ComposeActivityGmail and
            // substitute a same-task, non-document proxy component so system_server places Compose
            // directly onto MailActivityGmail's single Task (zero second window!).
            Instrumentation::class.java.declaredMethods
                .filter { it.name == "execStartActivity" }
                .forEach { method ->
                    method.isAccessible = true
                    val paramTypes = method.parameterTypes
                    val intentIdx = paramTypes.indexOfFirst { it == Intent::class.java }
                    val reqCodeIdx = if (intentIdx >= 0 && intentIdx + 1 < paramTypes.size && paramTypes[intentIdx + 1] == Int::class.javaPrimitiveType) {
                        intentIdx + 1
                    } else {
                        -1
                    }
                    val bundleIdx = paramTypes.indexOfLast { it == Bundle::class.java }
                    if (intentIdx < 0) return@forEach

                    module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val who = chain.getArg(0) as? Context
                            val token = if (paramTypes.size > 2) chain.getArg(2) else null
                            val intent = chain.getArg(intentIdx) as? Intent
                            if (intent != null && isComposeIntent(intent, loader)) {
                                composeLaunchPending = false
                                markComposeOpening()
                                val unwrappedCaller = unwrapActivity(who)
                                val hostAct = (unwrappedCaller?.takeIf { !it.isFinishing && !it.isDestroyed })
                                    ?: currentActivity?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

                                if (hostAct != null && !isComposeActivity(hostAct)) {
                                    launchingHostActivity = WeakReference(hostAct)
                                    captureHostSnapshot(hostAct)?.let { snap ->
                                        pendingBackdropBitmap = snap
                                    }
                                }

                                val ctxForResolve = hostAct ?: who
                                val proxyClass = ctxForResolve?.let(::resolveProxyHostActivity)
                                val zeroAnim = if (hostAct != null) {
                                    runCatching { ActivityOptions.makeCustomAnimation(hostAct, 0, 0).toBundle() }.getOrNull()
                                } else null

                                if (proxyClass != null && hostAct != null) {
                                    val proxyIntent = buildSameTaskProxyIntent(proxyClass, intent)
                                    val reqCode = if (reqCodeIdx >= 0) (chain.getArg(reqCodeIdx) as? Int ?: -1) else -1

                                    if (token != null) {
                                        val args = Array(paramTypes.size) { idx ->
                                            when (idx) {
                                                intentIdx -> proxyIntent
                                                bundleIdx -> {
                                                    val existing = chain.getArg(idx) as? Bundle
                                                    if (zeroAnim != null) {
                                                        if (existing != null) Bundle(existing).apply { putAll(zeroAnim) } else zeroAnim
                                                    } else existing
                                                }
                                                else -> chain.getArg(idx)
                                            }
                                        }
                                        val res = chain.proceed(args)
                                        applyZeroWindowTransition(hostAct)
                                        return@intercept res
                                    } else if (reqCode < 0) {
                                        if (zeroAnim != null) {
                                            hostAct.startActivity(proxyIntent, zeroAnim)
                                        } else {
                                            hostAct.startActivity(proxyIntent)
                                        }
                                        applyZeroWindowTransition(hostAct)
                                        return@intercept null
                                    }
                                }

                                intent.removeFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                                intent.removeFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                                intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                                val res = chain.proceed()
                                if (hostAct != null) applyZeroWindowTransition(hostAct)
                                return@intercept res
                            }
                            chain.proceed()
                        }
                }

            // 2. Swap the proxy component back to the real ComposeActivityGmail at instantiation time
            // before Activity.attach() runs!
            runCatching {
                val newActMethod = Instrumentation::class.java.getDeclaredMethod(
                    "newActivity",
                    ClassLoader::class.java,
                    String::class.java,
                    Intent::class.java
                ).apply { isAccessible = true }

                module.hook(newActMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val cl = (chain.getArg(0) as? ClassLoader) ?: loader
                        val className = chain.getArg(1) as? String
                        val intent = chain.getArg(2) as? Intent
                        if (className != null && className in PROXY_HOST_CANDIDATES && intent != null) {
                            runCatching { intent.setExtrasClassLoader(cl) }
                            val hasProxyMarker = runCatching { intent.hasExtra(EXTRA_REAL_COMPOSE_INTENT) }.getOrDefault(false)
                            if (hasProxyMarker || pendingRealComposeIntent != null) {
                                val realClass = runCatching {
                                    intent.getStringExtra(EXTRA_REAL_COMPOSE_CLASS)
                                }.getOrNull().takeUnless { it.isNullOrBlank() } ?: REAL_COMPOSE_ACTIVITY

                                @Suppress("DEPRECATION")
                                val extractedRealIntent: Intent? = pendingRealComposeIntent ?: runCatching {
                                    if (Build.VERSION.SDK_INT >= 33) {
                                        intent.getParcelableExtra(EXTRA_REAL_COMPOSE_INTENT, Intent::class.java)
                                    } else {
                                        intent.getParcelableExtra(EXTRA_REAL_COMPOSE_INTENT) as? Intent
                                    }
                                }.getOrNull()
                                pendingRealComposeIntent = null

                                val realComp = ComponentName(PACKAGE, realClass)
                                if (extractedRealIntent != null) {
                                    runCatching { extractedRealIntent.setExtrasClassLoader(cl) }
                                    intent.action = extractedRealIntent.action ?: "com.android.mail.intent.action.LAUNCH_COMPOSE"
                                    intent.setDataAndType(extractedRealIntent.data, extractedRealIntent.type)
                                    intent.component = extractedRealIntent.component ?: realComp
                                    if (extractedRealIntent.clipData != null) {
                                        intent.clipData = extractedRealIntent.clipData
                                    }
                                    val realExtras = runCatching { extractedRealIntent.extras }.getOrNull()
                                    intent.replaceExtras(realExtras)
                                } else {
                                    intent.removeExtra(EXTRA_REAL_COMPOSE_INTENT)
                                    intent.removeExtra(EXTRA_REAL_COMPOSE_CLASS)
                                    intent.action = "com.android.mail.intent.action.LAUNCH_COMPOSE"
                                    intent.component = realComp
                                }
                                intent.putExtra(EXTRA_PROXIED_COMPOSE, true)

                                val targetClass = cl.loadClass(realClass)
                                val ctor = targetClass.getDeclaredConstructor().apply { isAccessible = true }
                                return@intercept ctor.newInstance() as Activity
                            }
                        }
                        chain.proceed()
                    }
            }

            // 3. Fix up Theme (@style for ComposeActivityGmail), ActivityInfo, ComponentName, and
            // translucent window BEFORE ComposeActivityGmail.onCreate() executes, then mount the iOS sheet!
            val onCreateMethods = mutableListOf<Method>()
            runCatching {
                onCreateMethods.add(
                    Instrumentation::class.java.getDeclaredMethod(
                        "callActivityOnCreate",
                        Activity::class.java,
                        Bundle::class.java
                    ).apply { isAccessible = true }
                )
            }
            runCatching {
                onCreateMethods.add(
                    Instrumentation::class.java.getDeclaredMethod(
                        "callActivityOnCreate",
                        Activity::class.java,
                        Bundle::class.java,
                        PersistableBundle::class.java
                    ).apply { isAccessible = true }
                )
            }
            onCreateMethods.forEach { createMethod ->
                module.hook(createMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val act = chain.getArg(0) as? Activity
                        if (act != null && isComposeActivity(act)) {
                            prepareComposeActivityBeforeCreate(act)
                        }
                        val result = chain.proceed()
                        if (act != null && isComposeActivity(act)) {
                            composeLaunchPending = false
                            markComposeOpening()
                            activeComposeActivity = WeakReference(act)
                            applyZeroWindowTransition(act)
                            runCatching { act.setTranslucent(true) }
                            cleanupSeparateComposeTasks(act)
                            ImmersiveNavigationHooks.activate(act)
                            setupIosComposeSheet(act)
                            registerIosBackCallback(act)
                        }
                        result
                    }
            }

            val onDestroy = Activity::class.java.getDeclaredMethod("onDestroy").apply { isAccessible = true }
            module.hook(onDestroy)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val act = chain.thisObject as? Activity
                    val result = chain.proceed()
                    if (act != null && isComposeActivity(act) && act.isFinishing) {
                        if (activeComposeActivity?.get() === act) {
                            activeComposeActivity = null
                        }
                        markComposeClosed()
                    }
                    result
                }

            val onResume = Activity::class.java.getDeclaredMethod("onResume").apply { isAccessible = true }
            module.hook(onResume)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val act = chain.thisObject as? Activity
                    if (act != null && isComposeActivity(act)) {
                        activeComposeActivity = WeakReference(act)
                        applyZeroWindowTransition(act)
                    }
                    result
                }

            // 4. Non-intrusive iOS pull-down-to-dismiss gesture via Activity.dispatchTouchEvent:
            // Taps on ANY toolbar button (Back, AI Write, Attach, Send, More) pass straight through,
            // while a downward vertical drag starting on the sheet header smoothly drags the sheet!
            runCatching {
                val dispatchTouch = Activity::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java).apply {
                    isAccessible = true
                }
                module.hook(dispatchTouch)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val act = chain.thisObject as? Activity
                        val ev = chain.getArg(0) as? MotionEvent
                        val state = if (act != null && isComposeActivity(act)) composeSheets[act] else null
                        if (act != null && ev != null && state != null) {
                            if (handleComposeSheetTouch(act, state, ev) { cancelEv -> chain.proceed(arrayOf(cancelEv)) }) {
                                return@intercept true
                            }
                        }
                        chain.proceed()
                    }
            }

            // 5. Hook Back press on ComposeActivityGmail so system Back triggers our smooth iOS slide-down
            val onBackTargets = linkedSetOf<Method>()
            runCatching { onBackTargets.add(Activity::class.java.getDeclaredMethod("onBackPressed").apply { isAccessible = true }) }
            listOf(REAL_COMPOSE_ACTIVITY, REAL_COMPOSE_EXTERNAL_ACTIVITY).forEach { clsName ->
                runCatching {
                    val composeCls = Class.forName(clsName, false, loader)
                    onBackTargets.add(composeCls.getDeclaredMethod("onBackPressed").apply { isAccessible = true })
                }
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

            // 6. Hook finish() on Activity and ComposeActivityGmail (final override)
            val finishTargets = linkedSetOf<Method>()
            runCatching { finishTargets.add(Activity::class.java.getDeclaredMethod("finish").apply { isAccessible = true }) }
            runCatching { finishTargets.add(Activity::class.java.getDeclaredMethod("finishAfterTransition").apply { isAccessible = true }) }
            listOf(REAL_COMPOSE_ACTIVITY, REAL_COMPOSE_EXTERNAL_ACTIVITY).forEach { clsName ->
                runCatching {
                    val composeCls = Class.forName(clsName, false, loader)
                    finishTargets.add(composeCls.getDeclaredMethod("finish").apply { isAccessible = true })
                }
            }
            finishTargets.forEach { finishMethod ->
                module.hook(finishMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val act = chain.thisObject as? Activity
                        if (act == null || !isComposeActivity(act)) {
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

    private fun handleComposeSheetTouch(
        activity: Activity,
        state: ComposeSheetState,
        ev: MotionEvent,
        dispatchCancelToUnderlying: (MotionEvent) -> Unit
    ): Boolean {
        if (state.isDismissing) return true
        val density = activity.resources.displayMetrics.density
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val headerBottomY = state.sheetTopOffset + (78f * density)
                state.touchInDragZone = ev.rawY >= (state.sheetTopOffset - 12f * density) && ev.rawY <= headerBottomY
                state.isDraggingSheet = false
                state.downRawX = ev.rawX
                state.downRawY = ev.rawY
                state.velocityTracker?.recycle()
                state.velocityTracker = if (state.touchInDragZone) {
                    VelocityTracker.obtain().also { it.addMovement(ev) }
                } else null
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!state.touchInDragZone) return false
                state.velocityTracker?.addMovement(ev)
                val dy = ev.rawY - state.downRawY
                val dx = ev.rawX - state.downRawX
                if (!state.isDraggingSheet && dy > touchSlop && dy > abs(dx) * 1.15f) {
                    state.isDraggingSheet = true
                    state.activeAnimator?.cancel()
                    hideKeyboard(activity)
                    val now = SystemClock.uptimeMillis()
                    val cancelEvent = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, ev.x, ev.y, 0)
                    runCatching { dispatchCancelToUnderlying(cancelEvent) }
                    cancelEvent.recycle()
                }
                if (state.isDraggingSheet) {
                    val clampedDy = dy.coerceAtLeast(0f)
                    val openFraction = (1f - clampedDy / state.screenHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
                    applySheetProgress(state, openFraction, density)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!state.touchInDragZone) return false
                state.touchInDragZone = false
                state.velocityTracker?.addMovement(ev)
                state.velocityTracker?.computeCurrentVelocity(1000)
                val vy = state.velocityTracker?.yVelocity ?: 0f
                state.velocityTracker?.recycle()
                state.velocityTracker = null

                if (state.isDraggingSheet) {
                    state.isDraggingSheet = false
                    val currentTranslation = state.sheetTarget.translationY
                    if (currentTranslation > 125f * density || vy > 820f * density) {
                        animateDismissComposeSheet(activity, state)
                    } else {
                        val startProgress = (1f - currentTranslation / state.screenHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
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
                    return true
                }
                return false
            }
            else -> return state.isDraggingSheet
        }
    }

    @Suppress("DEPRECATION")
    private fun prepareComposeActivityBeforeCreate(act: Activity) {
        applyZeroWindowTransition(act)
        val realComp = ComponentName(PACKAGE, act.javaClass.name)
        runCatching {
            val realInfo = act.packageManager.getActivityInfo(realComp, 0)
            if (realInfo.themeResource != 0) {
                act.setTheme(realInfo.themeResource)
            }
            runCatching {
                Activity::class.java.getDeclaredField("mActivityInfo").apply { isAccessible = true }.set(act, realInfo)
            }
            runCatching {
                Activity::class.java.getDeclaredField("mComponent").apply { isAccessible = true }.set(act, realComp)
            }
            val softMode = if (realInfo.softInputMode != 0) {
                realInfo.softInputMode
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            act.window?.setSoftInputMode(softMode)
        }
        runCatching {
            act.setTranslucent(true)
            act.window?.setWindowAnimations(0)
            act.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
    }

    /**
     * Removes any stale separate `com.google.android.gm.compose` task left over from previous launches,
     * while NEVER touching the main `MailActivityGmail` shared task!
     */
    private fun cleanupSeparateComposeTasks(referenceActivity: Activity) {
        runCatching {
            val am = referenceActivity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val myTaskId = referenceActivity.taskId
            val isMainHost = !isComposeActivity(referenceActivity)
            am.appTasks.forEach { task ->
                val info = runCatching { task.taskInfo }.getOrNull() ?: return@forEach
                val baseCls = info.baseIntent.component?.className.orEmpty()
                val topCls = info.topActivity?.className.orEmpty()
                val looksLikeSeparateComposeTask = baseCls.contains("Compose", ignoreCase = true) ||
                    (topCls.contains("Compose", ignoreCase = true) && !baseCls.contains("MailActivity", ignoreCase = true) && !baseCls.contains("ConversationList", ignoreCase = true))
                if (looksLikeSeparateComposeTask) {
                    if (isMainHost && info.taskId != myTaskId) {
                        runCatching { task.finishAndRemoveTask() }
                    } else if (!isMainHost && referenceActivity.isTaskRoot && info.taskId == myTaskId) {
                        runCatching { task.setExcludeFromRecents(true) }
                    }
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
        val sb = statusBarHeight(activity)
        val cornerRadius = 26f * density

        decor.setBackgroundColor(Color.TRANSPARENT)
        content.setBackgroundColor(Color.TRANSPARENT)
        var parentView = content.parent as? ViewGroup
        while (parentView != null && parentView !== decor) {
            parentView.setBackgroundColor(Color.TRANSPARENT)
            parentView = parentView.parent as? ViewGroup
        }

        val snapBitmap = launchingHostActivity?.get()
            ?.takeIf { !it.isDestroyed && !isComposeActivity(it) }
            ?.let(::captureHostSnapshot)
            ?.also { pendingBackdropBitmap = it }
            ?: pendingBackdropBitmap?.takeIf { !it.isRecycled }
        val hasBackdrop = snapBitmap != null
        val isProxiedSameTask = runCatching {
            activity.intent?.getBooleanExtra(EXTRA_PROXIED_COMPOSE, false) == true || !activity.isTaskRoot
        }.getOrDefault(!activity.isTaskRoot)

        // Layer 0: Black iOS stage + receding rounded parent inbox card + dim scrim
        val backdropContainer = FrameLayout(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val backdropBgView = View(activity).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }
        val backdropImage = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            if (snapBitmap != null) {
                setImageBitmap(snapBitmap)
            }
            clipToOutline = true
        }
        val scrimView = View(activity).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }
        backdropContainer.addView(
            backdropBgView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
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

        runCatching {
            WindowCompat.getInsetsController(activity.window, decor).isAppearanceLightStatusBars = false
        }

        val isDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val grabberTint = runCatching {
            val base = activity.getColor(
                if (isDark) android.R.color.system_on_surface_variant_dark
                else android.R.color.system_on_surface_variant_light
            )
            (base and 0x00FFFFFF) or (if (isDark) 0x66000000 else 0x52000000)
        }.getOrDefault(if (isDark) 0x5CFFFFFF else 0x45000000)
        val grabberView = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                this.cornerRadius = 2.5f * density
                setColor(grabberTint)
            }
            elevation = 24f * density
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        // Top of the rounded sheet sits 14dp below status bar; 28dp top padding gives the grabber pill
        // its own clean row ABOVE Gmail's Compose toolbar icons!
        val sheetTopOffset = sb + (14f * density).toInt()
        val extraHeaderPadding = (28f * density).toInt()
        val sheetBgColor = runCatching {
            activity.getColor(
                if (isDark) android.R.color.system_surface_dark
                else android.R.color.system_surface_light
            )
        }.getOrDefault(if (isDark) 0xFF1B1B1D.toInt() else Color.WHITE)
        val sheetTarget: View = content
        sheetTarget.setBackgroundColor(sheetBgColor)
        content.setPadding(
            content.paddingLeft,
            content.paddingTop + extraHeaderPadding,
            content.paddingRight,
            content.paddingBottom
        )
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
                // Note: FrameLayout (`android.R.id.content`) applies its `paddingTop` (`extraHeaderPadding`)
                // to child layout positions, so `topMargin = sb + 22dp - extraHeaderPadding` places the
                // grabber pill precisely 8dp below `sheetTopOffset` and cleanly above the toolbar row!
                val desiredTopInContent = sheetTopOffset + (8f * density).toInt() - content.paddingTop
                content.addView(
                    grabberView,
                    FrameLayout.LayoutParams(
                        (36f * density).toInt(),
                        (4.5f * density).toInt(),
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    ).apply {
                        topMargin = desiredTopInContent
                    }
                )
            }
        }

        val state = ComposeSheetState(
            backdropBgView = backdropBgView,
            backdropImage = backdropImage,
            hasBackdrop = hasBackdrop,
            scrimView = scrimView,
            sheetTarget = sheetTarget,
            screenHeight = screenHeight,
            statusBarHeight = sb,
            sheetTopOffset = sheetTopOffset,
            isProxiedSameTask = isProxiedSameTask
        )
        backdropImage.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (view.width > 0 && view.height > 0) {
                    outline.setRoundRect(0, 0, view.width, view.height, state.backdropCornerRadius)
                }
            }
        }
        composeSheets[activity] = state

        sheetTarget.translationY = screenHeight.toFloat()
        backdropImage.pivotX = metrics.widthPixels / 2f
        backdropImage.pivotY = 0f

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
        if (state.hasBackdrop) {
            state.backdropBgView.alpha = (p * 3.2f).coerceIn(0f, 1f)
            val scale = 1f - 0.075f * p
            state.backdropImage.scaleX = scale
            state.backdropImage.scaleY = scale
            state.backdropImage.translationY = (state.statusBarHeight * 0.22f + 4f * density) * p
            state.backdropCornerRadius = (22f * density) * p
            state.backdropImage.invalidateOutline()
            state.scrimView.alpha = 0.36f * p
        } else {
            state.backdropBgView.alpha = 0f
            state.scrimView.alpha = 0.48f * p
        }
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
        if (activeComposeActivity?.get() === activity) {
            activeComposeActivity = null
        }
        markComposeClosed()
        applyZeroWindowTransition(activity)
        // CRITICAL: When Compose runs inside MailActivityGmail's single shared Task (!isTaskRoot),
        // call finish() ONLY so we pop Compose off the backstack without removing MailActivityGmail's Task!
        if (state.isProxiedSameTask || !activity.isTaskRoot) {
            runCatching { activity.finish() }
        } else {
            runCatching { activity.finishAndRemoveTask() }
                .onFailure { runCatching { activity.finish() } }
        }
        applyZeroWindowTransition(activity)
        launchingHostActivity?.get()?.let(::applyZeroWindowTransition)
    }

    fun bindActivity(activity: Activity) {
        if (!isComposeActivity(activity)) {
            currentActivity = WeakReference(activity)
            cleanupSeparateComposeTasks(activity)
        }
        fixMeetTopBar(activity)
    }

    @Suppress("DEPRECATION")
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
            val topColor = runCatching {
                activity.getColor(
                    if (isDark) android.R.color.system_surface_dark
                    else android.R.color.system_surface_light
                )
            }.getOrDefault(if (isDark) 0xFF1D1910.toInt() else 0xFFFFFFFF.toInt())

            if (activity.window.statusBarColor != topColor) {
                activity.window.statusBarColor = topColor
            }

            val tbId = activity.resources.getIdentifier("home_toolbar", "id", PACKAGE)
            if (tbId != 0) {
                activity.findViewById<View>(tbId)?.let { tb ->
                    if (tb.background == null || (tb.background as? ColorDrawable)?.color != topColor) {
                        tb.setBackgroundColor(topColor)
                    }
                }
            }

            val placeholderId = activity.resources.getIdentifier("hub_toolbar_fragment_placeholder", "id", PACKAGE)
            if (placeholderId != 0) {
                activity.findViewById<View>(placeholderId)?.let { ph ->
                    if (ph.background == null || (ph.background as? ColorDrawable)?.color != topColor) {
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
            (content.context as? ContextWrapper)?.baseContext?.javaClass?.name?.contains("HomeActivity") == true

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
                markComposeClosed()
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
                if (composeLaunchPending) return true
                val existingCompose = activeComposeActivity?.get()
                if (existingCompose != null && !existingCompose.isFinishing && !existingCompose.isDestroyed) {
                    markComposeOpening()
                    return true
                }
                composeLaunchPending = true
                markComposeOpening()
                selectedIndex = 1
                launchingHostActivity = WeakReference(act)

                val triggerCompose = Runnable {
                    if (act.isFinishing || act.isDestroyed) {
                        markComposeClosed()
                        return@Runnable
                    }
                    captureHostSnapshot(act)?.let { snap ->
                        pendingBackdropBitmap = snap
                    }
                    val btn = composeButtonRef?.get()
                    var launched = false
                    if (btn != null && btn.isAttachedToWindow && !act.javaClass.name.contains("HomeActivity")) {
                        launched = btn.performClick()
                        if (!launched) {
                            launched = btn.callOnClick()
                        }
                    }
                    if (!launched) {
                        try {
                            val intent = Intent("com.android.mail.intent.action.LAUNCH_COMPOSE")
                                .setClassName(PACKAGE, COMPOSE_ACTIVITY)
                                .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                            val opts = ActivityOptions.makeCustomAnimation(act, 0, 0).toBundle()
                            act.startActivity(intent, opts)
                            applyZeroWindowTransition(act)
                        } catch (_: Throwable) {
                            markComposeClosed()
                        }
                    }
                    act.window?.decorView?.postDelayed({
                        if (composeLaunchPending && activeComposeActivity?.get() == null) {
                            markComposeClosed()
                        }
                    }, 1500L)
                }

                val decor = act.window?.decorView
                if (decor != null) {
                    decor.postDelayed(triggerCompose, 95L)
                } else {
                    triggerCompose.run()
                }
                true
            }
            2 -> {
                markComposeClosed()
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
