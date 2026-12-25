package com.retrsoft.bilisponsorskip

import android.app.Activity
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.net.URI
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.min

internal data class ThumbnailVideoRef(val bvid: String, val cid: String? = null)

/**
 * Whole-video recommendation cards expose a URI such as
 * bilibili://video/117456702087067?cid=42824632769. Bilibili internally addresses UGC by aid;
 * convert it back to the canonical BVID used by the batch videoLabels endpoint.
 */
internal fun parseThumbnailVideoUri(uri: String?): ThumbnailVideoRef? {
    if (uri.isNullOrBlank()) return null
    val parsed = runCatching { URI(uri.trim()) }.getOrNull() ?: return null
    val id = parsed.path?.trim('/')?.split('/')?.firstOrNull { it.isNotBlank() } ?: return null
    val bvid = when {
        id.startsWith("BV") -> id
        else -> id.toLongOrNull()?.takeIf { it > 0L }?.let(BvId::fromAid)
    } ?: return null
    val cid = parsed.rawQuery?.split('&')?.mapNotNull { part ->
        part.substringBefore('=').takeIf { it == "cid" }?.let { part.substringAfter('=', "") }
    }?.firstOrNull { it.isNotBlank() }
    return ThumbnailVideoRef(bvid, cid)
}

/**
 * Follows upstream thumbnail observation: only cards currently visible in a RecyclerView may
 * resolve an ID, request a label, or receive a badge. Results (including negative results) stay
 * cached in memory while the card is reused; a rebound card is evaluated again.
 */
internal class FeedThumbnailInjector(
    private val application: android.app.Application,
    private val settings: SettingsRepository,
    private val labels: VideoLabelRepository,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val recyclerViews = IdentityHashMap<ViewGroup, Unit>()
    private val badges = WeakHashMap<View, BadgeState>()
    private val labelByBvid = HashMap<String, String?>()
    private val pendingBvids = LinkedHashSet<String>()
    private val inFlightBvids = HashSet<String>()
    private val retryAfter = HashMap<String, Long>()
    private var resumed = WeakReference<Activity>(null)
    private var decor = WeakReference<View>(null)
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var scrollChangedListener: ViewTreeObserver.OnScrollChangedListener? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var scanScheduled = false
    private var flushScheduled = false
    private var cacheIdentity: String? = null

    private val scanRunnable = Runnable {
        scanScheduled = false
        runCatching { scanVisible() }.onFailure { Log.e("thumbnail scan failed", it) }
    }
    private val periodicScan = object : Runnable {
        override fun run() {
            if (resumed.get() == null) return
            runCatching { scanVisible() }.onFailure { Log.e("thumbnail periodic scan failed", it) }
            handler.postDelayed(this, SCAN_INTERVAL_MS)
        }
    }
    private val flushRunnable = Runnable {
        flushScheduled = false
        flushLabelRequests()
    }

    fun onActivityResumed(activity: Activity) {
        if (resumed.get() !== activity) detachRoot(resumed.get())
        resumed = WeakReference(activity)
        attachRoot(activity)
        handler.removeCallbacks(periodicScan)
        handler.postDelayed(periodicScan, SCAN_INTERVAL_MS)
        scheduleScan(0)
    }

    fun onActivityPaused(activity: Activity) {
        if (resumed.get() !== activity) return
        detachRoot(activity)
        resumed = WeakReference(null)
        handler.removeCallbacks(periodicScan)
        handler.removeCallbacks(scanRunnable)
        handler.removeCallbacks(flushRunnable)
        scanScheduled = false
        flushScheduled = false
        pendingBvids.clear()
        clearAllBadges()
    }

    /** Cache-management broadcast path: forget this process's view of labels and redraw on demand. */
    fun clearCachedLabels() {
        handler.post {
            labelByBvid.clear()
            pendingBvids.clear()
            retryAfter.clear()
            clearAllBadges()
            scheduleScan(0)
        }
    }

    private fun attachRoot(activity: Activity) {
        val root = activity.window?.decorView ?: return
        decor = WeakReference(root)
        val observer = root.viewTreeObserver
        val layout = ViewTreeObserver.OnGlobalLayoutListener { scheduleScan() }
        val scroll = ViewTreeObserver.OnScrollChangedListener { scheduleScan() }
        val preDraw = ViewTreeObserver.OnPreDrawListener {
            runCatching { validateBadges() }.onFailure { Log.e("thumbnail pre-draw validation failed", it) }
            true
        }
        globalLayoutListener = layout
        scrollChangedListener = scroll
        preDrawListener = preDraw
        observer.addOnGlobalLayoutListener(layout)
        observer.addOnScrollChangedListener(scroll)
        observer.addOnPreDrawListener(preDraw)
    }

    private fun detachRoot(activity: Activity?) {
        recyclerViews.clear()
        val root = decor.get()
        val observer = root?.viewTreeObserver
        if (observer?.isAlive == true) {
            globalLayoutListener?.let { observer.removeOnGlobalLayoutListener(it) }
            scrollChangedListener?.let { observer.removeOnScrollChangedListener(it) }
            preDrawListener?.let { observer.removeOnPreDrawListener(it) }
        }
        globalLayoutListener = null
        scrollChangedListener = null
        preDrawListener = null
        decor = WeakReference(null)
    }

    private fun scheduleScan(delayMs: Long = SCAN_DEBOUNCE_MS) {
        if (resumed.get() == null || scanScheduled) return
        scanScheduled = true
        handler.postDelayed(scanRunnable, delayMs)
    }

    private fun scanVisible() {
        val activity = resumed.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val root = decor.get() ?: return
        val preferences = settings.refresh()
        if (!preferences.enabled || !preferences.thumbnailLabels) {
            clearAllBadges()
            return
        }
        val identity = "${preferences.serverUrl}|${preferences.cacheEpoch}|${preferences.cacheEnabled}"
        if (cacheIdentity != identity) {
            cacheIdentity = identity
            labelByBvid.clear()
            pendingBvids.clear()
            retryAfter.clear()
            clearAllBadges()
        }
        refreshTargets(root)
        val now = System.currentTimeMillis()
        for (recycler in recyclerViews.keys.toList()) {
            if (!recycler.isAttachedToWindow) continue
            for (childIndex in 0 until recycler.childCount) {
                val child = recycler.getChildAt(childIndex) ?: continue
                val bounds = Rect()
                val visible = child.isShown && child.width > 0 && child.height > 0 &&
                    child.getGlobalVisibleRect(bounds) && bounds.width() > 0 && bounds.height() > 0
                if (!visible) continue
                val cover = findCover(child)
                if (cover == null) continue
                val position = (recycler.callOrNull("getChildAdapterPosition", child) as? Number)?.toInt() ?: -1
                if (position < 0) {
                    clearBadge(cover)
                    continue
                }
                val bvid = resolveBvid(recycler, child, position)
                if (bvid == null) {
                    clearBadge(cover)
                    continue
                }
                if (!labelByBvid.containsKey(bvid)) {
                    clearBadge(cover)
                    val retryAt = retryAfter[bvid] ?: 0L
                    if (now >= retryAt && bvid !in inFlightBvids && bvid !in pendingBvids) {
                        pendingBvids += bvid
                        scheduleFlush()
                    }
                    continue
                }
                val category = labelByBvid[bvid]
                if (category == null) clearBadge(cover) else applyBadge(cover, bvid, category)
            }
        }
    }

    private fun refreshTargets(root: View) {
        val present = HashSet<ViewGroup>()
        forEachView(root) { view ->
            if (view is ViewGroup && isHostRecyclerView(view) && view.isAttachedToWindow) present += view
        }
        recyclerViews.keys.toList().filter { it !in present }.forEach { recyclerViews.remove(it) }
        for (recycler in present) {
            if (!recyclerViews.containsKey(recycler)) {
                recyclerViews[recycler] = Unit
                Log.d("thumbnail list observed: ${recycler.javaClass.name} childCount=${recycler.childCount}")
            }
        }
    }

    /**
     * Runs immediately before every frame. A scrolled View keeps its own overlay (so movement is
     * smooth), but if RecyclerView recycled it for another item, the old badge is removed before
     * that frame can paint it. This replaces fragile host RecyclerView listener proxies.
     */
    private fun validateBadges() {
        if (badges.isEmpty()) return
        badges.keys.toList().forEach { cover ->
            val state = badges[cover] ?: return@forEach
            val allocation = findRecyclerAllocation(cover)
            val current = allocation?.let { (recycler, child) ->
                val position = (recycler.callOrNull("getChildAdapterPosition", child) as? Number)?.toInt() ?: -1
                if (position >= 0) resolveBvid(recycler, child, position) else null
            }
            val bounds = Rect()
            val visible = cover.isShown && cover.width > 0 && cover.height > 0 &&
                cover.getGlobalVisibleRect(bounds) && bounds.width() > 0 && bounds.height() > 0
            if (!visible || current != state.bvid) clearBadge(cover)
        }
    }

    private fun findRecyclerAllocation(view: View): Pair<ViewGroup, View>? {
        var child = view
        var parent = view.parent
        while (parent is View) {
            if (parent is ViewGroup && isHostRecyclerView(parent)) return parent to child
            child = parent
            parent = parent.parent
        }
        return null
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        handler.postDelayed(flushRunnable, BATCH_WINDOW_MS)
    }

    private fun flushLabelRequests() {
        if (resumed.get() == null) return
        val batch = pendingBvids.take(SponsorBlockClient.VIDEO_LABEL_BATCH_LIMIT)
        if (batch.isEmpty()) return
        batch.forEach {
            pendingBvids.remove(it)
            inFlightBvids += it
        }
        Log.d("video-label batch requested: count=${batch.size}")
        labels.fetch(batch) { lookup ->
            handler.post {
                inFlightBvids.removeAll(batch.toSet())
                if (settings.current.thumbnailLabels && settings.current.enabled) {
                    lookup.labels.forEach { (bvid, category) -> labelByBvid[bvid] = category }
                    val failedAt = System.currentTimeMillis() + FAILURE_RETRY_MS
                    lookup.failed.forEach { retryAfter[it] = failedAt }
                    Log.d(
                        "video-label batch completed: returned=${lookup.labels.size}; failed=${lookup.failed.size}; " +
                            "labels=${lookup.labels.filterValues { it != null }}",
                    )
                    scheduleScan(0)
                }
                if (pendingBvids.isNotEmpty()) scheduleFlush()
            }
        }
    }

    private fun resolveBvid(recycler: View, child: View, position: Int): String? {
        val adapter = recycler.callOrNull("getAdapter")
        val item = adapterItem(adapter, position)
        val fromItem = modelUri(item)
        parseThumbnailVideoUri(fromItem)?.let { return it.bvid }
        val holder = runCatching { recycler.callOrNull("getChildViewHolder", child) }.getOrNull()
        val data = holder?.let { instance ->
            runCatching {
                instance.javaClass.methods.firstOrNull {
                    it.parameterCount == 0 && it.name in setOf("getData", "getItemData")
                }?.invoke(instance)
            }.getOrNull()
        }
        return parseThumbnailVideoUri(modelUri(data))?.bvid
    }

    private fun adapterItem(adapter: Any?, position: Int): Any? {
        if (adapter == null || position < 0) return null
        val direct = runCatching {
            adapter.javaClass.methods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.name in setOf("getItem", "getItemData")
            }?.invoke(adapter, position)
        }.getOrNull()
        if (direct != null) return direct
        return runCatching {
            val field = adapter.javaClass.declaredFields.firstOrNull {
                it.name == "c" && List::class.java.isAssignableFrom(it.type)
            } ?: return null
            field.isAccessible = true
            (field.get(adapter) as? List<*>)?.getOrNull(position)
        }.getOrNull()
    }

    private fun modelUri(model: Any?): String? {
        if (model == null) return null
        val viaMethod = runCatching {
            model.javaClass.methods.firstOrNull { it.parameterCount == 0 && it.name == "getUri" }
                ?.invoke(model) as? String
        }.getOrNull()
        if (!viaMethod.isNullOrBlank()) return viaMethod
        return runCatching {
            val field = model.javaClass.declaredFields.firstOrNull { it.name == "g" && it.type == String::class.java }
                ?: return null
            field.isAccessible = true
            field.get(model) as? String
        }.getOrNull()
    }

    private fun findCover(child: View): View? {
        var result: View? = null
        forEachView(child) { view ->
            if (result == null && view.id != View.NO_ID) {
                val name = runCatching {
                    view.resources.getResourceEntryName(view.id)
                }.getOrNull()
                if (name == "cover") result = view
            }
        }
        return result
    }

    private fun isHostRecyclerView(view: View): Boolean {
        var type: Class<*>? = view.javaClass
        while (type != null) {
            if (type.name == "androidx.recyclerview.widget.RecyclerView") return true
            type = type.superclass
        }
        return false
    }

    private fun applyBadge(cover: View, bvid: String, category: String) {
        if (cover.width <= 0 || cover.height <= 0) return
        val existing = badges[cover]
        if (existing?.bvid == bvid && existing.category == category) {
            existing.drawable.bindBounds(cover)
            return
        }
        clearBadge(cover)
        val drawable = FullVideoLabelDrawable(cover, category.categoryLabel(), settings.current.categoryColor(category, true))
        drawable.bindBounds(cover)
        badges[cover] = BadgeState(bvid, category, drawable)
        cover.overlay.add(drawable)
        Log.d("thumbnail label applied: $bvid category=$category")
    }

    private fun clearBadge(cover: View) {
        val state = badges.remove(cover) ?: return
        runCatching { cover.overlay.remove(state.drawable) }
        cover.invalidate()
    }

    private fun clearAllBadges() {
        badges.keys.toList().forEach(::clearBadge)
    }

    private data class BadgeState(val bvid: String, val category: String, val drawable: FullVideoLabelDrawable)

    private companion object {
        const val SCAN_DEBOUNCE_MS = 80L
        const val SCAN_INTERVAL_MS = 750L
        const val BATCH_WINDOW_MS = 60L
        const val FAILURE_RETRY_MS = 30_000L
    }
}

/** Small rounded preview-color chip at the cover's top-left, drawn in the cover's own ViewOverlay. */
private class FullVideoLabelDrawable(
    host: View,
    private val label: String,
    private val background: Int,
) : Drawable() {
    private val density = host.resources.displayMetrics.density
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CategoryColors.foreground(background)
        textSize = host.resources.displayMetrics.scaledDensity * 11f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = background
    }
    private val margin = 6f * density
    private val horizontalPadding = 8f * density
    private val height = 22f * density
    private var width = min(
        ceil(labelPaint.measureText(label) + horizontalPadding * 2).toFloat(),
        180f * density,
    )

    init {
        alpha = 235
    }

    fun bindBounds(host: View) {
        val maxWidth = (host.width - margin * 2).coerceAtLeast(height)
        width = min(ceil(labelPaint.measureText(label) + horizontalPadding * 2).toFloat(), min(maxWidth, 180f * density))
        setBounds(
            margin.toInt(),
            margin.toInt(),
            (margin + width).toInt(),
            (margin + height).toInt(),
        )
    }

    override fun draw(canvas: Canvas) {
        val radius = bounds.height() / 2f
        canvas.drawRoundRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), radius, radius, backgroundPaint)
        val baseline = bounds.top + (bounds.height() - labelPaint.descent() - labelPaint.ascent()) / 2f
        val available = bounds.width() - horizontalPadding * 2
        val textWidth = labelPaint.measureText(label)
        if (textWidth <= available) {
            canvas.drawText(label, bounds.left + horizontalPadding, baseline, labelPaint)
        } else {
            val count = labelPaint.breakText(label, true, available, null).coerceAtLeast(1)
            val text = if (count < label.length) label.take((count - 1).coerceAtLeast(1)) + "…" else label
            canvas.drawText(text, bounds.left + horizontalPadding, baseline, labelPaint)
        }
    }

    override fun setAlpha(value: Int) {
        labelPaint.alpha = value
        backgroundPaint.alpha = value
        invalidateSelf()
    }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        labelPaint.colorFilter = colorFilter
        backgroundPaint.colorFilter = colorFilter
        invalidateSelf()
    }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private fun forEachView(root: View, action: (View) -> Unit) {
    action(root)
    if (root is ViewGroup) for (index in 0 until root.childCount) forEachView(root.getChildAt(index), action)
}
