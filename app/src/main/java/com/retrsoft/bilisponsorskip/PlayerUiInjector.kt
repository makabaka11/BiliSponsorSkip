package com.retrsoft.bilisponsorskip

import android.app.Activity
import android.app.Application
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.Editable
import android.text.TextWatcher
import android.text.style.ReplacementSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.SeekBar
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.max

internal class PlayerUiInjector(
    private val application: Application,
    private val controller: SkipController,
) {
    private data class TitleState(
        val originalDrawablePadding: Int,
        val drawable: TitleLabelDrawable?,
        val inlineSpan: TitleLabelSpan?,
        val video: SkipController.VideoKey,
        val label: String,
        val color: Int,
        val textWatcher: TextWatcher,
        val attachListener: View.OnAttachStateChangeListener,
    )

    private data class MarkerState(
        val drawable: SegmentMarkerDrawable,
        val layoutListener: View.OnLayoutChangeListener,
        val attachListener: View.OnAttachStateChangeListener,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val titleStates = WeakHashMap<TextView, TitleState>()
    private val markerStates = WeakHashMap<View, MarkerState>()
    private val loggedProgressClasses = mutableSetOf<String>()
    private val reportedStoryBindings = mutableSetOf<String>()

    private var cachedTitleVideo: SkipController.VideoKey? = null
    private var cachedVideoTitle: String? = null
    private var observedDecor: WeakReference<View>? = null
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var immediateRenderScheduled = false
    private var suppressExpandableTitleHook = false
    private var hostTitleUpdateDepth = 0

    @Volatile
    private var resumedActivity: WeakReference<Activity>? = null

    fun start() {
        installExpandableTitleHook()
        controller.addUiStateListener(::requestImmediateRender)
        Log.d("player UI injector started")
    }

    private val immediateRenderRunnable = Runnable {
        immediateRenderScheduled = false
        renderSafely()
    }

    private fun renderSafely() {
        runCatching { render() }.onFailure { Log.e("failed to render player UI markers", it) }
    }

    private fun requestImmediateRender() {
        if (immediateRenderScheduled) return
        immediateRenderScheduled = true
        mainHandler.post(immediateRenderRunnable)
    }

    private fun installExpandableTitleHook() {
        val titleClass = runCatching {
            application.classLoader.loadClass(EXPANDABLE_TITLE_CLASS)
        }.onFailure { Log.e("failed to resolve expandable video title", it) }.getOrNull()
        if (titleClass == null) {
            HookHealthRuntime.report(
                HookHealthItem.TITLE_TEXT_HOOK,
                false,
                "未找到可展开标题类 $EXPANDABLE_TITLE_CLASS",
            )
            return
        }
        XposedBridge.hookAllMethods(titleClass, "setText", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (suppressExpandableTitleHook || param.args.size < 2) return
                val title = param.thisObject as? TextView ?: return
                if (!isDetailTitleStructure(title)) return
                val text = param.args[0] as? CharSequence ?: return
                // The host may be rebinding this view to another video. Only render() may
                // decorate, so every span has tracked ownership and can be removed on exit.
                param.args[0] = stripInlineTitleLabels(text)
                hostTitleUpdateDepth++
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (suppressExpandableTitleHook || hostTitleUpdateDepth <= 0) return
                hostTitleUpdateDepth--
                if (hostTitleUpdateDepth != 0) return
                val title = param.thisObject as? TextView ?: return
                // Reattach the owned badge in the same call stack as the host's setText. Posting
                // to the next frame leaves one undecorated frame visible on expand/collapse.
                if (!reapplyInlineTitleNow(title)) requestImmediateRender()
            }
        })
        HookHealthRuntime.report(
            HookHealthItem.TITLE_TEXT_HOOK,
            true,
            "$EXPANDABLE_TITLE_CLASS.setText",
        )
        Log.d("expandable title text hook installed")
    }

    private fun render() {
        val activity = resumedActivity?.get()
        val snapshot = controller.uiSnapshot()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            clearTitleLabels()
            clearProgressMarkers()
            return
        }

        if (snapshot.video == null || snapshot.segments.isEmpty()) {
            clearTitleLabels()
            clearProgressMarkers()
            return
        }

        if (snapshot.showTitleLabel) renderTitleLabel(activity, snapshot) else clearTitleLabels()
        if (snapshot.showProgressMarkers && snapshot.durationMs > 0) {
            renderProgressMarkers(activity, snapshot)
        } else {
            clearProgressMarkers()
        }
    }

    private fun renderTitleLabel(activity: Activity, snapshot: SkipController.UiSnapshot) {
        val video = snapshot.video ?: return
        // Title badges describe promotion and whole-video labels, rather than every segment type.
        // Keep sponsor first regardless of the segments' chronological order; exclusive access is
        // the upstream full-video-only category and appears as a title tag without becoming an interval.
        val categories = listOf("sponsor", "selfpromo", "exclusive_access").filter { category ->
            snapshot.segments.any { it.category == category }
        }
        if (categories.isEmpty()) {
            clearTitleLabels()
            return
        }
        if (cachedTitleVideo != video) {
            cachedTitleVideo = video
            cachedVideoTitle = null
        }
        val titleId = activity.resources.getIdentifier(TITLE_ID_NAME, "id", activity.packageName)
        val decor = activity.window?.decorView ?: return

        val detailTitles = if (titleId == 0) {
            emptyList()
        } else {
            findViewsById(decor, titleId).filterIsInstance<TextView>().filter(::isVideoTitle)
        }
        detailTitles.firstOrNull()?.text?.toString()?.normalizedTitle()?.takeIf(String::isNotBlank)?.let {
            cachedVideoTitle = it
        }

        val expectedTitle = cachedVideoTitle
        val allTextViews = findAllViews(decor).filterIsInstance<TextView>()
        val playerTitles = allTextViews.filter(::isKnownPlayerTitle).toSet()
        if (expectedTitle.isNullOrBlank() && detailTitles.isEmpty() && playerTitles.isEmpty()) {
            clearTitleLabels()
            return
        }

        val titleTargets = allTextViews
            .filter {
                it.isAttachedToWindow && it.text.isNotBlank() &&
                    (it.isShown || it in playerTitles)
            }
            .filter { view ->
                view in detailTitles ||
                    view in playerTitles ||
                    (!expectedTitle.isNullOrBlank() && view.text.toString().normalizedTitle() == expectedTitle) ||
                    (!expectedTitle.isNullOrBlank() &&
                        view.contentDescription?.toString()?.normalizedTitle() == expectedTitle)
            }
            .filter { view ->
                if (view.javaClass.name !in STORY_TITLE_CLASSES) return@filter true
                val bound = resolveStoryTitleIdentity(
                    view,
                    requireActive = view.javaClass.name == STORY_TITLE_CLASS,
                ) { detail ->
                    val diagnostic = "${view.javaClass.name}: $detail"
                    if (reportedStoryBindings.add(diagnostic)) {
                        Log.d("story title binding unsupported or ambiguous: $diagnostic")
                    }
                }
                bound?.bvid == video.bvid && bound.cid == video.cid
            }
            .toSet()
        if (titleTargets.isEmpty()) {
            clearTitleLabels()
            return
        }

        restoreTitleLabelsExcept(titleTargets)
        val label = categories.first().categoryLabel() + if (categories.size > 1) " +${categories.size - 1}" else ""
        titleTargets.forEach { title ->
            decorateTitle(
                title,
                video,
                label,
                categories.first(),
                title in detailTitles,
                title in playerTitles,
                activity,
            )
        }
    }

    private fun decorateTitle(
        title: TextView,
        video: SkipController.VideoKey,
        label: String,
        category: String,
        isDetailTitle: Boolean,
        isKnownPlayerTitle: Boolean,
        activity: Activity,
    ) {
        val existingState = titleStates[title]
        val color = categoryColor(category, preview = true)
        val useInlineSpan = isDetailTitle && !isKnownPlayerTitle
        if (
            existingState?.video == video &&
            existingState?.label == label &&
            existingState.color == color &&
            isTitleStateApplied(title, existingState)
        ) return

        restoreTitle(title)
        if (useInlineSpan) {
            applyInlineTitleLabel(title, video, label, category)
        } else {
            applyCompoundTitleLabel(title, video, label, category)
        }
        val orientation = if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            "landscape-player"
        } else {
            "portrait-player"
        }
        Log.d(
            "title label attached: $label; " +
                "location=${if (isDetailTitle && !isKnownPlayerTitle) "detail" else orientation}; " +
                "id=${title.resourceEntryName() ?: "none"}; view=${title.javaClass.name}",
        )
    }

    private fun isTitleStateApplied(title: TextView, state: TitleState): Boolean {
        state.inlineSpan?.let { expected ->
            val text = title.text as? Spanned ?: return false
            return text.getSpans(0, text.length, TitleLabelSpan::class.java).any { it === expected }
        }
        return state.drawable != null && title.compoundDrawablesRelative[0] === state.drawable
    }

    private fun applyInlineTitleLabel(
        title: TextView,
        video: SkipController.VideoKey,
        label: String,
        category: String,
    ) {
        val originalText = stripInlineTitleLabels(title.text)
        suppressExpandableTitleHook = true
        try {
            title.text = decorateInlineText(title, originalText, label, categoryColor(category, preview = true))
        } finally {
            suppressExpandableTitleHook = false
        }
        val appliedText = title.text as? Spanned
        val appliedSpan = appliedText
            ?.getSpans(0, appliedText.length, TitleLabelSpan::class.java)
            ?.firstOrNull()
            ?: return
        titleStates[title] = TitleState(
            originalDrawablePadding = title.compoundDrawablePadding,
            drawable = null,
            inlineSpan = appliedSpan,
            video = video,
            label = label,
            color = categoryColor(category, preview = true),
            textWatcher = watchTitleText(title),
            attachListener = watchTitleAttachment(title),
        )
    }

    private fun applyCompoundTitleLabel(
        title: TextView,
        video: SkipController.VideoKey,
        label: String,
        category: String,
    ) {
        val originalDrawables = title.compoundDrawablesRelative.map(::unwrapTitleDrawable).toTypedArray()
        val drawable = TitleLabelDrawable(
            host = title,
            label = label,
            backgroundColor = categoryColor(category, preview = true),
            leadingDrawable = originalDrawables[0],
        )
        val originalPadding = title.compoundDrawablePadding
        title.setCompoundDrawablesRelativeWithIntrinsicBounds(
            drawable,
            originalDrawables[1],
            originalDrawables[2],
            originalDrawables[3],
        )
        title.compoundDrawablePadding = originalPadding +
            (TITLE_DRAWABLE_GAP_DP * title.resources.displayMetrics.density).toInt()
        titleStates[title] = TitleState(
            originalDrawablePadding = originalPadding,
            drawable = drawable,
            inlineSpan = null,
            video = video,
            label = label,
            color = categoryColor(category, preview = true),
            textWatcher = watchTitleText(title),
            attachListener = watchTitleAttachment(title),
        )
    }

    private fun watchTitleText(title: TextView): TextWatcher {
        val host = WeakReference(title)
        return object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                if (suppressExpandableTitleHook || hostTitleUpdateDepth > 0) return
                // setText does not clear compound drawables when a recycled Story title is rebound.
                host.get()?.let(::restoreTitle)
                requestImmediateRender()
            }
        }.also(title::addTextChangedListener)
    }

    private fun watchTitleAttachment(title: TextView): View.OnAttachStateChangeListener {
        return object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = requestImmediateRender()
            override fun onViewDetachedFromWindow(view: View) {
                (view as? TextView)?.let(::restoreTitle)
            }
        }.also(title::addOnAttachStateChangeListener)
    }

    private fun unwrapTitleDrawable(drawable: Drawable?): Drawable? =
        if (drawable is TitleLabelDrawable) unwrapTitleDrawable(drawable.leadingDrawable) else drawable

    private fun isVideoTitle(view: TextView): Boolean {
        if (!view.isShown || view.text.isBlank()) return false
        if (!isDetailTitleStructure(view)) return false
        return view.hasAncestorWithIdName(VIDEO_INTRO_CONTAINER_ID_NAME) ||
            view.hasAncestorWithIdName(VIDEO_RECYCLER_ID_NAME) ||
            view.hasAncestorWithIdName(LEGACY_VIDEO_RECYCLER_ID_NAME) ||
            view.hasAncestorWithIdName(LEGACY_DETAIL_PAGER_ID_NAME)
    }

    private fun isDetailTitleStructure(view: TextView): Boolean =
        !isKnownPlayerTitle(view) && view.hasSiblingWithIdName(TITLE_ARROW_ID_NAME)

    private fun decorateInlineText(
        title: TextView,
        text: CharSequence,
        label: String,
        color: Int,
    ): CharSequence {
        val cleanText = stripInlineTitleLabels(text)
        // Activity videos reserve their leading badge inside the title with whitespace/a span.
        // Inserting at index 0 makes both replacement spans draw at the same x coordinate while
        // layout still reserves both widths, producing an overlap followed by a large empty gap.
        val insertionIndex = cleanText.indexOfFirst { !it.isWhitespace() }
            .takeIf { it >= 0 }
            ?: cleanText.length
        val decoratedText = SpannableStringBuilder(cleanText).apply {
            insert(insertionIndex, INLINE_LABEL_PLACEHOLDER)
        }
        decoratedText.setSpan(
            TitleLabelSpan(title, label, color),
            insertionIndex,
            insertionIndex + INLINE_LABEL_PLACEHOLDER.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return decoratedText
    }

    /**
     * Keeps the existing TextView watchers/state and replaces only the owned inline span.
     * Called synchronously after the host's ExpandableTextView.setText so expand/collapse never
     * paints an intermediate frame without the category pill.
     */
    private fun reapplyInlineTitleNow(title: TextView): Boolean {
        val state = titleStates[title] ?: return false
        if (state.inlineSpan == null) return true
        val snapshot = controller.uiSnapshot()
        if (!snapshot.showTitleLabel || snapshot.video != state.video) return false
        val cleanText = stripInlineTitleLabels(title.text)
        if (cleanText.isBlank()) return false
        suppressExpandableTitleHook = true
        try {
            title.text = decorateInlineText(title, cleanText, state.label, state.color)
        } finally {
            suppressExpandableTitleHook = false
        }
        val applied = title.text as? Spanned ?: return false
        val appliedSpan = applied.getSpans(0, applied.length, TitleLabelSpan::class.java).firstOrNull() ?: return false
        titleStates[title] = state.copy(inlineSpan = appliedSpan)
        return true
    }

    private fun stripInlineTitleLabels(text: CharSequence): CharSequence {
        val spanned = text as? Spanned ?: return text
        val spans = spanned.getSpans(0, spanned.length, TitleLabelSpan::class.java)
        if (spans.isEmpty()) return text
        val result = SpannableStringBuilder(text)
        spans.sortedByDescending(spanned::getSpanStart).forEach { span ->
            val start = result.getSpanStart(span)
            val end = result.getSpanEnd(span)
            result.removeSpan(span)
            if (start >= 0 && end > start) result.delete(start, end)
        }
        return result
    }

    private fun isKnownPlayerTitle(view: TextView): Boolean = view.javaClass.name in PLAYER_TITLE_CLASSES

    private fun renderProgressMarkers(activity: Activity, snapshot: SkipController.UiSnapshot) {
        val decor = activity.window?.decorView ?: return
        val allViews = findAllViews(decor)
        val primaryViews = allViews
            .filter { isPlayerProgressView(it) && isRenderableProgressView(it) }
            .toMutableSet()
        PROGRESS_ID_NAMES.forEach { idName ->
            val id = activity.resources.getIdentifier(idName, "id", activity.packageName)
            if (id == 0) return@forEach
            findViewsById(decor, id).filterTo(primaryViews, ::isRenderableProgressView)
        }
        // International detail pages keep their interactive half-screen SeekBar at 0x0 while
        // controls are collapsed. The player then mounts a dedicated non-interactive progress
        // View in its function-widget layer at the bottom of video_area. Match its observed
        // drawing/update structure instead of relying on its obfuscated class name. Older builds
        // put a plain thin View in control_container instead.
        val activeViews = if (primaryViews.isNotEmpty()) {
            primaryViews
        } else {
            val playerViewport = findPlayerViewport(allViews)
            allViews.filterTo(mutableSetOf()) { isFunctionWidgetMiniProgressView(it, playerViewport) }
                .ifEmpty { allViews.filterTo(mutableSetOf(), ::isLegacyMiniProgressTrack) }
        }

        activeViews.forEach { view ->
            val state = markerStates[view] ?: attachMarkerDrawable(view)
            state.drawable.update(snapshot.segments, snapshot.durationMs)
            state.drawable.bounds = android.graphics.Rect(0, 0, view.width, view.height)
            val signature = "attached:${view.javaClass.name}:${view.resourceEntryName()}"
            if (loggedProgressClasses.add(signature)) {
                Log.d(
                    "progress marker attached: id=${view.resourceEntryName() ?: "none"}; " +
                        "view=${view.javaClass.name}; size=${view.width}x${view.height}",
                )
            }
        }

        if (activeViews.isEmpty()) logProgressCandidates(decor)
        removeProgressMarkersExcept(activeViews)
    }

    private fun isPlayerProgressView(view: View): Boolean {
        if (!view.isAttachedToWindow) return false
        val className = view.javaClass.name
        return className == PLAYER_SEEK_WIDGET_V3_CLASS ||
            className == LEGACY_PLAYER_SEEK_CLASS ||
            className == STORY_SEEK_BAR_CLASS ||
            (view is SeekBar && className.startsWith(PLAYER_SEEK_PACKAGE_PREFIX))
    }

    private fun isRenderableProgressView(view: View): Boolean {
        if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return false
        if (view.alpha <= MIN_VISIBLE_ALPHA) return false
        val visibleRect = Rect()
        return view.getGlobalVisibleRect(visibleRect) && !visibleRect.isEmpty
    }

    private fun isLegacyMiniProgressTrack(view: View): Boolean {
        if (view.javaClass != View::class.java || !isRenderableProgressView(view)) return false
        val density = view.resources.displayMetrics.density
        return view.width >= LEGACY_MINI_TRACK_MIN_WIDTH_DP * density &&
            view.height <= LEGACY_MINI_TRACK_MAX_HEIGHT_DP * density &&
            view.width >= view.height * LEGACY_MINI_TRACK_MIN_ASPECT_RATIO &&
            view.hasAncestorWithIdName(PLAYER_CONTROL_CONTAINER_ID_NAME)
    }

    private fun isFunctionWidgetMiniProgressView(view: View, playerViewport: Rect?): Boolean {
        if (!isRenderableProgressView(view)) return false
        if (view.javaClass.superclass != View::class.java) return false
        val parentClass = (view.parent as? View)?.javaClass ?: return false
        if (!isPlayerFunctionContainer(parentClass)) return false
        if (!hasMiniProgressStructure(view.javaClass)) return false
        if (playerViewport == null) return false

        val viewRect = Rect()
        if (!view.getGlobalVisibleRect(viewRect) || viewRect.isEmpty) return false
        val density = view.resources.displayMetrics.density
        return viewRect.width() >= playerViewport.width() * MINI_PROGRESS_MIN_WIDTH_RATIO &&
            viewRect.height() <= MINI_PROGRESS_MAX_HEIGHT_DP * density &&
            kotlin.math.abs(viewRect.bottom - playerViewport.bottom) <= MINI_PROGRESS_BOTTOM_SLOP_DP * density
    }

    private fun findPlayerViewport(allViews: List<View>): Rect? {
        PLAYER_VIEWPORT_ID_NAMES.forEach { idName ->
            val view = allViews.firstOrNull {
                it.resourceEntryName() == idName && isRenderableProgressView(it)
            } ?: return@forEach
            val rect = Rect()
            if (view.getGlobalVisibleRect(rect) && !rect.isEmpty) return rect
        }
        return null
    }

    private fun hasMiniProgressStructure(viewClass: Class<*>): Boolean = runCatching {
        val fields = viewClass.declaredFields
        val methods = viewClass.declaredMethods
        fields.any { it.type == Paint::class.java } &&
            fields.any { it.type == java.lang.Float.TYPE } &&
            methods.any {
                it.name == "onDraw" && it.returnType == java.lang.Void.TYPE &&
                    it.parameterTypes.contentEquals(arrayOf(Canvas::class.java))
            }
    }.getOrDefault(false)

    private fun isPlayerFunctionContainer(parentClass: Class<*>): Boolean =
        parentClass.name.startsWith(PLAYER_FUNCTION_WIDGET_PACKAGE_PREFIX) ||
            parentClass.interfaces.any { it.name == PLAYER_FUNCTION_CONTAINER_INTERFACE }

    private fun logProgressCandidates(decor: View) {
        val allViews = findAllViews(decor)
        val playerViewport = findPlayerViewport(allViews)
        allViews.forEach { view ->
            val className = view.javaClass.name
            val idName = view.resourceEntryName().orEmpty()
            val viewRect = Rect()
            val hasViewRect = view.getGlobalVisibleRect(viewRect) && !viewRect.isEmpty
            val density = view.resources.displayMetrics.density
            val thinAtVideoBottom = playerViewport != null && hasViewRect && view.isShown &&
                viewRect.width() >= playerViewport.width() * PROGRESS_DIAGNOSTIC_MIN_WIDTH_RATIO &&
                viewRect.height() <= PROGRESS_DIAGNOSTIC_MAX_HEIGHT_DP * density &&
                kotlin.math.abs(viewRect.bottom - playerViewport.bottom) <=
                PROGRESS_DIAGNOSTIC_BOTTOM_SLOP_DP * density
            if (
                !(className.contains("seek", ignoreCase = true) ||
                    idName.contains("seek", ignoreCase = true) ||
                    thinAtVideoBottom ||
                    (view.javaClass == View::class.java &&
                        view.hasAncestorWithIdName(PLAYER_CONTROL_CONTAINER_ID_NAME)))
            ) return@forEach
            val parent = view.parent as? View
            val signature =
                "candidate:$className:$idName:${view.width}x${view.height}:${view.isShown}:${viewRect.flattenToString()}"
            if (loggedProgressClasses.add(signature)) {
                Log.d(
                    "progress candidate: id=${idName.ifBlank { "none" }}; view=$className; " +
                        "size=${view.width}x${view.height}; shown=${view.isShown}; alpha=${view.alpha}; " +
                        "rect=${viewRect.flattenToString()}; " +
                        "parent=${parent?.resourceEntryName() ?: "none"}/${parent?.javaClass?.name ?: "none"}",
                )
            }
        }
    }

    private fun attachMarkerDrawable(view: View): MarkerState {
        val drawable = SegmentMarkerDrawable(view) { categoryColor(it, preview = false) }
        val layoutListener = View.OnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ ->
            drawable.bounds = android.graphics.Rect(0, 0, changed.width, changed.height)
            drawable.invalidateSelf()
        }
        var overlayAttached = false
        fun attachOverlay() {
            if (overlayAttached) return
            drawable.bounds = android.graphics.Rect(0, 0, view.width, view.height)
            view.overlay.add(drawable)
            overlayAttached = true
            view.invalidate()
        }
        fun detachOverlay() {
            if (!overlayAttached) return
            view.overlay.remove(drawable)
            overlayAttached = false
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(attached: View) = attachOverlay()
            override fun onViewDetachedFromWindow(detached: View) = detachOverlay()
        }
        view.addOnLayoutChangeListener(layoutListener)
        view.addOnAttachStateChangeListener(attachListener)
        if (view.isAttachedToWindow) attachOverlay()
        return MarkerState(drawable, layoutListener, attachListener).also { markerStates[view] = it }
    }

    private fun restoreTitleLabelsExcept(keep: Set<TextView>) {
        titleStates.keys.toList().filter { it !in keep }.forEach(::restoreTitle)
    }

    private fun clearTitleLabels() {
        titleStates.keys.toList().forEach(::restoreTitle)
    }

    private fun restoreTitle(view: TextView) {
        val state = titleStates.remove(view) ?: return
        view.removeTextChangedListener(state.textWatcher)
        view.removeOnAttachStateChangeListener(state.attachListener)
        state.inlineSpan?.let {
            if (isTitleStateApplied(view, state)) {
                suppressExpandableTitleHook = true
                try {
                    // Keep the host's latest title and spans if it edited/reused our text.
                    view.text = stripInlineTitleLabels(view.text)
                } finally {
                    suppressExpandableTitleHook = false
                }
            }
            return
        }
        val current = view.compoundDrawablesRelative
        val clean = current.map(::unwrapTitleDrawable)
        if (current.indices.any { current[it] !== clean[it] }) {
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(
                clean[0], clean[1], clean[2], clean[3],
            )
        }
        val injectedPadding = state.originalDrawablePadding +
            (TITLE_DRAWABLE_GAP_DP * view.resources.displayMetrics.density).toInt()
        if (view.compoundDrawablePadding == injectedPadding) {
            view.compoundDrawablePadding = state.originalDrawablePadding
        }
    }

    private fun removeProgressMarkersExcept(keep: Set<View>) {
        markerStates.keys.toList().filter { it !in keep }.forEach(::removeProgressMarker)
    }

    private fun clearProgressMarkers() {
        markerStates.keys.toList().forEach(::removeProgressMarker)
    }

    private fun removeProgressMarker(view: View) {
        val state = markerStates.remove(view) ?: return
        view.removeOnLayoutChangeListener(state.layoutListener)
        view.removeOnAttachStateChangeListener(state.attachListener)
        view.overlay.remove(state.drawable)
    }

    private fun findViewsById(root: View, id: Int): List<View> = buildList {
        fun visit(view: View) {
            if (view.id == id) add(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
    }

    private fun findAllViews(root: View): List<View> = buildList {
        fun visit(view: View) {
            add(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
    }

    private fun String.normalizedTitle(): String = replace(Regex("\\s+"), " ").trim()

    private fun View.resourceEntryName(): String? =
        if (id == View.NO_ID) null else runCatching { resources.getResourceEntryName(id) }.getOrNull()

    private fun View.hasAncestorWithIdName(expected: String): Boolean {
        var current = parent
        while (current is View) {
            val name = runCatching { current.resources.getResourceEntryName(current.id) }.getOrNull()
            if (name == expected) return true
            current = current.parent
        }
        return false
    }

    private fun View.hasSiblingWithIdName(expected: String): Boolean {
        val container = parent as? ViewGroup ?: return false
        for (index in 0 until container.childCount) {
            val sibling = container.getChildAt(index)
            if (sibling !== this && sibling.resourceEntryName() == expected) return true
        }
        return false
    }

    fun onActivityResumed(activity: Activity) {
        resumedActivity = WeakReference(activity)
        observeLayout(activity)
        requestImmediateRender()
    }

    fun onActivityPaused(activity: Activity) {
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
            stopObservingLayout()
            clearTitleLabels()
            clearProgressMarkers()
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
            stopObservingLayout()
            clearTitleLabels()
            clearProgressMarkers()
        }
    }

    private fun observeLayout(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        if (observedDecor?.get() === decor) return
        stopObservingLayout()
        val listener = ViewTreeObserver.OnGlobalLayoutListener { requestImmediateRender() }
        decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
        observedDecor = WeakReference(decor)
        globalLayoutListener = listener
    }

    private fun stopObservingLayout() {
        val decor = observedDecor?.get()
        val listener = globalLayoutListener
        if (decor != null && listener != null && decor.viewTreeObserver.isAlive) {
            decor.viewTreeObserver.removeOnGlobalLayoutListener(listener)
        }
        observedDecor = null
        globalLayoutListener = null
    }

    private class TitleLabelSpan(
        host: TextView,
        private val label: String,
        private val backgroundColor: Int,
    ) : ReplacementSpan() {
        private val density = host.resources.displayMetrics.density
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = host.textSize * LABEL_TEXT_SCALE
            typeface = Typeface.create(host.typeface, Typeface.BOLD)
        }
        private val pillWidth = ceil(labelPaint.measureText(label) + HORIZONTAL_PADDING_DP * density * 2).toInt()
        private val pillHeight = ceil(labelPaint.textSize * 1.55f).toInt()
        private val totalWidth = pillWidth + (TITLE_DRAWABLE_GAP_DP * density).toInt()

        override fun getSize(
            paint: Paint,
            text: CharSequence?,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int = totalWidth

        override fun draw(
            canvas: Canvas,
            text: CharSequence?,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) {
            val centerY = (top + bottom) / 2f
            labelPaint.style = Paint.Style.FILL
            labelPaint.color = backgroundColor
            canvas.drawRoundRect(
                x,
                centerY - pillHeight / 2f,
                x + pillWidth,
                centerY + pillHeight / 2f,
                CORNER_RADIUS_DP * density,
                CORNER_RADIUS_DP * density,
                labelPaint,
            )
            labelPaint.color = contrastingTextColor(backgroundColor)
            val metrics = labelPaint.fontMetrics
            val labelBaseline = centerY - (metrics.ascent + metrics.descent) / 2f
            canvas.drawText(label, x + HORIZONTAL_PADDING_DP * density, labelBaseline, labelPaint)
        }
    }

    private class TitleLabelDrawable(
        host: TextView,
        private val label: String,
        private val backgroundColor: Int,
        val leadingDrawable: Drawable?,
    ) : Drawable() {
        private val density = host.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = host.textSize * LABEL_TEXT_SCALE
            typeface = Typeface.create(host.typeface, Typeface.BOLD)
        }
        private val pillWidth = ceil(paint.measureText(label) + HORIZONTAL_PADDING_DP * density * 2).toInt()
        private val pillHeight = ceil(paint.textSize * 1.55f).toInt()
        private val leadingWidth = leadingDrawable?.intrinsicWidth?.coerceAtLeast(0) ?: 0
        private val leadingHeight = leadingDrawable?.intrinsicHeight?.coerceAtLeast(0) ?: 0
        private val leadingGap = if (leadingDrawable == null) 0 else (TITLE_DRAWABLE_GAP_DP * density).toInt()

        override fun getIntrinsicWidth(): Int = leadingWidth + leadingGap + pillWidth
        override fun getIntrinsicHeight(): Int = max(leadingHeight, pillHeight)

        override fun draw(canvas: Canvas) {
            val pillLeft = bounds.left.toFloat()
            val centerY = bounds.exactCenterY()
            val rect = RectF(
                pillLeft,
                centerY - pillHeight / 2f,
                pillLeft + pillWidth,
                centerY + pillHeight / 2f,
            )
            paint.style = Paint.Style.FILL
            paint.color = backgroundColor
            canvas.drawRoundRect(rect, CORNER_RADIUS_DP * density, CORNER_RADIUS_DP * density, paint)

            paint.color = contrastingTextColor(backgroundColor)
            val metrics = paint.fontMetrics
            val baseline = centerY - (metrics.ascent + metrics.descent) / 2
            canvas.drawText(label, pillLeft + HORIZONTAL_PADDING_DP * density, baseline, paint)

            leadingDrawable?.let { drawable ->
                val oldBounds = Rect(drawable.bounds)
                val top = bounds.centerY() - leadingHeight / 2
                val left = bounds.left + pillWidth + leadingGap
                drawable.setBounds(left, top, left + leadingWidth, top + leadingHeight)
                drawable.draw(canvas)
                drawable.bounds = oldBounds
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            leadingDrawable?.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
            leadingDrawable?.colorFilter = colorFilter
            invalidateSelf()
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private class SegmentMarkerDrawable(private val host: View, private val colorForCategory: (String) -> Int) : Drawable() {
        private data class Marker(val start: Float, val end: Float, val color: Int)

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = host.resources.displayMetrics.density
        private val visibleRect = Rect()
        private var markers = emptyList<Marker>()

        fun update(segments: List<SponsorBlockClient.Segment>, durationMs: Int) {
            val updatedMarkers = segments
                .filter { it.actionType != SponsorBlockClient.ACTION_FULL }
                .sortedByDescending { it.endMs - it.startMs }
                .map { segment ->
                    Marker(
                        start = (segment.startMs.toFloat() / durationMs).coerceIn(0f, 1f),
                        end = (segment.endMs.toFloat() / durationMs).coerceIn(0f, 1f),
                        color = colorForCategory(segment.category),
                    )
                }
            if (markers == updatedMarkers) return
            markers = updatedMarkers
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            if (bounds.width() <= 0 || bounds.height() <= 0) return
            val visibilityAlpha = hostVisibilityAlpha() ?: return
            val left = host.paddingLeft.toFloat()
            val right = (bounds.width() - host.paddingRight).toFloat()
            val trackWidth = right - left
            if (trackWidth <= 0f) return
            val markerHeight = max(MARKER_HEIGHT_DP * density, bounds.height() * 0.08f)
                .coerceAtMost(MAX_MARKER_HEIGHT_DP * density)
            val centerY = bounds.exactCenterY()
            val markerAlpha = (MARKER_ALPHA * visibilityAlpha).toInt().coerceIn(0, MARKER_ALPHA)

            markers.forEach { marker ->
                paint.color = marker.color
                paint.alpha = markerAlpha
                val markerLeft = left + trackWidth * marker.start
                val markerRight = max(markerLeft + MIN_MARKER_WIDTH_DP * density, left + trackWidth * marker.end)
                    .coerceAtMost(right)
                canvas.drawRoundRect(
                    markerLeft,
                    centerY - markerHeight / 2,
                    markerRight,
                    centerY + markerHeight / 2,
                    markerHeight / 2,
                    markerHeight / 2,
                    paint,
                )
            }
        }

        private fun hostVisibilityAlpha(): Float? {
            if (!host.isShown || host.width <= 0 || host.height <= 0) return null
            visibleRect.setEmpty()
            if (!host.getGlobalVisibleRect(visibleRect) || visibleRect.isEmpty) return null

            var combinedAlpha = 1f
            var current: View? = host
            while (current != null) {
                combinedAlpha *= current.alpha.coerceIn(0f, 1f)
                if (combinedAlpha <= MIN_VISIBLE_ALPHA) return null
                current = current.parent as? View
            }
            return combinedAlpha
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun categoryColor(category: String, preview: Boolean): Int = controller.categoryColor(category, preview)

    private companion object {
        const val INLINE_LABEL_PLACEHOLDER = "\uFFFC"
        const val EXPANDABLE_TITLE_CLASS =
            "tv.danmaku.bili.videopage.common.widget.view.ExpandableTextView"
        const val TITLE_ID_NAME = "title"
        const val VIDEO_INTRO_CONTAINER_ID_NAME = "fl_intro_container"
        const val VIDEO_RECYCLER_ID_NAME = "recycler"
        const val LEGACY_VIDEO_RECYCLER_ID_NAME = "recycler_view"
        const val LEGACY_DETAIL_PAGER_ID_NAME = "pager_root"
        const val TITLE_ARROW_ID_NAME = "arrow"
        const val PLAYER_CONTROL_CONTAINER_ID_NAME = "control_container"
        val PLAYER_VIEWPORT_ID_NAMES = listOf(
            PLAYER_CONTROL_CONTAINER_ID_NAME,
            "video_area_float_layer_container",
            "video_area",
        )
        const val PLAYER_FUNCTION_WIDGET_PACKAGE_PREFIX =
            "tv.danmaku.biliplayerimpl.functionwidget."
        const val PLAYER_FUNCTION_CONTAINER_INTERFACE =
            "tv.danmaku.biliplayerv2.widget.IFunctionContainer"
        val PROGRESS_ID_NAMES = listOf(
            "bbplayer_halfscreen_seekbar",
            "bbplayer_fullscreen_seekbar",
            "gemini_halfscreen_seekbar",
        )
        const val PLAYER_SEEK_WIDGET_V3_CLASS =
            "com.bilibili.playerbizcommonv2.widget.seek.v3.PlayerSeekWidget3"
        const val LEGACY_PLAYER_SEEK_CLASS =
            "com.bilibili.playerbizcommon.widget.control.HighEnergySeekWidget"
        const val PLAYER_SEEK_PACKAGE_PREFIX = "com.bilibili.playerbizcommonv2.widget.seek."
        const val STORY_SEEK_BAR_CLASS = "com.bilibili.video.story.view.StorySeekBar"
        const val STORY_TITLE_CLASS = "com.bilibili.video.story.action.widget.StoryTitleWidget"
        val STORY_TITLE_CLASSES = setOf(
            STORY_TITLE_CLASS,
            "com.bilibili.video.story.action.widget.StoryLandscapeTitleWidget",
        )
        val PLAYER_TITLE_CLASSES = setOf(
            "com.bilibili.app.gemini.player.widget.base.GeminiPlayerTitleWidget",
            "com.bilibili.playerbizcommon.widget.control.PlayerTitleWidget",
            "com.bilibili.video.story.action.widget.StoryTitleWidget",
            "com.bilibili.video.story.action.widget.StoryLandscapeTitleWidget",
        )

        const val LABEL_TEXT_SCALE = 0.72f
        const val HORIZONTAL_PADDING_DP = 5f
        const val CORNER_RADIUS_DP = 4f
        const val TITLE_DRAWABLE_GAP_DP = 4f
        const val MARKER_HEIGHT_DP = 3f
        const val MAX_MARKER_HEIGHT_DP = 5f
        const val MIN_MARKER_WIDTH_DP = 2f
        const val MARKER_ALPHA = 235
        const val MIN_VISIBLE_ALPHA = 0.01f
        const val LEGACY_MINI_TRACK_MIN_WIDTH_DP = 120f
        const val LEGACY_MINI_TRACK_MAX_HEIGHT_DP = 8f
        const val LEGACY_MINI_TRACK_MIN_ASPECT_RATIO = 20
        const val MINI_PROGRESS_MIN_WIDTH_RATIO = 0.6f
        const val MINI_PROGRESS_MAX_HEIGHT_DP = 12f
        const val MINI_PROGRESS_BOTTOM_SLOP_DP = 8f
        const val PROGRESS_DIAGNOSTIC_MIN_WIDTH_RATIO = 0.6f
        const val PROGRESS_DIAGNOSTIC_MAX_HEIGHT_DP = 24f
        const val PROGRESS_DIAGNOSTIC_BOTTOM_SLOP_DP = 8f

        fun contrastingTextColor(background: Int): Int {
            return CategoryColors.foreground(background)
        }
    }
}
