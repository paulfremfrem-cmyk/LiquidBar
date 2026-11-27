package btm.m.liquidglass.hook

import android.app.Activity
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.graphics.ImageBitmap
import btm.m.os4.systemuihook.HookModuleLogger
import btm.m.os4.systemuihook.tr
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor

internal object PlayStoreNavigation {
    const val PACKAGE = "com.android.vending"
    const val ACTIVITY = "com.google.android.finsky.activities.MainActivity"

    data class Item(
        val view: View,
        val clickTarget: View,
        val label: String,
        val icon: ImageBitmap?,
        val selected: Boolean
    )

    data class Bar(val container: ViewGroup, val items: List<Item>, val selectedIndex: Int)

    private var currentItems: List<Any>? = null
    var selectedIndex: Int = 0
        private set
    private var currentOnClick: Any? = null
    private var currentActivity: WeakReference<Activity>? = null
    private var onNavigationChanged: (() -> Unit)? = null
    @Volatile
    private var hooked = false

    fun setNavigationCallback(callback: () -> Unit) {
        onNavigationChanged = callback
    }

    private fun findClass(name: String, loader: ClassLoader): Class<*>? {
        val clean = name.removePrefix("defpackage.")
        return runCatching { Class.forName(clean, false, loader) }.getOrNull()
            ?: runCatching { loader.loadClass(clean) }.getOrNull()
            ?: runCatching { Thread.currentThread().contextClassLoader?.let { Class.forName(clean, false, it) } }.getOrNull()
            ?: runCatching { Thread.currentThread().contextClassLoader?.loadClass(clean) }.getOrNull()
    }

    private data class NavClasses(
        val dataClass: Class<*>,
        val hiddenClass: Class<*>,
        val actionClass: Class<*>,
        val rendererClass: Class<*>? = null
    )

    private fun resolveClasses(loader: ClassLoader, sourceDir: String?): NavClasses? {
        // 1. Fast known version candidates (54.4.x, 54.3.x, 42.0.x)
        val candidates = listOf(
            arrayOf("aorw", "aosc", "aosa", "aqga"),
            arrayOf("aooq", "aoow", "aoou", ""),
            arrayOf("aona", "aong", "aone", "")
        )

        for (candidate in candidates) {
            val d = findClass(candidate[0], loader)
            val h = findClass(candidate[1], loader)
            val a = findClass(candidate[2], loader)
            if (d != null && h != null && a != null) {
                val rc = candidate[3].takeIf { it.isNotEmpty() }?.let { findClass(it, loader) }
                    ?: resolveRendererViaDexKit(loader, sourceDir)
                return NavClasses(d, h, a, rc)
            }
        }

        // 2. Version-proof DexKit string-marker lookup across all future Play Store updates
        val dexKitResolved = resolveViaDexKit(loader, sourceDir)
        if (dexKitResolved != null) return dexKitResolved

        // 3. Pure-Java DEX fallback (top-level obfuscated classes have no package dot in ART)
        return runCatching {
            val pathListField = generateSequence(loader.javaClass as Class<*>?) { it.superclass }
                .mapNotNull { runCatching { it.getDeclaredField("pathList") }.getOrNull() }
                .firstOrNull() ?: return@runCatching null
            pathListField.isAccessible = true
            val pathList = pathListField.get(loader) ?: return@runCatching null
            val dexElementsField = pathList.javaClass.getDeclaredField("dexElements").apply { isAccessible = true }
            val dexElements = dexElementsField.get(pathList) as? Array<*> ?: return@runCatching null

            for (element in dexElements) {
                if (element == null) continue
                val dexFileField = runCatching { element.javaClass.getDeclaredField("dexFile") }.getOrNull() ?: continue
                dexFileField.isAccessible = true
                @Suppress("DEPRECATION")
                val dexFile = dexFileField.get(element) as? dalvik.system.DexFile ?: continue
                @Suppress("DEPRECATION")
                val entries = dexFile.entries()
                val shortNames = ArrayList<String>()
                while (entries.hasMoreElements()) {
                    val className = entries.nextElement()
                    if (!className.contains('.') && className.length in 3..5) {
                        shortNames.add(className)
                    }
                }
                for (className in shortNames) {
                    val clazz = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: continue
                    val constructor = clazz.constructors.firstOrNull { c ->
                        c.parameterTypes.size == 6 &&
                            List::class.java.isAssignableFrom(c.parameterTypes[0]) &&
                            (c.parameterTypes[1] == Int::class.javaPrimitiveType || c.parameterTypes[1] == Integer::class.java) &&
                            (c.parameterTypes[2] == Boolean::class.javaPrimitiveType || c.parameterTypes[2] == java.lang.Boolean::class.java)
                    } ?: continue

                    val visibilityInterface = constructor.parameterTypes[3]
                    val actionClass = constructor.parameterTypes[5]

                    var matchedHidden: Class<*>? = null
                    for (hName in shortNames) {
                        val hClass = runCatching { Class.forName(hName, false, loader) }.getOrNull() ?: continue
                        if (visibilityInterface.isAssignableFrom(hClass) && !hClass.isInterface) {
                            val hasSingleton = runCatching {
                                val f = hClass.getField("a")
                                java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == hClass
                            }.getOrDefault(false)
                            if (hasSingleton) {
                                matchedHidden = hClass
                                break
                            }
                        }
                    }

                    if (matchedHidden != null) {
                        return@runCatching NavClasses(clazz, matchedHidden, actionClass, null)
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun resolveApkPath(loader: ClassLoader, sourceDir: String?): String? {
        if (!sourceDir.isNullOrEmpty()) return sourceDir
        return runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? android.app.Application
            app?.applicationInfo?.sourceDir
        }.getOrNull() ?: runCatching {
            val pathListField = generateSequence(loader.javaClass as Class<*>?) { it.superclass }
                .mapNotNull { runCatching { it.getDeclaredField("pathList") }.getOrNull() }
                .firstOrNull()?.apply { isAccessible = true }
            val pathList = pathListField?.get(loader)?.toString().orEmpty()
            Regex("""(/data/app/[^"]+/base\.apk|/product/priv-app/[^"]+\.apk|/system/[^"]+\.apk)""")
                .find(pathList)?.value
        }.getOrNull()
    }

    private fun resolveViaDexKit(loader: ClassLoader, sourceDir: String?): NavClasses? = runCatching {
        val apkPath = resolveApkPath(loader, sourceDir) ?: return@runCatching null
        runCatching { System.loadLibrary("dexkit") }
        DexKitBridge.create(apkPath).use { bridge ->
            val dataMethod = bridge.findMethod(
                FindMethod.create().matcher(
                    MethodMatcher.create()
                        .name("toString")
                        .addUsingString("PersistentNavDataUiContent(", StringMatchType.Contains)
                )
            ).firstOrNull() ?: return@use null
            val dataClass = findClass(dataMethod.className, loader) ?: return@use null
            val ctor = dataClass.constructors.firstOrNull { it.parameterCount == 6 } ?: return@use null
            val visibilityInterface = ctor.parameterTypes[3]
            val actionClass = ctor.parameterTypes[5]

            val hiddenClass = bridge.findMethod(
                FindMethod.create().matcher(
                    MethodMatcher.create()
                        .name("toString")
                        .addUsingString("NavHidden", StringMatchType.Equals)
                )
            ).mapNotNull { findClass(it.className, loader) }
                .firstOrNull { !it.isInterface && visibilityInterface.isAssignableFrom(it) }
                ?: return@use null

            val rendererClass = bridge.findMethod(
                FindMethod.create().matcher(
                    MethodMatcher.create()
                        .addUsingString("Unsupported persistent nav id ", StringMatchType.Contains)
                )
            ).firstOrNull()?.let { findClass(it.className, loader) }

            NavClasses(dataClass, hiddenClass, actionClass, rendererClass)
        }
    }.getOrNull()

    private fun resolveRendererViaDexKit(loader: ClassLoader, sourceDir: String?): Class<*>? = runCatching {
        val apkPath = resolveApkPath(loader, sourceDir) ?: return@runCatching null
        runCatching { System.loadLibrary("dexkit") }
        DexKitBridge.create(apkPath).use { bridge ->
            bridge.findMethod(
                FindMethod.create().matcher(
                    MethodMatcher.create()
                        .addUsingString("Unsupported persistent nav id ", StringMatchType.Contains)
                )
            ).firstOrNull()?.let { findClass(it.className, loader) }
        }
    }.getOrNull()

    fun install(module: XposedModule, loader: ClassLoader, sourceDir: String? = null) {
        if (hooked) return
        synchronized(this) {
            if (hooked) return
            try {
                val resolved = resolveClasses(loader, sourceDir)
                if (resolved == null) {
                    HookModuleLogger.log(module, Log.WARN, "PlayStoreNavigation", "Could not resolve PlayStore nav classes yet")
                    return
                }
                val navHidden = resolved.hiddenClass.getField("a").get(null)
                val dataConstructor = (resolved.dataClass.constructors.firstOrNull { it.parameterCount == 6 }
                    ?: resolved.dataClass.constructors.first()) as Constructor<*>

                module.hook(dataConstructor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        runCatching {
                            val items = chain.getArg(0) as? List<*>
                            val selected = chain.getArg(1) as? Int ?: 0
                            val action = chain.getArg(5)
                            val onClick = action?.let {
                                resolved.actionClass.declaredFields.firstOrNull()?.apply { isAccessible = true }?.get(it)
                            }

                            if (!items.isNullOrEmpty()) {
                                currentItems = items.filterNotNull()
                                selectedIndex = selected
                                if (onClick != null) currentOnClick = onClick
                                currentActivity?.get()?.window?.decorView?.post {
                                    onNavigationChanged?.invoke()
                                }
                            }
                        }
                        // Keep the original visibility (NavShown) so Play Store's Scaffold preserves
                        // its 64dp bottom contentPadding for end-of-page scrolling, while passing an
                        // empty items list so no native icons/labels are composed.
                        chain.proceed(arrayOf(
                            emptyList<Any>(),
                            0,
                            false,
                            chain.getArg(3),
                            chain.getArg(4),
                            chain.getArg(5)
                        ))
                    }

                // Force Play Store's PersistentNav Surface/NavigationBar containerColor to
                // Color.Transparent (0L) so the 64dp bottomBar spacer is 100% invisible.
                resolved.rendererClass?.declaredMethods?.filter { m ->
                    java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                        m.returnType == Long::class.javaPrimitiveType &&
                        m.parameterCount == 1 &&
                        m.parameterTypes[0].isInterface
                }?.forEach { colorMethod ->
                    runCatching {
                        colorMethod.isAccessible = true
                        module.hook(colorMethod)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept { 0L }
                    }
                }

                hooked = true
                HookModuleLogger.log(
                    module,
                    Log.INFO,
                    "PlayStoreNavigation",
                    "PlayStore NavHidden hook installed (${resolved.dataClass.name} / ${resolved.hiddenClass.name} / rc=${resolved.rendererClass?.name})"
                )
            } catch (t: Throwable) {
                HookModuleLogger.log(module, Log.ERROR, "PlayStoreNavigation", "Failed to hook PlayStore navigation", t)
            }
        }
    }

    fun bindActivity(activity: Activity) {
        currentActivity = WeakReference(activity)
    }

    fun click(index: Int): Boolean {
        val items = currentItems
        val item = items?.getOrNull(index)
        val onClick = currentOnClick
        if (item == null || onClick == null) return false
        val activity = currentActivity?.get()
        val run = Runnable {
            runCatching {
                val method = onClick.javaClass.methods.firstOrNull {
                    it.name == "invoke" && it.parameterCount == 1
                } ?: onClick.javaClass.methods.firstOrNull {
                    it.parameterCount == 1 && it.name != "equals"
                }
                method?.invoke(onClick, index)
                selectedIndex = index
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            run.run()
        } else {
            activity?.runOnUiThread(run) ?: android.os.Handler(android.os.Looper.getMainLooper()).post(run)
        }
        return true
    }

    fun detect(content: ViewGroup): Bar {
        val labels = listOf(
            tr("Jeux", "Games"),
            tr("Applications", "Apps"),
            tr("Recherche", "Search"),
            tr("Livres", "Books"),
            tr("Vous", "You")
        )

        val rawItems = currentItems
        val count = rawItems?.size?.coerceIn(3, 5) ?: 5
        val selected = selectedIndex.coerceIn(0, count - 1)

        val items = (0 until count).map { index ->
            val label = rawItems?.getOrNull(index)?.let { raw ->
                runCatching {
                    raw.javaClass.declaredFields.firstOrNull { it.type == String::class.java }
                        ?.apply { isAccessible = true }?.get(raw) as? String
                }.getOrNull()
            } ?: labels.getOrElse(index) { "Tab $index" }

            Item(
                view = content,
                clickTarget = content,
                label = label,
                icon = null,
                selected = index == selected
            )
        }

        return Bar(content, items, selected)
    }
}
