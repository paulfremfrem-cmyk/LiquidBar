package btm.m.liquidglass.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.FileOutputStream
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors

internal object WhatsAppNavigation {
    const val PACKAGE = "com.whatsapp"
    const val ACTIVITY = "com.whatsapp.home.ui.HomeActivity"
    private val iconCache = IdentityHashMap<View, ImageBitmap>()
    private val bootstrapContainers = WeakHashMap<Context, FrameLayout>()
    private val cacheExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cachedLabels: List<String>? = null
    @Volatile
    private var cachedIcons: List<ImageBitmap?>? = null
    @Volatile
    private var diskCacheLoaded = false
    @Volatile
    private var lastSavedSignature: String? = null

    data class Item(
        val view: View,
        val clickTarget: View,
        val label: String,
        val icon: ImageBitmap?,
        val badge: Boolean
    )
    data class Bar(val view: ViewGroup, val items: List<Item>, val selectedIndex: Int, val isBootstrap: Boolean = false)

    private fun defaultLabels(): List<String> {
        val isFrench = Locale.getDefault().language.startsWith("fr", ignoreCase = true)
        return if (isFrench) {
            listOf("Discussions", "Actus", "Communautés", "Appels")
        } else {
            listOf("Chats", "Updates", "Communities", "Calls")
        }
    }

    private fun ensureDiskCacheLoaded(context: Context) {
        if (diskCacheLoaded) return
        synchronized(this) {
            if (diskCacheLoaded) return
            runCatching {
                val dir = File(context.filesDir, "liquidbar_wa_tabs")
                val labelsFile = File(dir, "labels.txt")
                if (labelsFile.exists()) {
                    val lines = labelsFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
                    if (lines.size in 3..6) {
                        cachedLabels = lines
                        val icons = lines.indices.map { idx ->
                            val iconFile = File(dir, "icon_$idx.png")
                            if (iconFile.exists()) {
                                BitmapFactory.decodeFile(iconFile.absolutePath)?.asImageBitmap()
                            } else null
                        }
                        if (icons.any { it != null }) {
                            cachedIcons = icons
                        }
                    }
                }
            }
            diskCacheLoaded = true
        }
    }

    private fun saveDiskCacheAsync(context: Context, labels: List<String>, bitmaps: List<Bitmap?>) {
        val sig = labels.joinToString("|") + ":" + bitmaps.count { it != null }
        if (sig == lastSavedSignature || bitmaps.any { it == null }) return
        lastSavedSignature = sig
        val appCtx = context.applicationContext ?: context
        val copies = bitmaps.map { bmp ->
            runCatching { bmp?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
        cacheExecutor.execute {
            runCatching {
                val dir = File(appCtx.filesDir, "liquidbar_wa_tabs")
                if (!dir.exists()) dir.mkdirs()
                File(dir, "labels.txt").writeText(labels.joinToString("\n"))
                copies.forEachIndexed { idx, bmp ->
                    if (bmp != null) {
                        FileOutputStream(File(dir, "icon_$idx.png")).use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        bmp.recycle()
                    }
                }
            }
        }
    }

    private val fallbackIcons = arrayOfNulls<ImageBitmap>(4)

    private fun fallbackIcon(index: Int): ImageBitmap {
        fallbackIcons.getOrNull(index)?.let { return it }
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        when (index) {
            0 -> { // Chat bubble
                val rect = RectF(16f, 18f, 80f, 68f)
                canvas.drawRoundRect(rect, 18f, 18f, paint)
                val tail = Path().apply {
                    moveTo(28f, 68f)
                    lineTo(20f, 82f)
                    lineTo(42f, 68f)
                }
                canvas.drawPath(tail, paint)
            }
            1 -> { // Updates status ring
                canvas.drawArc(RectF(18f, 18f, 78f, 78f), -75f, 150f, false, paint)
                canvas.drawArc(RectF(18f, 18f, 78f, 78f), 105f, 100f, false, paint)
                canvas.drawArc(RectF(18f, 18f, 78f, 78f), 225f, 60f, false, paint)
                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(48f, 48f, 14f, fillPaint)
            }
            2 -> { // Communities people
                canvas.drawCircle(48f, 34f, 12f, paint)
                canvas.drawArc(RectF(26f, 52f, 70f, 82f), 190f, 160f, false, paint)
                canvas.drawCircle(24f, 40f, 9f, paint)
                canvas.drawCircle(72f, 40f, 9f, paint)
            }
            else -> { // Calls handset
                val p = Path().apply {
                    moveTo(30f, 22f)
                    quadTo(20f, 24f, 20f, 38f)
                    quadTo(22f, 74f, 58f, 76f)
                    quadTo(72f, 76f, 74f, 66f)
                    lineTo(64f, 56f)
                    lineTo(54f, 62f)
                    quadTo(38f, 58f, 34f, 42f)
                    lineTo(40f, 32f)
                    close()
                }
                canvas.drawPath(p, paint)
            }
        }
        return bmp.asImageBitmap().also { if (index in fallbackIcons.indices) fallbackIcons[index] = it }
    }

    private fun concealNativeBottomChrome(content: ViewGroup, bar: View?) {
        bar?.let { v ->
            v.alpha = 0f
            v.background = null
            if (v is ViewGroup) v.setWillNotDraw(true)
            val parent = v.parent as? View
            parent?.alpha = 0f
            parent?.background = null
            if (parent is ViewGroup) parent.setWillNotDraw(true)
            (parent?.parent as? View)?.let { container ->
                if (container.id != View.NO_ID &&
                    runCatching { container.resources.getResourceEntryName(container.id) }.getOrNull() == "bottom_nav_container"
                ) {
                    container.alpha = 0f
                    container.background = null
                    if (container is ViewGroup) container.setWillNotDraw(true)
                }
            }
        }
        val containerId = content.resources.getIdentifier("bottom_nav_container", "id", PACKAGE)
        if (containerId != 0) {
            content.findViewById<View>(containerId)?.let { c ->
                c.alpha = 0f
                c.background = null
                if (c is ViewGroup) c.setWillNotDraw(true)
            }
        }
    }

    private fun buildBootstrapBar(content: ViewGroup): Bar {
        ensureDiskCacheLoaded(content.context)
        val labels = cachedLabels ?: defaultLabels()
        val icons = cachedIcons
        val dummyContainer = synchronized(bootstrapContainers) {
            bootstrapContainers.getOrPut(content.context) { FrameLayout(content.context) }
        }
        val items = labels.mapIndexed { index, label ->
            val icon = icons?.getOrNull(index) ?: fallbackIcon(index)
            Item(
                view = dummyContainer,
                clickTarget = dummyContainer,
                label = label,
                icon = icon,
                badge = false
            )
        }
        return Bar(dummyContainer, items, 0, isBootstrap = true)
    }

    fun detect(content: ViewGroup, allowBootstrap: Boolean = true): Bar? {
        ensureDiskCacheLoaded(content.context)
        val navId = content.resources.getIdentifier("bottom_nav", "id", PACKAGE)
        val bar = (if (navId != 0) content.findViewById<ViewGroup>(navId) else null)
            ?: descendants(content).filterIsInstance<ViewGroup>()
                .firstOrNull { v ->
                    val name = v.javaClass.name
                    val resName = if (v.id != View.NO_ID) {
                        runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
                    } else null
                    name.contains("WDSBottomBar") || name.contains("BottomNavigationView") ||
                        resName == "bottom_nav" || resName == "bottom_navigation"
                }

        // Immediately conceal the original bar and its container so it never flashes on screen
        concealNativeBottomChrome(content, bar)

        if (bar == null) {
            return if (allowBootstrap) buildBootstrapBar(content) else null
        }

        val row = (0 until bar.childCount).mapNotNull { bar.getChildAt(it) as? ViewGroup }
            .firstOrNull { it.childCount in 3..6 && (0 until it.childCount).all { i -> it.getChildAt(i) is ViewGroup } }
            ?: descendants(bar).filterIsInstance<ViewGroup>()
                .firstOrNull { it.childCount in 3..6 && (0 until it.childCount).all { i -> it.getChildAt(i) is ViewGroup } }

        if (row == null) {
            return if (allowBootstrap) buildBootstrapBar(content) else null
        }

        val rawBitmapsForDisk = ArrayList<Bitmap?>(row.childCount)
        val defaultLbls = cachedLabels ?: defaultLabels()

        val items = (0 until row.childCount).mapNotNull { i ->
            val tab = row.getChildAt(i) as ViewGroup
            val label = descendants(tab).filterIsInstance<TextView>()
                .firstOrNull { it.text?.isNotBlank() == true }?.text?.toString()?.trim()
                ?: tab.contentDescription?.toString()?.trim()
                ?: defaultLbls.getOrElse(i) { "Calls" }
            val clickTarget = if (tab.hasOnClickListeners()) tab else descendants(tab).firstOrNull { it.hasOnClickListeners() } ?: tab

            val drawable = descendants(tab).filterIsInstance<ImageView>()
                .firstOrNull { it.drawable != null }?.drawable
            val rawBmp = drawable?.let(::drawableToRawBitmap)
            rawBitmapsForDisk.add(rawBmp)

            val icon = iconCache[tab]
                ?: rawBmp?.asImageBitmap()?.also { iconCache[tab] = it }
                ?: cachedIcons?.getOrNull(i)
                ?: fallbackIcon(i)

            Item(tab, clickTarget, label, icon, hasBadge(tab))
        }

        if (items.size != row.childCount || items.isEmpty()) {
            return if (allowBootstrap) buildBootstrapBar(content) else null
        }

        val liveLabels = items.map { it.label }
        cachedLabels = liveLabels
        if (rawBitmapsForDisk.size == items.size && rawBitmapsForDisk.all { it != null }) {
            cachedIcons = items.map { it.icon }
            saveDiskCacheAsync(content.context, liveLabels, rawBitmapsForDisk)
        }

        val selected = items.indexOfFirst {
            it.view.isSelected || it.clickTarget.isSelected || descendants(it.view).any { v -> v.isSelected }
        }.takeIf { it in items.indices } ?: 0

        return Bar(bar, items, selected, isBootstrap = false)
    }

    private fun drawableToRawBitmap(drawable: Drawable): Bitmap? = runCatching {
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return drawable.bitmap
        }
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 96
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 96
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        bitmap
    }.getOrNull()

    private fun hasBadge(view: View): Boolean = descendants(view).any { child ->
        child.isShown && (child.javaClass.name.contains("Badge", true) ||
            (child is TextView && child.text?.toString()?.trim()?.matches(Regex("(?:[1-9]\\d?|99\\+)")) == true))
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                yieldAll(descendants(root.getChildAt(i)))
            }
        }
    }
}
