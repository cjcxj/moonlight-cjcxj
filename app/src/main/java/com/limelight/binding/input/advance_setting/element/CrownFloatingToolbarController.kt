package com.limelight.binding.input.advance_setting.element

import android.content.ContentValues
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.doOnLayout
import com.limelight.R
import com.limelight.ui.UiDismissKeyHandler
import com.limelight.utils.AppSwitchStyle
import kotlin.math.roundToInt

/**
 * Plan B floating toolbar layer for Crown Edit Mode:
 * 1) Top mini bar (+ Add, Multi, Quick Bind, Theme, Undo, Redo, Done)
 * 2) Contextual capsule floating near the selected element (Key, Size, Brush, Copy, Delete, More)
 * 3) Compact Size / Aspect / Corner / Opacity popover
 * 4) Multi-select alignment / distribute / mirror / scale bar
 * 5) Material theme & canvas visuals popover (4 themes, Auto-Color, Idle Fade, Safe Area)
 * 6) Bottom tap-to-bind keyboard/mouse/gamepad key strip
 */
class CrownFloatingToolbarController(
    private val context: Context,
    private val elementController: ElementController
) {
    private data class QuickBindPositionSignature(
        val elementId: Long?,
        val elementX: Float,
        val elementY: Float,
        val elementWidth: Int,
        val elementHeight: Int,
        val hostWidth: Int,
        val hostHeight: Int,
        val barWidth: Int,
        val barHeight: Int
    )

    private data class ElementEdit(
        val element: Element,
        val before: ContentValues?,
        val width: Int = element.getElementWidth(),
        val height: Int = element.getElementHeight()
    )

    private var activePopover: ViewGroup? = null
    private var popoverOpener: View? = null
    private val popoverFocusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, focus ->
        val popover = activePopover ?: return@OnGlobalFocusChangeListener
        if (!isWithin(focus, popover)) requestPopoverFocus(popover)
    }

    private val overlayRoot = object : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (activePopover != null && UiDismissKeyHandler.handle(event.action, event.keyCode, ::dismissPopovers)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onDetachedFromWindow() {
            viewTreeObserver.removeOnGlobalFocusChangeListener(popoverFocusListener)
            super.onDetachedFromWindow()
        }
    }.apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }

    // Top mini bar views
    private lateinit var topMiniBar: LinearLayout
    private lateinit var addChip: LinearLayout
    private lateinit var multiChip: TextView
    private lateinit var tapBindChip: TextView
    private lateinit var themeChip: LinearLayout
    private lateinit var gridChip: TextView
    private lateinit var undoButton: ImageView
    private lateinit var redoButton: ImageView

    // Contextual capsule views
    private lateinit var contextualBar: LinearLayout
    private lateinit var ctxKeyBtn: TextView
    private lateinit var ctxSizeBtn: TextView
    private lateinit var ctxIconBtn: TextView
    private lateinit var ctxBrushBtn: TextView
    private lateinit var ctxCopyBtn: TextView
    private lateinit var ctxDeleteBtn: TextView
    private lateinit var ctxMoreBtn: TextView

    // Compact Size / Corner / Opacity popover
    private lateinit var sizePopover: LinearLayout
    private lateinit var sizeValueLabel: TextView
    private lateinit var sizeSeekBar: SeekBar
    private lateinit var aspectLockBtn: TextView
    private lateinit var cornerRow: LinearLayout
    private lateinit var opacityValueLabel: TextView
    private lateinit var opacitySeekBar: SeekBar
    private var sizePopoverVisible = false
    private var popoverElement: Element? = null

    // Theme & Visuals popover
    private lateinit var themePopover: LinearLayout
    private lateinit var themePopoverScroll: ScrollView
    private val themeChipMap = LinkedHashMap<CrownMaterialTheme, TextView>()
    private lateinit var idleFadeSwitch: SwitchCompat
    private lateinit var safeAreaSwitch: SwitchCompat
    private lateinit var upgradeClassicChip: TextView
    private var themePopoverVisible = false

    // Icon & content mode popover
    private lateinit var iconPopover: LinearLayout
    private val iconModeChips = LinkedHashMap<Int, TextView>()
    private var iconPopoverVisible = false

    // Multi-select batch bar & popups
    private val multiPopups = CrownMultiSelectPopups(
        context = context,
        elementController = elementController,
        overlayRoot = overlayRoot,
        onFocusPopover = { popup, opener ->
            clearPopoverFocus()
            popoverElement = null
            if (sizePopoverVisible) {
                sizePopoverVisible = false
                sizePopover.visibility = View.GONE
            }
            if (themePopoverVisible) {
                themePopoverVisible = false
                themePopoverScroll.visibility = View.GONE
            }
            if (iconPopoverVisible) {
                iconPopoverVisible = false
                iconPopover.visibility = View.GONE
            }
            focusPopover(popup, opener)
            updateTopBarStates()
        },
        onClearPopoverFocus = { clearPopoverFocus() },
        onRestorePopoverFocus = { restorePopoverFocus(it) },
        createTextChip = { label, onClick -> createTextChip(label, onClick) },
        createIconTextChip = { icon, label, accent, onClick -> createIconTextChip(icon, label, accent, onClick) },
        chipMarginParams = { chipMarginParams() }
    )

    // Compact quick-bind bar
    private val quickBindBar = CrownQuickBindBar(
        context = context,
        onBind = { tag, label -> elementController.applyQuickKeyToSelected(tag, label) },
        onAll = { showUnifiedActionPicker() },
        onExit = { if (elementController.isTapToBindMode()) elementController.toggleTapToBindMode() }
    )
    private var quickBindPositionScheduled = false
    private var quickBindPositionForce = false
    private var quickBindPositioning = false
    private var lastQuickBindPositionSignature: QuickBindPositionSignature? = null

    private var isDraggingElement = false
    private var updatingSliderProgrammatically = false
    private lateinit var topBarScroller: HorizontalScrollView
    private lateinit var topDoneButton: TextView
    private lateinit var topHandle: ImageView
    private lateinit var topPeek: FrameLayout
    private var topBarCollapsed = false

    // Playtest HUD (Stage 6)
    private lateinit var playtestOverlay: FrameLayout


    init {
        buildTopMiniBar()
        buildContextualBar()
        buildSizePopover()
        buildThemePopover()
        buildIconPopover()
        multiPopups.build()
        buildQuickBindBar()
        buildPlaytestHud()
    }

    fun attachTo(hostContainer: ViewGroup, insertIndex: Int) {
        val currentParent = overlayRoot.parent as? ViewGroup
        if (currentParent === hostContainer) return
        currentParent?.removeView(overlayRoot)
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        val safeIndex = insertIndex.coerceIn(0, hostContainer.childCount)
        hostContainer.addView(overlayRoot, safeIndex, params)
    }

    fun onModeChanged(mode: ElementController.Mode) {
        if (mode == ElementController.Mode.Edit) {
            CrownUnifiedActionPicker.dismiss()
            overlayRoot.visibility = View.VISIBLE
            if (::playtestOverlay.isInitialized) playtestOverlay.visibility = View.GONE
            isDraggingElement = false
            if (::topBarScroller.isInitialized) {
                topBarScroller.translationX = 0f
            }
            setTopBarCollapsed(false)
            refresh()
            overlayRoot.doOnLayout {
                if (overlayRoot.isShown && !elementController.isInfoPageVisible() &&
                    activePopover == null && !overlayRoot.hasFocus()) {
                    addChip.requestFocus()
                }
            }
        } else if (mode == ElementController.Mode.Normal && elementController.isPlaytestMode()) {
            CrownUnifiedActionPicker.dismiss()
            dismissPopovers()
            overlayRoot.visibility = View.VISIBLE
            setTopBarCollapsed(false)
            if (::topBarScroller.isInitialized) topBarScroller.visibility = View.GONE
            if (::topPeek.isInitialized) topPeek.visibility = View.GONE
            if (::contextualBar.isInitialized) contextualBar.visibility = View.GONE
            if (multiPopups.isBuilt) multiPopups.multiSelectScroller.visibility = View.GONE
            quickBindBar.view.visibility = View.GONE
            if (::playtestOverlay.isInitialized) {
                playtestOverlay.visibility = View.VISIBLE
            }
        } else {
            CrownUnifiedActionPicker.dismiss()
            dismissPopovers()
            setTopBarCollapsed(false)
            overlayRoot.visibility = View.GONE
            quickBindBar.view.visibility = View.GONE
            if (::playtestOverlay.isInitialized) playtestOverlay.visibility = View.GONE
        }
    }

    fun onElementDragStarted() {
        if (isDraggingElement) return
        isDraggingElement = true
        // Hide the entire chrome, including top peek and open popovers. Retain their
        // state so finishing/cancelling a gesture restores exactly the previous UI.
        overlayRoot.visibility = View.INVISIBLE
    }

    fun onElementDragFinished() {
        isDraggingElement = false
        if (elementController.getMode() == ElementController.Mode.Edit) overlayRoot.visibility = View.VISIBLE
        refresh()
    }

    fun dismissPopovers() {
        val opener = clearPopoverFocus()
        popoverElement = null
        var changed = false
        if (sizePopoverVisible) {
            sizePopoverVisible = false
            sizePopover.visibility = View.GONE
            changed = true
        }
        if (themePopoverVisible) {
            themePopoverVisible = false
            themePopoverScroll.visibility = View.GONE
            changed = true
        }
        if (iconPopoverVisible) {
            iconPopoverVisible = false
            iconPopover.visibility = View.GONE
            changed = true
        }
        if (multiPopups.isAnyVisible()) {
            multiPopups.hideAll()
            changed = true
        }
        if (changed) {
            refresh()
            restorePopoverFocus(opener)
        }
    }

    private fun clearPopoverFocus(): View? {
        val opener = popoverOpener
        activePopover = null
        popoverOpener = null
        overlayRoot.viewTreeObserver.removeOnGlobalFocusChangeListener(popoverFocusListener)
        return opener
    }

    private fun restorePopoverFocus(opener: View?) {
        opener?.post {
            if (activePopover == null && opener.isShown) opener.requestFocus()
        }
    }

    private fun focusPopover(popover: ViewGroup, opener: View?) {
        activePopover = popover
        popoverOpener = opener
        overlayRoot.viewTreeObserver.addOnGlobalFocusChangeListener(popoverFocusListener)
        requestPopoverFocus(popover)
    }

    private fun isWithin(view: View?, parent: ViewGroup): Boolean {
        var current = view
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    private fun requestPopoverFocus(popover: ViewGroup) {
        popover.post {
            if (activePopover === popover && popover.isShown && !popover.hasFocus() && !popover.isInTouchMode) {
                popover.getFocusables(View.FOCUS_FORWARD).firstOrNull()?.requestFocus()
            }
        }
    }

    private fun capturePopoverEdit(): ElementEdit? = popoverElement?.let {
        ElementEdit(it, elementController.captureSnapshot(it))
    }

    private fun savePopoverEdit(edit: ElementEdit) {
        if (edit.element !== popoverElement) return
        edit.element.save()
        edit.element.persistCrownLayoutExtras()
        elementController.commitElementChange(edit.element, edit.before)
    }

    fun hasOpenPopovers(): Boolean = sizePopoverVisible || themePopoverVisible || iconPopoverVisible ||
        multiPopups.isAnyVisible()

    fun refresh() {
        if (isDraggingElement) {
            overlayRoot.visibility = View.INVISIBLE
            return
        }
        if (elementController.isPlaytestMode()) {
            CrownUnifiedActionPicker.dismiss()
            quickBindBar.view.visibility = View.GONE
            if (::playtestOverlay.isInitialized) {
                playtestOverlay.visibility = View.VISIBLE
                overlayRoot.visibility = View.VISIBLE
            }
            return
        }
        if (elementController.getMode() != ElementController.Mode.Edit) return
        if (::playtestOverlay.isInitialized) playtestOverlay.visibility = View.GONE
        val inspectorOpen = elementController.isInfoPageVisible()
        if (::topBarScroller.isInitialized) {
            val showTop = CrownWorkbenchLayout.topBarVisible(inspectorOpen)
            topBarScroller.visibility = if (showTop) View.VISIBLE else View.GONE
            if (showTop) {
                topBarScroller.animate().cancel()
                topBarScroller.translationX = 0f
                topBarScroller.translationY = CrownWorkbenchLayout.collapsedTranslationY(
                    topBarCollapsed, topBarScroller.height
                )
            }
            if (::topPeek.isInitialized) {
                topPeek.visibility = if (CrownWorkbenchLayout.peekVisible(topBarCollapsed, inspectorOpen)) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            }
        }
        contextualBar.animate().cancel()
        multiPopups.multiSelectScroller.animate().cancel()
        quickBindBar.view.animate().cancel()
        contextualBar.alpha = 1f
        multiPopups.multiSelectScroller.alpha = 1f
        quickBindBar.view.alpha = 1f
        updateTopBarStates()

        val multi = elementController.isMultiSelectMode()
        val tapBind = elementController.isTapToBindMode()
        val selected = elementController.getSelectedElement()

        multiPopups.multiSelectScroller.visibility = if (multi && !inspectorOpen) View.VISIBLE else View.GONE
        if (multi) {
            val count = elementController.getMultiSelectionCount()
            multiPopups.multiCountChip.text = context.getString(R.string.crown_multi_count, count)
        } else {
            multiPopups.hideAll()
        }

        val showQuickBind = tapBind && !multi && !inspectorOpen
        quickBindBar.view.visibility = if (showQuickBind) View.VISIBLE else View.GONE
        if (showQuickBind) {
            quickBindPositionForce = true
            scheduleQuickBindBarPosition()
        }

        if (selected != null && !multi && !tapBind && !isDraggingElement && !inspectorOpen &&
            !sizePopoverVisible && !iconPopoverVisible) {
            bindContextualActions(selected)
            contextualBar.visibility = View.VISIBLE
            overlayRoot.post {
                repositionContextualBar()
                if (sizePopoverVisible) {
                    repositionSizePopover()
                }
                if (iconPopoverVisible) {
                    repositionIconPopover()
                }
            }
        } else {
            contextualBar.visibility = View.GONE
            if ((sizePopoverVisible && (selected !== popoverElement || multi || tapBind || inspectorOpen)) ||
                (iconPopoverVisible && (selected !== popoverElement || multi || tapBind))) {
                dismissPopovers()
            }
        }

        if (themePopoverVisible) {
            syncThemePopover()
        }
    }

    private fun updateTopBarStates() {
        multiChip.setBackgroundResource(
            if (elementController.isMultiSelectMode()) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
        )
        tapBindChip.setBackgroundResource(
            if (elementController.isTapToBindMode()) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
        )
        themeChip.setBackgroundResource(
            if (themePopoverVisible) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
        )
        gridChip.setBackgroundResource(
            if (elementController.isGridSnapVisible()) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
        )
        val canUndo = elementController.canUndo()
        val canRedo = elementController.canRedo()
        undoButton.isEnabled = canUndo
        undoButton.alpha = if (canUndo) 1f else 0.35f
        redoButton.isEnabled = canRedo
        redoButton.alpha = if (canRedo) 1f else 0.35f
    }

    private fun bindContextualActions(element: Element) {
        ctxKeyBtn.visibility = if (element.supportsPrimaryKeyBinding()) View.VISIBLE else View.GONE
        ctxIconBtn.visibility = if (element.supportsCrownIcon()) View.VISIBLE else View.GONE
        ctxBrushBtn.setBackgroundResource(
            if (elementController.isStyleBrushArmed()) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
        )
    }

    fun repositionContextualBar() {
        val selected = elementController.getSelectedElement() ?: return
        if (contextualBar.visibility != View.VISIBLE) return
        val hostW = overlayRoot.width
        val hostH = overlayRoot.height
        if (hostW <= 0 || hostH <= 0) return

        contextualBar.measure(
            View.MeasureSpec.makeMeasureSpec(hostW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(hostH, View.MeasureSpec.AT_MOST)
        )
        val barW = contextualBar.measuredWidth
        val barH = contextualBar.measuredHeight
        val elCenterX = selected.x + selected.width * 0.5f
        val dockRight = CrownWorkbenchLayout.shouldDockRight(elCenterX, hostW)
        contextualBar.setBackgroundResource(
            if (dockRight) R.drawable.crown_dock_bar_right_bg else R.drawable.crown_dock_bar_left_bg
        )
        contextualBar.background?.mutate()?.alpha = SIDE_BAR_BG_ALPHA
        val lp = contextualBar.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = CrownWorkbenchLayout.dockedLeft(hostW, barW, dockRight)
        lp.topMargin = CrownWorkbenchLayout.centeredTop(hostH, barH)
        contextualBar.layoutParams = lp
    }

    private fun repositionSizePopover() {
        val selected = elementController.getSelectedElement() ?: return
        val hostW = overlayRoot.width
        val hostH = overlayRoot.height
        if (hostW <= 0 || hostH <= 0) return

        sizePopover.measure(
            View.MeasureSpec.makeMeasureSpec(dp(264), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(hostH, View.MeasureSpec.AT_MOST)
        )
        val popW = sizePopover.measuredWidth
        val popH = sizePopover.measuredHeight
        val topSafe = topMiniBar.height.coerceAtLeast(dp(44)) + dp(14)

        val elCenterX = selected.x + selected.width * 0.5f
        val preferredLeft = if (elCenterX > hostW * 0.5f) {
            (selected.x - popW - dp(12)).roundToInt()
        } else {
            (selected.x + selected.width + dp(12)).roundToInt()
        }
        val left = preferredLeft.coerceIn(dp(12), (hostW - popW - dp(12)).coerceAtLeast(dp(12)))
        val top = (selected.y + selected.height * 0.5f - popH * 0.5f)
            .roundToInt()
            .coerceIn(topSafe, (hostH - popH - dp(14)).coerceAtLeast(topSafe))

        val lp = sizePopover.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = left
        lp.topMargin = top
        sizePopover.layoutParams = lp
    }

    // --- UI Builders ---

    private fun buildTopMiniBar() {
        topMiniBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.crown_docked_top_bar_bg)
            background?.mutate()?.alpha = TOP_BAR_BG_ALPHA
            setPadding(dp(5), dp(3), dp(5), dp(3))
            minimumHeight = dp(38)
            elevation = dp(5).toFloat()
        }

        addChip = createIconTextChip(R.drawable.phc_action_plus, context.getString(R.string.crown_toolbar_add), true) {
            dismissPopovers()
            elementController.toggleAddDrawer()
        }
        multiChip = createTextChip(context.getString(R.string.crown_toolbar_multiselect)) {
            dismissPopovers()
            elementController.toggleMultiSelectMode()
        }
        tapBindChip = createTextChip(context.getString(R.string.crown_toolbar_tap_bind)) {
            dismissPopovers()
            elementController.toggleTapToBindMode()
        }
        gridChip = createTextChip(context.getString(R.string.crown_toolbar_grid)) {
            dismissPopovers()
            elementController.toggleGridSnap()
        }
        themeChip = createIconTextChip(R.drawable.phc_palette, context.getString(R.string.crown_toolbar_theme), false) {
            toggleThemePopover()
        }
        undoButton = createSquareIconButton(R.drawable.phc_action_reset, context.getString(R.string.crown_toolbar_undo)) {
            dismissPopovers()
            elementController.undo()
        }
        redoButton = createSquareIconButton(R.drawable.phc_action_reset, context.getString(R.string.crown_toolbar_redo)) {
            dismissPopovers()
            elementController.redo()
        }.apply {
            scaleX = -1f
        }

        topDoneButton = TextView(context).apply {
            text = context.getString(R.string.crown_toolbar_done)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.crown_on_accent))
            setBackgroundResource(R.drawable.crown_primary_button_bg)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener {
                dismissPopovers()
                elementController.finishEditModeFromToolbar()
            }
        }

        topHandle = ImageView(context).apply {
            setImageResource(R.drawable.crown_ic_chevron_up)
            setColorFilter(color(R.color.crown_text_secondary))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(5), dp(5), dp(5), dp(5))
            contentDescription = context.getString(R.string.crown_collapse_toolbar)
            isClickable = true
            isFocusable = true
            setOnClickListener { setTopBarCollapsed(!topBarCollapsed) }
        }
        compactTopChip(addChip)
        compactTopChip(multiChip)
        compactTopChip(tapBindChip)
        compactTopChip(gridChip)
        compactTopChip(themeChip)
        compactTopChip(undoButton)
        compactTopChip(redoButton)
        compactTopChip(topDoneButton)
        topDoneButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        topMiniBar.addView(topHandle, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) })
        topMiniBar.addView(addChip, compactTopChipParams())
        topMiniBar.addView(multiChip, compactTopChipParams())
        topMiniBar.addView(tapBindChip, compactTopChipParams())
        topMiniBar.addView(gridChip, compactTopChipParams())
        topMiniBar.addView(themeChip, compactTopChipParams())
        topMiniBar.addView(undoButton, compactTopIconParams())
        topMiniBar.addView(redoButton, compactTopIconParams())
        val playChip = createTextChip(context.getString(R.string.crown_toolbar_playtest)) {
            dismissPopovers()
            elementController.enterPlaytest()
        }.apply {
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.crown_chip_selected_bg)
        }
        compactTopChip(playChip)
        topMiniBar.addView(playChip, compactTopChipParams())
        topMiniBar.addView(topDoneButton, compactTopChipParams())

        topBarScroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(topMiniBar)
        }
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = 0
            leftMargin = dp(8)
            rightMargin = dp(8)
        }
        overlayRoot.addView(topBarScroller, params)
        topBarScroller.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (::topBarScroller.isInitialized) {
                topBarScroller.translationY = CrownWorkbenchLayout.collapsedTranslationY(
                    topBarCollapsed, topBarScroller.height
                )
            }
        }

        topPeek = FrameLayout(context).apply {
            setBackgroundResource(R.drawable.crown_top_peek_bg)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.crown_expand_toolbar)
            visibility = View.GONE
            val icon = ImageView(context).apply {
                setImageResource(R.drawable.crown_ic_chevron_down)
                setColorFilter(color(R.color.crown_text_secondary))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(icon, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
            setOnClickListener { setTopBarCollapsed(false) }
        }
        overlayRoot.addView(topPeek, FrameLayout.LayoutParams(
            dp(76), dp(22), Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ))
    }

    private fun buildContextualBar() {
        contextualBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundResource(R.drawable.crown_dock_bar_left_bg)
            background?.mutate()?.alpha = SIDE_BAR_BG_ALPHA
            setPadding(dp(4), dp(4), dp(4), dp(4))
            elevation = dp(6).toFloat()
            visibility = View.GONE
        }

        ctxKeyBtn = createTextChip(context.getString(R.string.crown_ctx_bind)) {
            val selected = elementController.getSelectedElement() ?: return@createTextChip
            dismissPopovers()
            showUnifiedActionPicker()
        }
        ctxSizeBtn = createTextChip(context.getString(R.string.crown_ctx_size)) {
            toggleSizePopover()
        }
        ctxIconBtn = createTextChip(context.getString(R.string.crown_ctx_icon)) {
            toggleIconPopover()
        }
        ctxBrushBtn = createTextChip(context.getString(R.string.crown_ctx_brush)) {
            val selected = elementController.getSelectedElement() ?: return@createTextChip
            dismissPopovers()
            elementController.toggleStyleBrushFrom(selected)
        }
        ctxCopyBtn = createTextChip(context.getString(R.string.crown_ctx_copy)) {
            val selected = elementController.getSelectedElement() ?: return@createTextChip
            dismissPopovers()
            elementController.duplicateElement(selected)
        }
        ctxDeleteBtn = createTextChip(context.getString(R.string.crown_ctx_delete)) {
            val selected = elementController.getSelectedElement() ?: return@createTextChip
            dismissPopovers()
            elementController.deleteElementWithHistory(selected)
        }.apply {
            setTextColor(color(R.color.app_action_sheet_danger))
        }
        ctxMoreBtn = createTextChip(context.getString(R.string.crown_ctx_more)) {
            val selected = elementController.getSelectedElement() ?: return@createTextChip
            dismissPopovers()
            elementController.toggleInfoPage(selected.getInfoPage())
        }

        listOf(ctxKeyBtn, ctxSizeBtn, ctxIconBtn, ctxBrushBtn, ctxCopyBtn, ctxDeleteBtn, ctxMoreBtn).forEach { item ->
            item.gravity = Gravity.CENTER
            item.minimumWidth = dp(62)
            item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            item.setPadding(dp(8), dp(5), dp(8), dp(5))
            contextualBar.addView(item, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3)
                bottomMargin = dp(3)
            })
        }

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        overlayRoot.addView(contextualBar, params)
    }

    private fun buildSizePopover() {
        sizePopover = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.crown_floating_bar_bg)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            elevation = dp(12).toFloat()
            visibility = View.GONE
            isClickable = true
        }
        sizePopover.addView(createTextChip(context.getString(R.string.crown_back)) {
            dismissPopovers()
            refresh()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        // Row 1: Size header + aspect lock toggle
        val sizeHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sizeValueLabel = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(color(R.color.crown_text_primary))
            setTypeface(typeface, Typeface.BOLD)
        }
        aspectLockBtn = createTextChip(context.getString(R.string.crown_popover_aspect_lock)) {
            val selected = elementController.getSelectedElement() ?: return@createTextChip
            val before = elementController.captureSnapshot(selected)
            val next = !selected.isAspectRatioLocked()
            selected.setAspectRatioLocked(next)
            elementController.commitElementChange(selected, before)
            val w = selected.getElementWidth()
            val h = selected.getElementHeight()
            updatingSliderProgrammatically = true
            sizeSeekBar.max = (selected.getSliderWidthLimit(w, h) - 40).coerceAtLeast(0)
            sizeSeekBar.progress = (w - 40).coerceIn(0, sizeSeekBar.max)
            updatingSliderProgrammatically = false
            aspectLockBtn.setBackgroundResource(
                if (next) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
            )
        }
        sizeHeader.addView(sizeValueLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sizeHeader.addView(aspectLockBtn)
        sizePopover.addView(sizeHeader)

        sizeSeekBar = SeekBar(context).apply {
            max = 360
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var tracking: ElementEdit? = null

                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    tracking = capturePopoverEdit()
                }

                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updatingSliderProgrammatically) return
                    val edit = tracking ?: capturePopoverEdit() ?: return
                    val selected = edit.element
                    if (selected !== popoverElement) return
                    selected.resizeFromWidth(progress + 40, edit.width, edit.height)
                    sizeValueLabel.text = "${context.getString(R.string.crown_popover_size)}: ${selected.getElementWidth()}×${selected.getElementHeight()}"
                    repositionContextualBar()
                    if (tracking == null) savePopoverEdit(edit)
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    val edit = tracking
                    tracking = null
                    edit?.let(::savePopoverEdit)
                }
            })
        }
        sizePopover.addView(sizeSeekBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4); bottomMargin = dp(8) })

        // Row 2: Corner presets (Sharp / Soft / Round)
        cornerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cornerLabel = TextView(context).apply {
            text = context.getString(R.string.crown_popover_radius)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(color(R.color.crown_text_secondary))
        }
        cornerRow.addView(cornerLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val presets = listOf(
            0 to R.string.crown_radius_sharp,
            1 to R.string.crown_radius_pill,
            2 to R.string.crown_radius_round
        )
        for ((presetId, resId) in presets) {
            val chip = createTextChip(context.getString(resId)) {
                val selected = elementController.getSelectedElement() ?: return@createTextChip
                val before = elementController.captureSnapshot(selected)
                selected.setRoundedPreset(presetId)
                selected.save()
                elementController.commitElementChange(selected, before)
                updateTopBarStates()
            }
            cornerRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4) })
        }
        sizePopover.addView(cornerRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // Row 3: Opacity
        opacityValueLabel = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(color(R.color.crown_text_primary))
            setTypeface(typeface, Typeface.BOLD)
        }
        sizePopover.addView(opacityValueLabel)

        opacitySeekBar = SeekBar(context).apply {
            max = 90
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var tracking: ElementEdit? = null
                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    tracking = capturePopoverEdit()
                }

                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updatingSliderProgrammatically) return
                    val edit = tracking ?: capturePopoverEdit() ?: return
                    val selected = edit.element
                    if (selected !== popoverElement) return
                    val percent = (progress + 10).coerceIn(10, 100)
                    selected.setOverallOpacityPercent(percent)
                    opacityValueLabel.text = "${context.getString(R.string.crown_popover_opacity)}: $percent%"
                    if (tracking == null) savePopoverEdit(edit)
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    val edit = tracking
                    tracking = null
                    edit?.let(::savePopoverEdit)
                }
            })
        }
        sizePopover.addView(opacitySeekBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        val params = FrameLayout.LayoutParams(
            dp(264),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        overlayRoot.addView(sizePopover, params)
    }

    private fun toggleSizePopover() {
        val selected = elementController.getSelectedElement() ?: return
        val show = !sizePopoverVisible
        dismissPopovers()
        if (show) {
            sizePopoverVisible = true
            popoverElement = selected
            updatingSliderProgrammatically = true
            val w = selected.getElementWidth()
            val h = selected.getElementHeight()
            sizeSeekBar.max = (selected.getSliderWidthLimit(w, h) - 40).coerceAtLeast(0)
            sizeValueLabel.text = "${context.getString(R.string.crown_popover_size)}: ${w}×${h}"
            sizeSeekBar.progress = (w - 40).coerceIn(0, sizeSeekBar.max)
            aspectLockBtn.setBackgroundResource(
                if (selected.isAspectRatioLocked()) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
            )
            cornerRow.visibility = if (selected.getCrownStyle()?.radius != null) View.VISIBLE else View.GONE
            val opacity = selected.getOverallOpacityPercent() ?: 85
            opacityValueLabel.text = "${context.getString(R.string.crown_popover_opacity)}: $opacity%"
            opacitySeekBar.progress = (opacity - 10).coerceIn(0, opacitySeekBar.max)
            updatingSliderProgrammatically = false

            sizePopover.visibility = View.VISIBLE
            contextualBar.visibility = View.GONE
            focusPopover(sizePopover, ctxSizeBtn)
            overlayRoot.post { repositionSizePopover() }
        }
        updateTopBarStates()
    }

    private fun buildThemePopover() {
        themePopover = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.crown_floating_bar_bg)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            elevation = dp(12).toFloat()
            isClickable = true
        }

        val header = TextView(context).apply {
            text = context.getString(R.string.crown_theme_section)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.crown_text_primary))
        }
        themePopover.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        // Let the last row use the available width for longer preset names.
        val themes = CrownMaterialTheme.values()
        val columns = 3
        for (rowStart in themes.indices step columns) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (idx in rowStart until minOf(rowStart + columns, themes.size)) {
                val theme = themes[idx]
                val chip = createTextChip(context.getString(theme.labelRes)) {
                    elementController.applyMaterialThemeToAll(theme)
                    syncThemePopover()
                }.apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                themeChipMap[theme] = chip
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
                row.addView(chip, lp)
            }
            themePopover.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
        }

        // Screen auto-color button
        val autoColorBtn = createIconTextChip(
            R.drawable.phc_action_auto_color,
            context.getString(R.string.crown_auto_color_all_action),
            false
        ) {
            dismissPopovers()
            elementController.applyCrownAutoColorsToAllFromToolbar()
        }
        themePopover.addView(autoColorBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        upgradeClassicChip = createTextChip(context.getString(R.string.crown_theme_upgrade_classic)) {
            dismissPopovers()
            elementController.upgradeClassicElements()
        }
        themePopover.addView(upgradeClassicChip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // Idle fade toggle row
        idleFadeSwitch = SwitchCompat(context).apply {
            AppSwitchStyle.apply(this)
            setOnCheckedChangeListener { _, isChecked ->
                elementController.setIdleFadeEnabled(isChecked)
            }
        }
        themePopover.addView(
            createToggleRow(context.getString(R.string.crown_idle_fade_switch), idleFadeSwitch),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(4) }
        )

        // Safe area toggle row
        safeAreaSwitch = SwitchCompat(context).apply {
            AppSwitchStyle.apply(this)
            setOnCheckedChangeListener { _, isChecked ->
                elementController.setSafeAreaEnabled(isChecked)
            }
        }
        themePopover.addView(
            createToggleRow(context.getString(R.string.crown_safe_area_switch), safeAreaSwitch),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        themePopoverScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            addView(themePopover)
        }
        val availableHeight = context.resources.displayMetrics.heightPixels - dp(90)
        val popoverHeight = maxOf(dp(200), minOf(availableHeight, dp(380)))
        val params = FrameLayout.LayoutParams(
            dp(268),
            popoverHeight,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = dp(62)
        }
        overlayRoot.addView(themePopoverScroll, params)
    }

    private fun buildIconPopover() {
        iconPopover = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.crown_floating_bar_bg)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            elevation = dp(12).toFloat()
            visibility = View.GONE
            isClickable = true
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(createTextChip(context.getString(R.string.crown_back)) {
            dismissPopovers()
            refresh()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) })
        headerRow.addView(TextView(context).apply {
            text = context.getString(R.string.crown_icon_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.crown_text_primary))
        })
        iconPopover.addView(headerRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modes = listOf(
            Element.CROWN_CONTENT_MODE_TEXT to R.string.crown_content_mode_text,
            Element.CROWN_CONTENT_MODE_ICON to R.string.crown_content_mode_icon,
            Element.CROWN_CONTENT_MODE_ICON_TEXT to R.string.crown_content_mode_icon_text
        )
        for ((mode, labelRes) in modes) {
            val chip = createTextChip(context.getString(labelRes)) {
                val selected = elementController.getSelectedElement() ?: return@createTextChip
                val before = elementController.captureSnapshot(selected)
                selected.setCrownContentMode(mode)
                elementController.commitElementChange(selected, before)
                syncIconPopover()
            }
            iconModeChips[mode] = chip
            modeRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4) })
        }
        iconPopover.addView(modeRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (rowIcons in CrownSurfaceRenderer.ALL_ICONS.chunked(6)) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (icon in rowIcons) {
                row.addView(IconChipView(icon), LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginEnd = dp(4)
                    bottomMargin = dp(4)
                })
            }
            grid.addView(row)
        }
        val scroller = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(grid)
        }
        iconPopover.addView(scroller, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(152)
        ))

        val params = FrameLayout.LayoutParams(
            dp(300),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        overlayRoot.addView(iconPopover, params)
    }

    private fun repositionIconPopover() {
        val selected = elementController.getSelectedElement() ?: return
        val hostW = overlayRoot.width
        val hostH = overlayRoot.height
        if (hostW <= 0 || hostH <= 0) return
        iconPopover.measure(
            View.MeasureSpec.makeMeasureSpec(dp(300), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(hostH, View.MeasureSpec.AT_MOST)
        )
        val popW = iconPopover.measuredWidth
        val popH = iconPopover.measuredHeight
        val topSafe = topMiniBar.height.coerceAtLeast(dp(44)) + dp(16)
        val elCenterX = selected.x + selected.width * 0.5f
        val preferredLeft = if (elCenterX > hostW * 0.5f) {
            (selected.x - popW - dp(12)).roundToInt()
        } else {
            (selected.x + selected.width + dp(12)).roundToInt()
        }
        val left = preferredLeft.coerceIn(dp(12), (hostW - popW - dp(12)).coerceAtLeast(dp(12)))
        val top = (selected.y + selected.height * 0.5f - popH * 0.5f)
            .roundToInt()
            .coerceIn(topSafe, (hostH - popH - dp(14)).coerceAtLeast(topSafe))
        val lp = iconPopover.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = left
        lp.topMargin = top
        iconPopover.layoutParams = lp
    }

    fun showIconPicker() {
        if (elementController.getMode() != ElementController.Mode.Edit) return
        if (elementController.getSelectedElement()?.supportsCrownIcon() != true) return
        if (!iconPopoverVisible) {
            toggleIconPopover()
        } else {
            syncIconPopover()
        }
    }

    private fun toggleIconPopover() {
        val selected = elementController.getSelectedElement() ?: return
        val opener = overlayRoot.rootView.findFocus()?.takeIf { elementController.isInfoPageVisible() }
            ?: ctxIconBtn
        val show = !iconPopoverVisible
        dismissPopovers()
        if (show) {
            popoverElement = selected
            iconPopoverVisible = true
            syncIconPopover()
            iconPopover.visibility = View.VISIBLE
            contextualBar.visibility = View.GONE
            focusPopover(iconPopover, opener)
            overlayRoot.post { repositionIconPopover() }
        }
        updateTopBarStates()
    }

    private fun syncIconPopover() {
        val selected = elementController.getSelectedElement() ?: return
        val mode = selected.crownContentMode()
        for ((chipMode, chip) in iconModeChips) {
            val active = chipMode == mode ||
                (mode == Element.CROWN_CONTENT_MODE_AUTO && chipMode == Element.CROWN_CONTENT_MODE_ICON_TEXT)
            chip.setBackgroundResource(
                if (active) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
            )
        }
    }

    private inner class IconChipView(private val icon: String) : View(context) {
        init {
            setBackgroundResource(R.drawable.crown_chip_bg)
            contentDescription = icon.replace('_', ' ')
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val selected = elementController.getSelectedElement() ?: return@setOnClickListener
                val before = elementController.captureSnapshot(selected)
                selected.setCrownIcon(icon)
                if (selected.crownContentMode() == Element.CROWN_CONTENT_MODE_AUTO) {
                    selected.setCrownContentMode(Element.CROWN_CONTENT_MODE_ICON_TEXT)
                }
                elementController.commitElementChange(selected, before)
                syncIconPopover()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val density = resources.displayMetrics.density
            elementController.surfaceRenderer.drawIcon(
                canvas, icon, width / 2f, height / 2f,
                minOf(width, height).toFloat(), density, color(R.color.crown_text_primary)
            )
        }
    }

    private fun toggleThemePopover() {
        val show = !themePopoverVisible
        dismissPopovers()
        if (show) {
            themePopoverVisible = true
            syncThemePopover()
            themePopoverScroll.visibility = View.VISIBLE
            focusPopover(themePopoverScroll, themeChip)
        }
        updateTopBarStates()
    }

    private fun syncThemePopover() {
        val activeTheme = elementController.materialTheme
        for ((theme, chip) in themeChipMap) {
            chip.setBackgroundResource(
                if (theme == activeTheme) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg
            )
        }
        idleFadeSwitch.setOnCheckedChangeListener(null)
        idleFadeSwitch.isChecked = CrownMaterialTheme.isIdleFadeEnabled(context)
        idleFadeSwitch.setOnCheckedChangeListener { _, isChecked ->
            elementController.setIdleFadeEnabled(isChecked)
        }
        safeAreaSwitch.setOnCheckedChangeListener(null)
        safeAreaSwitch.isChecked = CrownMaterialTheme.isSafeAreaEnabled(context)
        safeAreaSwitch.setOnCheckedChangeListener { _, isChecked ->
            elementController.setSafeAreaEnabled(isChecked)
        }
        upgradeClassicChip.visibility = if (elementController.hasClassicElements()) View.VISIBLE else View.GONE
    }

    private fun buildQuickBindBar() {
        val barView = quickBindBar.view
        barView.visibility = View.GONE
        barView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val sizeChanged = (right - left) != (oldRight - oldLeft) ||
                (bottom - top) != (oldBottom - oldTop)
            if (sizeChanged) scheduleQuickBindBarPosition()
        }
        overlayRoot.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val sizeChanged = (right - left) != (oldRight - oldLeft) ||
                (bottom - top) != (oldBottom - oldTop)
            if (sizeChanged) scheduleQuickBindBarPosition()
        }
        overlayRoot.addView(
            barView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )
    }

    private fun scheduleQuickBindBarPosition() {
        if (quickBindPositionScheduled) return
        quickBindPositionScheduled = true
        overlayRoot.post {
            quickBindPositionScheduled = false
            positionQuickBindBar()
        }
    }

    private fun positionQuickBindBar() {
        if (quickBindPositioning) return
        val barView = quickBindBar.view
        if (barView.visibility != View.VISIBLE) return
        if (elementController.getMode() != ElementController.Mode.Edit || isDraggingElement) return
        if (elementController.isPlaytestMode()) return
        val hostWidth = overlayRoot.width
        val hostHeight = overlayRoot.height
        if (hostWidth <= 0 || hostHeight <= 0) return
        val selected = elementController.getSelectedElement()
        val signature = QuickBindPositionSignature(
            elementId = selected?.elementId,
            elementX = selected?.x ?: 0f,
            elementY = selected?.y ?: 0f,
            elementWidth = selected?.width ?: 0,
            elementHeight = selected?.height ?: 0,
            hostWidth = hostWidth,
            hostHeight = hostHeight,
            barWidth = barView.width,
            barHeight = barView.height
        )
        if (!quickBindPositionForce && signature == lastQuickBindPositionSignature) return
        quickBindPositionForce = false
        lastQuickBindPositionSignature = signature
        quickBindPositioning = true
        try {
            quickBindBar.position(overlayRoot, selected)
        } finally {
            quickBindPositioning = false
        }
    }

    private fun showUnifiedActionPicker() {
        val selected = elementController.getSelectedElement() ?: run {
            elementController.showToast(context.getString(R.string.crown_bind_hint))
            return
        }
        if (!selected.supportsPrimaryKeyBinding()) {
            elementController.showToast(context.getString(R.string.crown_bind_unsupported))
            return
        }
        dismissPopovers()
        elementController.openQuickKeyPicker(selected)
    }

    private fun buildPlaytestHud() {
        playtestOverlay = FrameLayout(context).apply {
            visibility = View.GONE
            isClickable = false
        }

        val topLeft = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.crown_floating_bar_bg)
            setPadding(dp(10), dp(5), dp(8), dp(5))
            elevation = dp(8).toFloat()
        }
        val liveDot = TextView(context).apply {
            text = "●"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(color(R.color.ui_shell_accent))
        }
        val liveLabel = TextView(context).apply {
            text = context.getString(R.string.crown_playtest_active)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.crown_text_primary))
            setPadding(dp(4), 0, dp(10), 0)
        }
        val exitButton = createTextChip(context.getString(R.string.crown_playtest_exit)) {
            elementController.exitPlaytest()
        }
        topLeft.addView(liveDot)
        topLeft.addView(liveLabel)
        topLeft.addView(exitButton)
        playtestOverlay.addView(topLeft, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply {
            leftMargin = dp(12)
            topMargin = dp(12)
        })

        val noWriteChip = TextView(context).apply {
            text = context.getString(R.string.crown_playtest_no_write)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(color(R.color.crown_text_secondary))
            setBackgroundResource(R.drawable.crown_floating_bar_bg)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        playtestOverlay.addView(noWriteChip, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = dp(12)
            rightMargin = dp(12)
        })

        overlayRoot.addView(playtestOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
    }

    private fun setTopBarCollapsed(collapsed: Boolean) {
        topBarCollapsed = collapsed
        if (::topHandle.isInitialized) {
            topHandle.contentDescription = context.getString(
                if (collapsed) R.string.crown_expand_toolbar else R.string.crown_collapse_toolbar
            )
        }
        if (!::topBarScroller.isInitialized || !::topMiniBar.isInitialized) return
        val inspectorOpen = elementController.isInfoPageVisible()
        val showTop = CrownWorkbenchLayout.topBarVisible(inspectorOpen)
        topBarScroller.visibility = if (showTop) View.VISIBLE else View.GONE
        if (showTop) {
            val target = CrownWorkbenchLayout.collapsedTranslationY(collapsed, topBarScroller.height)
            topBarScroller.animate().cancel()
            topBarScroller.animate().translationY(target).setDuration(180).start()
        }
        if (::topPeek.isInitialized) {
            topPeek.visibility = if (CrownWorkbenchLayout.peekVisible(collapsed, inspectorOpen)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
    }

    // --- Small view factory helpers ---

    private fun createTextChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.crown_text_primary))
            setBackgroundResource(R.drawable.crown_chip_bg)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            maxLines = 1
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun createIconTextChip(iconRes: Int, label: String, accentBg: Boolean, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundResource(if (accentBg) R.drawable.crown_chip_selected_bg else R.drawable.crown_chip_bg)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            isFocusable = true
            val icon = ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(color(R.color.crown_text_primary))
            }
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.crown_text_primary))
                maxLines = 1
            }
            addView(icon, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(4) })
            addView(tv)
            setOnClickListener { onClick() }
        }
    }

    private fun createSquareIconButton(iconRes: Int, desc: String, onClick: () -> Unit): ImageView {
        return ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(color(R.color.crown_text_primary))
            setBackgroundResource(R.drawable.crown_chip_bg)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun createToggleRow(label: String, toggle: SwitchCompat): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { toggle.isChecked = !toggle.isChecked }
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(R.color.crown_text_primary))
            }
            toggle.minimumWidth = dp(56)
            toggle.minimumHeight = dp(40)
            addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(toggle)
        }
    }

    private fun compactTopChip(view: View) {
        if (view is TextView) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            view.setPadding(dp(8), dp(5), dp(8), dp(5))
        } else if (view is ViewGroup) {
            view.setPadding(dp(8), dp(5), dp(8), dp(5))
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child is TextView) {
                    child.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                } else if (child is ImageView) {
                    child.layoutParams = child.layoutParams.apply {
                        width = dp(13)
                        height = dp(13)
                    }
                }
            }
        }
    }

    private fun compactTopChipParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(4) }

    private fun compactTopIconParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) }

    private fun chipMarginParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(5) }
    }

    private fun iconBtnParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(5) }
    }

    private fun color(resId: Int): Int {
        return context.resources.getColor(resId)
    }

    private fun dp(value: Int): Int {
        return (value * context.resources.displayMetrics.density).roundToInt()
    }

    private companion object {
        const val TOP_BAR_BG_ALPHA = 202
        const val SIDE_BAR_BG_ALPHA = 202
    }
}
