package btm.m.liquidglass.hook

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Insets
import android.graphics.drawable.ColorDrawable
import android.os.Build
import btm.m.os4.systemuihook.ModuleLog as Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier as ReflectModifier
import java.util.WeakHashMap

object ImmersiveNavigationHooks {
    private const val TAG = "CustomNav-Immersive"
    private var contentInsetsLogWritten = false
    private val immersiveWindows = WeakHashMap<Window, Unit>()
    private val hostNavigationBackgroundNames = arrayOf(
        "navigationBarBackground",
        "navigationBarBackgroundPadLand",
        "navigation_bar_background",
        "navigationSpace"
    )

    @JvmStatic
    fun install(module: XposedModule) {
        safeInstall(module, "navigation bar color") {
            hookWindowSetter(module, "setNavigationBarColor", Int::class.javaPrimitiveType!!) {
                arrayOf<Any>(Color.TRANSPARENT)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) safeInstall(module, "navigation divider") {
            hookWindowSetter(module, "setNavigationBarDividerColor", Int::class.javaPrimitiveType!!) {
                arrayOf<Any>(Color.TRANSPARENT)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) safeInstall(module, "navigation contrast") {
            hookWindowSetter(module, "setNavigationBarContrastEnforced", Boolean::class.javaPrimitiveType!!) {
                arrayOf<Any>(false)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) safeInstall(module, "edge-to-edge") {
            hookWindowSetter(module, "setDecorFitsSystemWindows", Boolean::class.javaPrimitiveType!!) {
                arrayOf<Any>(false)
            }
        }
        safeInstall(module, "content navigation insets") {
            hookContentInsets(module)
        }

        safeInstall(module, "activity resume") {
            hookActivityMethod(module, "onResume") { activity ->
                applyImmersiveNavigation(activity)
                activity.window.decorView.post { applyImmersiveNavigation(activity) }
            }
        }
        safeInstall(module, "window focus") {
            hookActivityMethod(
                module = module,
                name = "onWindowFocusChanged",
                parameterTypes = arrayOf(Boolean::class.javaPrimitiveType!!)
            ) { activity, chain ->
                if (chain.getArg(0) == true) applyImmersiveNavigation(activity)
            }
        }
        btm.m.os4.systemuihook.HookModuleLogger.log(module, Log.INFO, TAG, "Transparent system navigation hooks installed")
    }

    private fun safeInstall(module: XposedModule, feature: String, block: () -> Unit) {
        runCatching(block).onFailure { error ->
            btm.m.os4.systemuihook.HookModuleLogger.log(module, Log.WARN, TAG, "Unable to hook $feature", error)
        }
    }

    private fun hookWindowSetter(
        module: XposedModule,
        name: String,
        parameterType: Class<*>,
        arguments: () -> Array<Any>
    ) {
        val phoneWindow = Class.forName("com.android.internal.policy.PhoneWindow")
        val method = findConcreteMethod(phoneWindow, name, parameterType)
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val window = chain.thisObject as? Window
                if (window != null && isImmersiveWindow(window)) {
                    chain.proceed(arguments())
                } else {
                    chain.proceed()
                }
            }
    }

    private fun findConcreteMethod(type: Class<*>, name: String, vararg parameters: Class<*>): Method {
        var current: Class<*>? = type
        while (current != null) {
            runCatching { current.getDeclaredMethod(name, *parameters) }.getOrNull()?.let { method ->
                if (!ReflectModifier.isAbstract(method.modifiers)) {
                    return method.apply { isAccessible = true }
                }
            }
            current = current.superclass
        }
        throw NoSuchMethodException("${type.name}#$name")
    }

    private fun hookActivityMethod(
        module: XposedModule,
        name: String,
        parameterTypes: Array<Class<*>> = emptyArray(),
        after: (Activity, XposedInterface.Chain) -> Unit
    ) {
        val method: Method = Activity::class.java.getDeclaredMethod(name, *parameterTypes).apply {
            isAccessible = true
        }
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? Activity)?.let { after(it, chain) }
                result
            }
    }

    private fun hookActivityMethod(
        module: XposedModule,
        name: String,
        after: (Activity) -> Unit
    ) = hookActivityMethod(module, name, emptyArray()) { activity, _ -> after(activity) }

    private fun hookContentInsets(module: XposedModule) {
        val method = View::class.java.getDeclaredMethod(
            "dispatchApplyWindowInsets",
            WindowInsets::class.java
        ).apply { isAccessible = true }
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val view = chain.thisObject as? View
                val insets = chain.getArg(0) as? WindowInsets
                if (view?.id != android.R.id.content || insets == null ||
                    !isImmersiveContent(view)
                ) {
                    chain.proceed()
                } else {
                    if (!contentInsetsLogWritten) {
                        contentInsetsLogWritten = true
                        btm.m.os4.systemuihook.HookModuleLogger.log(module, Log.INFO, TAG, "Navigation insets removed from host content")
                    }
                    chain.proceed(arrayOf(withoutNavigationInsets(insets, view)))
                }
            }
    }

    @Suppress("DEPRECATION")
    private fun withoutNavigationInsets(source: WindowInsets, view: View): WindowInsets {
        val reservedBottomPx = if (view.context.packageName == "com.android.vending") {
            (88f * view.resources.displayMetrics.density).toInt()
        } else {
            0
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val bottomInset = source.systemWindowInsetBottom
                .takeIf { it > source.stableInsetBottom }
                ?: reservedBottomPx
            return source.replaceSystemWindowInsets(
                source.systemWindowInsetLeft,
                source.systemWindowInsetTop,
                source.systemWindowInsetRight,
                maxOf(bottomInset, reservedBottomPx)
            )
        }
        val imeBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            source.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            source.systemWindowInsetBottom.takeIf { it > source.stableInsetBottom } ?: 0
        }
        val legacyBottomInset = maxOf(imeBottom, reservedBottomPx)
        val builder = WindowInsets.Builder(source)
            .setSystemWindowInsets(
                Insets.of(
                    source.systemWindowInsetLeft,
                    source.systemWindowInsetTop,
                    source.systemWindowInsetRight,
                    legacyBottomInset
                )
            )
            .setStableInsets(
                Insets.of(
                    source.stableInsetLeft,
                    source.stableInsetTop,
                    source.stableInsetRight,
                    reservedBottomPx
                )
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val navInset = if (reservedBottomPx > 0) Insets.of(0, 0, 0, reservedBottomPx) else Insets.NONE
            builder
                .setInsets(WindowInsets.Type.navigationBars(), navInset)
                .setInsetsIgnoringVisibility(WindowInsets.Type.navigationBars(), navInset)
        }
        return builder.build()
    }

    @JvmStatic
    fun activate(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        synchronized(immersiveWindows) {
            immersiveWindows[activity.window] = Unit
        }
        applyImmersiveNavigation(activity)
    }

    @JvmStatic
    fun deactivate(activity: Activity) {
        synchronized(immersiveWindows) {
            immersiveWindows.remove(activity.window)
        }
    }

    private fun isImmersiveWindow(window: Window): Boolean {
        if (synchronized(immersiveWindows) { immersiveWindows.containsKey(window) }) return true
        val context = window.context
        val activity = context as? Activity
            ?: (context as? android.content.ContextWrapper)?.baseContext as? Activity
        val pkg = activity?.packageName ?: context.packageName
        return pkg == "com.whatsapp" || pkg == "com.android.vending" || pkg == "com.google.android.gm"
    }

    private fun isImmersiveContent(view: View): Boolean {
        if (synchronized(immersiveWindows) { immersiveWindows.keys.any { window -> view.rootView === window.decorView } }) return true
        val pkg = view.context.packageName
        return pkg == "com.whatsapp" || pkg == "com.android.vending" || pkg == "com.google.android.gm"
    }

    private fun applyImmersiveNavigation(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val window = activity.window
        if (!isImmersiveWindow(window)) return
        val decor = window.decorView
        clearNavigationBackgrounds(activity)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        enforceEdgeToEdgePrivateFlag(window)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.navigationBarDividerColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val lightTheme = activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        val layoutFlags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        @Suppress("DEPRECATION")
        decor.systemUiVisibility = if (lightTheme) {
            decor.systemUiVisibility or layoutFlags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else {
            (decor.systemUiVisibility or layoutFlags) and
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        }
        WindowCompat.getInsetsController(window, decor).isAppearanceLightNavigationBars = lightTheme
    }

    @JvmStatic
    fun clearNavigationBackgrounds(activity: Activity) {
        val decor = activity.window.decorView
        decor.findViewById<View?>(android.R.id.navigationBarBackground)?.let { background ->
            background.alpha = 0f
            makeBackgroundTransparent(background)
        }
        hostNavigationBackgroundNames.forEach { name ->
            val id = activity.resources.getIdentifier(name, "id", activity.packageName)
            if (id != 0) {
                decor.findViewById<View?>(id)?.let(::makeBackgroundTransparent)
            }
            val sysId = activity.resources.getIdentifier(name, "id", "android")
            if (sysId != 0) {
                decor.findViewById<View?>(sysId)?.let(::makeBackgroundTransparent)
            }
        }
        (decor as? ViewGroup)?.let { group ->
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                val idName: String? = if (child.id != View.NO_ID) {
                    runCatching { child.resources.getResourceEntryName(child.id) }.getOrNull()
                } else null
                val className = child.javaClass.simpleName
                if (idName?.contains("navigation", ignoreCase = true) == true ||
                    className.contains("NavigationBar", ignoreCase = true)
                ) {
                    child.alpha = 0f
                    makeBackgroundTransparent(child)
                }
            }
        }
    }

    private fun makeBackgroundTransparent(view: View) {
        val background = view.background
        if (background !is ColorDrawable || background.color != Color.TRANSPARENT) {
            view.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun enforceEdgeToEdgePrivateFlag(window: Window) {
        if (Build.VERSION.SDK_INT < 35) return
        runCatching {
            val layoutParamsClass = WindowManager.LayoutParams::class.java
            val flag = layoutParamsClass
                .getDeclaredField("PRIVATE_FLAG_EDGE_TO_EDGE_ENFORCED")
                .apply { isAccessible = true }
                .getInt(null)
            val privateFlagsField = layoutParamsClass
                .getDeclaredField("privateFlags")
                .apply { isAccessible = true }
            val attributes = window.attributes
            val currentFlags = privateFlagsField.getInt(attributes)
            if (currentFlags and flag == 0) {
                privateFlagsField.setInt(attributes, currentFlags or flag)
                window.attributes = attributes
            }
        }
    }
}
