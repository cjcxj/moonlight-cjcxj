package com.limelight.binding.input.advance_setting.element

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.limelight.ui.UiDismissKeyHandler

/**
 * §20.4 Editor for action sets and action layers.
 *
 * A standalone dark dialog owned by the edit toolbar. All model mutations go through
 * [ElementController.contexts] and save immediately; runtime state is only touched by
 * the explicit set switch / layer hold / layer lock controls.
 */
internal class CrownContextsPanel(
    private val context: Context,
    private val controller: ElementController
) {
    private data class LayerRuntimeRow(
        val statusView: TextView,
        val lockButton: TextView
    )

    private data class EffectiveInfo(
        val value: String,
        val source: String,
        val color: Int
    )

    private var dialog: Dialog? = null
    private var popup: Dialog? = null
    private var rootHost: FrameLayout? = null
    private var alive = false
    private var pickerSequence = 0L
    private var pickerOpen = false

    private var selectedElementId: Long? = null
    private var selectedSlot: String? = null
    private var editingLayerId: String = ""
    private var message: String? = null
    private var messageIsError = false
    private var narrow = false

    private var savedLeftScroll = 0
    private var savedRightScroll = 0
    private var savedSingleScroll = 0
    private var leftScroll: ScrollView? = null
    private var rightScroll: ScrollView? = null
    private var singleScroll: ScrollView? = null

    private var headerSubtitle: TextView? = null
    private var effectiveValueView: TextView? = null
    private var effectiveSourceView: TextView? = null
    private var previewNoteView: TextView? = null
    private val layerRows = LinkedHashMap<String, LayerRuntimeRow>()
    private val holdOwners = LinkedHashMap<Any, String>()
    private var supportedElements: List<Element> = emptyList()
    private var cachedOriginals: Map<Long, Map<String, CrownOverride>> = emptyMap()
    private var buttonNames: Map<Long, String> = emptyMap()

    // --- Public lifecycle -------------------------------------------------------

    fun show() {
        if (dialog?.isShowing == true) {
            render()
            return
        }
        if (!controller.isContextEditing()) {
            controller.showToast("请先进入编辑模式再管理动作集")
            return
        }
        alive = true
        pickerOpen = false
        editingLayerId = ""
        message = null
        messageIsError = false
        savedLeftScroll = 0
        savedRightScroll = 0
        savedSingleScroll = 0
        holdOwners.clear()
        layerRows.clear()

        val elements = editableElements()
        supportedElements = elements
        cachedOriginals = controller.contexts.originals()
        buttonNames = controller.contextButtonNames()
        val selected = controller.getSelectedElement()
        selectedElementId = selected?.elementId?.takeIf { id -> elements.any { it.elementId == id } }
            ?: elements.firstOrNull()?.elementId
        selectedSlot = null

        val host = FrameLayout(context).apply {
            background = CrownContextPanelUi.rounded(
                context,
                CrownContextPanelUi.PANEL_BG,
                CrownContextPanelUi.BORDER_STRONG,
                18
            )
            isClickable = true
        }
        rootHost = host

        val panel = Dialog(context)
        panel.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        panel.setContentView(host)
        panel.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        panel.window?.setDimAmount(0.62f)
        panel.setCancelable(true)
        panel.setCanceledOnTouchOutside(true)
        panel.setOnKeyListener { _, keyCode, event ->
            if (pickerOpen || CrownUnifiedActionPicker.isShowing()) {
                UiDismissKeyHandler.handle(event.action, keyCode) {
                    pickerOpen = false
                    CrownUnifiedActionPicker.dismiss()
                }
            } else {
                UiDismissKeyHandler.handle(event.action, keyCode) { dismiss() }
            }
        }
        panel.setOnDismissListener { handleDialogDismissed(panel) }
        dialog = panel
        panel.show()
        applyWindowSize(panel)
        render()
    }

    fun dismiss() {
        val panel = dialog ?: return
        if (panel.isShowing) {
            cleanup()
            try {
                panel.dismiss()
            } catch (_: IllegalArgumentException) {
                // Window already detached by the activity while leaving edit mode.
            }
        } else {
            cleanup()
        }
    }

    fun isShowing(): Boolean = alive && dialog?.isShowing == true

    private fun handleDialogDismissed(which: Dialog) {
        if (dialog === which) cleanup()
    }

    private fun cleanup() {
        alive = false
        popup?.dismiss()
        popup = null
        pickerSequence++
        pickerOpen = false
        val pending = holdOwners.entries.toList()
        holdOwners.clear()
        for ((owner, layerId) in pending) {
            controller.contexts.hold(layerId, owner, false)
        }
        CrownUnifiedActionPicker.dismiss()
        dialog = null
        rootHost = null
        leftScroll = null
        rightScroll = null
        singleScroll = null
        headerSubtitle = null
        effectiveValueView = null
        effectiveSourceView = null
        previewNoteView = null
        layerRows.clear()
    }

    private fun applyWindowSize(panel: Dialog) {
        val metrics = context.resources.displayMetrics
        val maxWidth = minOf(dp(720), (metrics.widthPixels - dp(16)).coerceAtLeast(dp(240)))
        val maxHeight = minOf(dp(660), (metrics.heightPixels - dp(16)).coerceAtLeast(dp(240)))
        val window = panel.window ?: return
        window.setGravity(Gravity.CENTER)
        window.setLayout(maxWidth, maxHeight)
    }

    // --- State helpers ----------------------------------------------------------

    private fun dp(value: Int): Int = CrownContextPanelUi.dp(context, value)

    private fun accent(): Int = CrownContextPanelUi.accent(context)

    private fun editableElements(): List<Element> =
        controller.elements.filter { it.elementId != null && contextSlots(it).isNotEmpty() }

    private fun defaultSlot(slots: Map<String, String>): String? {
        if (Element.COLUMN_STRING_ELEMENT_VALUE in slots) return Element.COLUMN_STRING_ELEMENT_VALUE
        return slots.keys.firstOrNull()
    }

    private fun normalizeSelection(session: CrownContextSession) {
        val elements = editableElements()
        supportedElements = elements
        if (selectedElementId == null || elements.none { it.elementId == selectedElementId }) {
            val preferred = controller.getSelectedElement()?.elementId
                ?.takeIf { id -> elements.any { it.elementId == id } }
            selectedElementId = preferred ?: elements.firstOrNull()?.elementId
            selectedSlot = null
        }
        val element = elements.firstOrNull { it.elementId == selectedElementId }
        if (element == null) {
            selectedElementId = null
            selectedSlot = null
        } else {
            val slots = contextSlots(element)
            if (selectedSlot == null || selectedSlot !in slots) {
                selectedSlot = defaultSlot(slots)
            }
        }
        val set = session.model.sets.firstOrNull { it.id == session.setId }
            ?: session.model.sets.firstOrNull()
        if (set == null || (editingLayerId.isNotEmpty() && set.layers.none { it.id == editingLayerId })) {
            editingLayerId = ""
        }
    }

    private fun elementLabel(element: Element): String {
        val title = when (element) {
            is DigitalCommonButton -> "普通按键"
            is DigitalCombineButton -> "组合键"
            is DigitalSwitchButton -> "开关按键"
            is DigitalMovableButton -> "移动按键"
            is DigitalPad -> "方向键"
            is DigitalStick -> "数字摇杆"
            is AnalogStick -> "模拟摇杆"
            is InvisibleAnalogStick -> "隐形模拟摇杆"
            is InvisibleDigitalStick -> "隐形数字摇杆"
            is WheelPad -> "轮盘"
            is GroupButton -> "分组"
            is SimplifyPerformance -> "性能简化键"
            else -> element.getCrownInspectorTitle().trim().ifBlank { "控件" }
        }
        val name = buttonNames[element.elementId] ?: title
        val number = supportedElements.indexOf(element) + 1
        return "$number · $name"
    }

    private fun layerName(set: CrownSet?, layerId: String): String {
        if (layerId.isEmpty()) return "基础层"
        return set?.layers?.firstOrNull { it.id == layerId }?.name ?: "已删除层"
    }

    private fun findLayerName(layerId: String): String? {
        val session = controller.contexts
        val current = session.model.sets.firstOrNull { it.id == session.setId }
        return current?.layers?.firstOrNull { it.id == layerId }?.name
            ?: session.model.sets.asSequence().flatMap { it.layers.asSequence() }
                .firstOrNull { it.id == layerId }?.name
    }

    private fun displayOverride(
        set: CrownSet?,
        override: CrownOverride,
        includeTag: Boolean = false
    ): String {
        val tag = override.tag
        val base = when {
            tag == "null" -> "禁用"
            tag.startsWith("@set:") -> {
                val id = tag.removePrefix("@set:")
                val name = controller.contexts.model.sets.firstOrNull { it.id == id }?.name
                "切换动作集：${name ?: "已删除($id)"}"
            }
            tag.startsWith("@hold:") -> {
                val id = tag.removePrefix("@hold:")
                "按住层：${findLayerName(id) ?: "已删除($id)"}"
            }
            tag.startsWith("@toggle:") -> {
                val id = tag.removePrefix("@toggle:")
                "锁定层：${findLayerName(id) ?: "已删除($id)"}"
            }
            CrownBindingActions.isRetiredLayerTag(tag) -> "已停用动作"
            tag.startsWith(CrownBindingActions.MACRO_PREFIX) -> {
                val macro = CrownBindingActions.parseMacro(tag)
                if (macro.isValid) {
                    buildString {
                        append("宏动作（").append(macro.steps.size).append(" 步")
                        if (macro.repeat) append(" · 循环")
                        if (macro.hold) append(" · 持续按住")
                        append("）")
                    }
                } else {
                    "宏动作"
                }
            }
            else -> {
                val storedLabel = override.label.trim()
                if (storedLabel.isNotEmpty() && storedLabel != tag) {
                    storedLabel
                } else {
                    val keyName = controller.contextKeyName(tag).trim()
                    keyName.ifBlank { tag }
                }
            }
        }
        val showTag = includeTag && tag != "null" && !tag.startsWith('@') &&
            !tag.startsWith(CrownBindingActions.MACRO_PREFIX)
        return if (showTag) "$base（$tag）" else base
    }

    private fun originalValue(set: CrownSet?, original: CrownOverride?): String {
        if (original == null || original.tag == "null" || original.tag.isBlank()) return "未绑定"
        return displayOverride(set, original, includeTag = true)
    }

    private fun effectiveInfo(
        set: CrownSet?,
        model: CrownContexts,
        elementId: Long,
        setId: String,
        active: List<String>,
        slot: String,
        override: CrownOverride?,
        original: CrownOverride?
    ): EffectiveInfo {
        var hitLayerId: String? = null
        if (override != null) {
            val validLayers = set?.layers?.mapTo(HashSet()) { it.id }.orEmpty()
            for (layerId in active.asReversed()) {
                if (layerId.isEmpty() || layerId !in validLayers) continue
                if (model.get(elementId, setId, layerId, slot) != null) {
                    hitLayerId = layerId
                    break
                }
            }
            if (hitLayerId == null && model.get(elementId, setId, "", slot) != null) {
                hitLayerId = ""
            }
        }
        val source = when {
            override == null -> "原绑定"
            hitLayerId == "" -> "基础层"
            hitLayerId != null -> "层「${layerName(set, hitLayerId)}」"
            else -> "当前集"
        }
        return when {
            override == null -> {
                if (original == null || original.tag == "null" || original.tag.isBlank()) {
                    EffectiveInfo("未绑定", "原绑定（未设置）", CrownContextPanelUi.TEXT_SECONDARY)
                } else {
                    EffectiveInfo(
                        displayOverride(set, original, includeTag = true),
                        "原绑定",
                        CrownContextPanelUi.TEXT_PRIMARY
                    )
                }
            }
            override.tag == "null" -> EffectiveInfo(
                "禁用（阻断下层）",
                source,
                CrownContextPanelUi.DANGER
            )
            else -> EffectiveInfo(
                displayOverride(set, override, includeTag = true),
                source,
                accent()
            )
        }
    }

    // --- Rendering --------------------------------------------------------------

    private fun render() {
        val panel = dialog ?: return
        val host = rootHost ?: return
        if (!alive) return
        leftScroll?.let { savedLeftScroll = it.scrollY }
        rightScroll?.let { savedRightScroll = it.scrollY }
        singleScroll?.let { savedSingleScroll = it.scrollY }
        if (panel.isShowing) applyWindowSize(panel)

        host.removeAllViews()
        layerRows.clear()
        headerSubtitle = null
        effectiveValueView = null
        effectiveSourceView = null
        previewNoteView = null
        leftScroll = null
        rightScroll = null
        singleScroll = null

        val session = controller.contexts
        val model = session.model
        normalizeSelection(session)
        val currentSet = model.sets.firstOrNull { it.id == session.setId } ?: model.sets.firstOrNull()

        val metrics = context.resources.displayMetrics
        val maxWidth = minOf(dp(720), (metrics.widthPixels - dp(16)).coerceAtLeast(dp(240)))
        narrow = maxWidth < dp(560)

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        outer.addView(buildHeader(session, currentSet), matchWrap())
        message?.let { bannerText ->
            outer.addView(buildMessageBanner(bannerText, messageIsError), matchWrap(dp(6)))
        }

        val leftSection = buildLeftSection(session, model, currentSet)
        val rightSection = buildRightSection(session, model, currentSet)

        if (narrow) {
            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            }
            val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            column.addView(leftSection, matchWrap())
            column.addView(View(context), LinearLayout.LayoutParams(1, dp(12)))
            column.addView(rightSection, matchWrap())
            scroll.addView(
                column,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            outer.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(8)
                }
            )
            singleScroll = scroll
        } else {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val leftWidth = minOf(dp(242), (maxWidth * 36 / 100).coerceAtLeast(dp(196)))
            val left = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                isFillViewport = true
            }
            val leftContent = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            leftContent.addView(leftSection, matchWrap())
            left.addView(
                leftContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            row.addView(left, LinearLayout.LayoutParams(leftWidth, ViewGroup.LayoutParams.MATCH_PARENT))

            row.addView(View(context), LinearLayout.LayoutParams(dp(10), 1))

            val right = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                isFillViewport = true
            }
            val rightContent = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            rightContent.addView(rightSection, matchWrap())
            right.addView(
                rightContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            row.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            outer.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(8)
                }
            )
            leftScroll = left
            rightScroll = right
        }

        host.addView(
            outer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        refreshRuntimeIndicators()
        host.post {
            if (!alive) return@post
            leftScroll?.scrollTo(0, savedLeftScroll)
            rightScroll?.scrollTo(0, savedRightScroll)
            singleScroll?.scrollTo(0, savedSingleScroll)
        }
    }

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            if (topMargin != 0) this.topMargin = topMargin
        }
    }

    private fun buildHeader(session: CrownContextSession, currentSet: CrownSet?): LinearLayout {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(CrownContextPanelUi.text(context, "动作集与动作层", 16.5f, CrownContextPanelUi.TEXT_PRIMARY, true))
        val subtitle = CrownContextPanelUi.text(context, headerStatusText(session, currentSet), 10.5f, CrownContextPanelUi.TEXT_SECONDARY)
        subtitle.maxLines = 1
        subtitle.ellipsize = TextUtils.TruncateAt.END
        headerSubtitle = subtitle
        column.addView(
            subtitle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        )
        header.addView(
            column,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val close = CrownContextPanelUi.button(
            context,
            "关闭",
            CrownContextPanelUi.ButtonStyle.OUTLINE,
            "关闭动作集面板",
            38,
            12f
        )
        close.setOnClickListener {
            if (alive) dismiss()
        }
        header.addView(
            close,
            LinearLayout.LayoutParams(dp(62), dp(38)).apply { marginStart = dp(10) }
        )
        return header
    }

    private fun headerStatusText(session: CrownContextSession, currentSet: CrownSet?): String {
        val activeNames = session.activeLayers.mapNotNull { id ->
            currentSet?.layers?.firstOrNull { it.id == id }?.name
        }
        val activeText = if (activeNames.isEmpty()) "无" else activeNames.joinToString(" + ")
        return "当前集：${currentSet?.name ?: "—"} · 激活层：$activeText · 编辑：${
            layerName(currentSet, editingLayerId)
        }"
    }

    private fun buildMessageBanner(value: String, error: Boolean): TextView {
        return TextView(context).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (error) CrownContextPanelUi.DANGER else CrownContextPanelUi.TEXT_PRIMARY)
            includeFontPadding = false
            setLineSpacing(0f, 1.1f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = CrownContextPanelUi.rounded(
                context,
                if (error) CrownContextPanelUi.DANGER_SOFT else CrownContextPanelUi.accentSoft(context),
                if (error) {
                    CrownContextPanelUi.withAlpha(CrownContextPanelUi.DANGER, 0x80)
                } else {
                    CrownContextPanelUi.accentBorder(context)
                },
                10
            )
            contentDescription = value
        }
    }

    // --- Left column: sets and layers -------------------------------------------

    private fun buildLeftSection(
        session: CrownContextSession,
        model: CrownContexts,
        currentSet: CrownSet?
    ): LinearLayout {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val accentColor = accent()

        val setHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        setHeader.addView(
            CrownContextPanelUi.text(context, "动作集", 13.5f, CrownContextPanelUi.TEXT_PRIMARY, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        setHeader.addView(CrownContextPanelUi.text(context, "${model.sets.size}/12", 10.5f, CrownContextPanelUi.TEXT_MUTED))
        root.addView(setHeader, matchWrap())

        val hasBase = model.sets.any { it.id == "base" }
        model.sets.forEachIndexed { index, set ->
            val isCurrent = set.id == session.setId
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(44)
                setPadding(dp(10), dp(6), dp(8), dp(6))
                background = if (isCurrent) {
                    CrownContextPanelUi.selectedBackground(context)
                } else {
                    CrownContextPanelUi.normalBackground(context)
                }
                isClickable = true
                isFocusable = true
                contentDescription = if (isCurrent) {
                    "切换动作集 ${set.name}，当前使用中"
                } else {
                    "切换动作集 ${set.name}"
                }
                setOnClickListener {
                    if (!alive) return@setOnClickListener
                    if (set.id != controller.contexts.setId) {
                        val name = controller.contexts.model.sets.firstOrNull { it.id == set.id }?.name ?: set.name
                        holdOwners.clear()
                        editingLayerId = ""
                        controller.contexts.select(set.id)
                        message = "已切换到动作集「$name」"
                        messageIsError = false
                        render()
                    }
                }
            }
            val textColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val nameView = CrownContextPanelUi.text(context, set.name, 13f, CrownContextPanelUi.TEXT_PRIMARY, true)
            nameView.maxLines = 1
            nameView.ellipsize = TextUtils.TruncateAt.END
            textColumn.addView(nameView)
            val tags = ArrayList<String>()
            if (isCurrent) tags.add("当前使用中") else tags.add("点击切换")
            if (set.id == "base") tags.add("默认")
            else if (!hasBase && index == 0) tags.add("回退首位")
            tags.add("${set.layers.size} 个动作层")
            val meta = CrownContextPanelUi.text(
                context,
                tags.joinToString(" · "),
                10.5f,
                if (isCurrent) accentColor else CrownContextPanelUi.TEXT_SECONDARY,
                isCurrent
            )
            meta.maxLines = 1
            meta.ellipsize = TextUtils.TruncateAt.END
            textColumn.addView(
                meta,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            )
            row.addView(
                textColumn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(
                CrownContextPanelUi.text(
                    context,
                    if (isCurrent) "✓" else "›",
                    14f,
                    if (isCurrent) accentColor else CrownContextPanelUi.TEXT_MUTED,
                    isCurrent
                ),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4) }
            )
            root.addView(row, matchWrap(dp(4)))
        }

        val copy = CrownContextPanelUi.button(
            context,
            "复制新集",
            CrownContextPanelUi.ButtonStyle.OUTLINE,
            "从当前集复制新建动作集",
            38,
            12f
        )
        copy.setOnClickListener {
            if (!alive) return@setOnClickListener
            promptCopySet(currentSet)
        }

        val setActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rename = CrownContextPanelUi.button(
            context,
            "重命名",
            CrownContextPanelUi.ButtonStyle.NORMAL,
            "重命名动作集 ${currentSet?.name.orEmpty()}",
            38,
            11.5f
        )
        rename.setOnClickListener {
            if (!alive) return@setOnClickListener
            promptRenameSet(currentSet)
        }
        val delete = CrownContextPanelUi.button(
            context,
            "删除",
            CrownContextPanelUi.ButtonStyle.DANGER,
            "删除动作集 ${currentSet?.name.orEmpty()}",
            38,
            11.5f
        )
        delete.setOnClickListener {
            if (!alive) return@setOnClickListener
            promptDeleteSet(currentSet)
        }
        setActions.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        setActions.addView(rename, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
        })
        setActions.addView(
            delete,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        )
        root.addView(setActions, matchWrap(dp(5)))

        root.addView(View(context), LinearLayout.LayoutParams(1, dp(12)))

        val layerHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        layerHeader.addView(
            CrownContextPanelUi.text(context, "动作层", 13.5f, CrownContextPanelUi.TEXT_PRIMARY, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(layerHeader, matchWrap())

        val baseEditing = editingLayerId.isEmpty()
        val baseRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = if (baseEditing) {
                CrownContextPanelUi.selectedBackground(context)
            } else {
                CrownContextPanelUi.normalBackground(context)
            }
            isClickable = true
            isFocusable = true
            contentDescription = if (baseEditing) "编辑基础层，当前编辑目标" else "编辑基础层"
            setOnClickListener {
                if (!alive) return@setOnClickListener
                if (editingLayerId.isNotEmpty()) {
                    editingLayerId = ""
                    message = null
                    render()
                }
            }
        }
        val baseColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        baseColumn.addView(CrownContextPanelUi.text(context, "基础层", 12.5f, CrownContextPanelUi.TEXT_PRIMARY, true))
        baseColumn.addView(
            CrownContextPanelUi.text(context, "原绑定 · 始终生效", 10.5f, CrownContextPanelUi.TEXT_SECONDARY),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        )
        baseRow.addView(
            baseColumn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (baseEditing) {
            baseRow.addView(
                CrownContextPanelUi.text(context, "编辑中", 10f, accentColor, true),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4) }
            )
        }
        root.addView(baseRow, matchWrap(dp(5)))

        val layers = currentSet?.layers.orEmpty()
        if (layers.isEmpty()) {
            val empty = CrownContextPanelUi.text(
                context,
                "点「新增层」为部分按键设置第二种用途。",
                10.5f,
                CrownContextPanelUi.TEXT_MUTED
            )
            empty.setLineSpacing(0f, 1.12f)
            root.addView(empty, matchWrap(dp(5)))
        } else {
            for (layer in layers) {
                val editing = editingLayerId == layer.id
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(46)
                    setPadding(dp(4), dp(2), dp(4), dp(2))
                    background = if (editing) {
                        CrownContextPanelUi.selectedBackground(context)
                    } else {
                        CrownContextPanelUi.normalBackground(context)
                    }
                }
                val nameArea = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(40)
                    setPadding(dp(6), 0, dp(4), 0)
                    background = CrownContextPanelUi.stateful(
                        context,
                        Color.TRANSPARENT,
                        Color.parseColor("#22FFFFFF"),
                        null,
                        10,
                        accentColor
                    )
                    isClickable = true
                    isFocusable = true
                    contentDescription = if (editing) "编辑层 ${layer.name}，当前编辑目标" else "编辑层 ${layer.name}"
                    setOnClickListener {
                        if (!alive) return@setOnClickListener
                        if (editingLayerId != layer.id) {
                            editingLayerId = layer.id
                            message = null
                            render()
                        }
                    }
                }
                val nameLine = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val nameView = CrownContextPanelUi.text(context, layer.name, 12.5f, CrownContextPanelUi.TEXT_PRIMARY, true)
                nameView.maxLines = 1
                nameView.ellipsize = TextUtils.TruncateAt.END
                nameLine.addView(
                    nameView,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                if (editing) {
                    nameLine.addView(
                        CrownContextPanelUi.text(context, "编辑中", 9.5f, accentColor, true),
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(3) }
                    )
                }
                nameArea.addView(
                    nameLine,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                val status = CrownContextPanelUi.text(
                    context,
                    "未激活",
                    10.5f,
                    CrownContextPanelUi.TEXT_MUTED
                )
                nameArea.addView(
                    status,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                )
                row.addView(
                    nameArea,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                val holdButton = CrownContextPanelUi.button(
                    context,
                    "按住",
                    CrownContextPanelUi.ButtonStyle.NORMAL,
                    "按住层 ${layer.name}",
                    36,
                    11f,
                    4
                )
                val lockButton = CrownContextPanelUi.button(
                    context,
                    "锁定",
                    CrownContextPanelUi.ButtonStyle.NORMAL,
                    "锁定层 ${layer.name}",
                    36,
                    11f,
                    4
                )
                bindHoldButton(holdButton, layer.id)
                lockButton.setOnClickListener {
                    if (!alive) return@setOnClickListener
                    controller.contexts.toggle(layer.id)
                    refreshRuntimeIndicators()
                }
                row.addView(
                    holdButton,
                    LinearLayout.LayoutParams(dp(48), dp(36)).apply { marginStart = dp(4) }
                )
                row.addView(
                    lockButton,
                    LinearLayout.LayoutParams(dp(48), dp(36)).apply { marginStart = dp(4) }
                )
                layerRows[layer.id] = LayerRuntimeRow(status, lockButton)
                root.addView(row, matchWrap(dp(4)))
            }
        }

        val layerActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val addLayer = CrownContextPanelUi.button(
            context,
            "新增层",
            CrownContextPanelUi.ButtonStyle.OUTLINE,
            "新增动作层",
            38,
            11f,
            2
        )
        addLayer.setOnClickListener {
            if (!alive) return@setOnClickListener
            promptAddLayer(currentSet)
        }
        val renameLayer = CrownContextPanelUi.button(
            context,
            "重命名层",
            CrownContextPanelUi.ButtonStyle.NORMAL,
            "重命名动作层",
            38,
            11f,
            2
        )
        if (editingLayerId.isEmpty()) renameLayer.alpha = 0.45f
        renameLayer.setOnClickListener {
            if (!alive) return@setOnClickListener
            val target = currentLayer(currentSet)
            if (target == null) {
                showBanner("请先选择一个自定义动作层（基础层不可重命名）", true)
                return@setOnClickListener
            }
            promptRenameLayer(currentSet, target)
        }
        val deleteLayer = CrownContextPanelUi.button(
            context,
            "删除层",
            CrownContextPanelUi.ButtonStyle.DANGER,
            "删除动作层",
            38,
            11f,
            2
        )
        if (editingLayerId.isEmpty()) deleteLayer.alpha = 0.45f
        deleteLayer.setOnClickListener {
            if (!alive) return@setOnClickListener
            val target = currentLayer(currentSet)
            if (target == null) {
                showBanner("请先选择一个自定义动作层（基础层不可删除）", true)
                return@setOnClickListener
            }
            promptDeleteLayer(target)
        }
        layerHeader.addView(addLayer, LinearLayout.LayoutParams(dp(80), dp(36)))
        layerActions.addView(
            renameLayer,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        )
        layerActions.addView(
            deleteLayer,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        )
        if (editingLayerId.isNotEmpty()) root.addView(layerActions, matchWrap(dp(6)))

        return root
    }

    private fun currentLayer(set: CrownSet?): CrownLayer? {
        if (editingLayerId.isEmpty()) return null
        return set?.layers?.firstOrNull { it.id == editingLayerId }
    }

    // --- Right column: element / slot / bindings --------------------------------

    private fun buildRightSection(
        session: CrownContextSession,
        model: CrownContexts,
        currentSet: CrownSet?
    ): LinearLayout {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            CrownContextPanelUi.text(context, "按键绑定", 13.5f, CrownContextPanelUi.TEXT_PRIMARY, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(
            CrownContextPanelUi.text(context, "修改自动保存", 10.5f, CrownContextPanelUi.TEXT_MUTED)
        )
        root.addView(header, matchWrap())

        if (supportedElements.isEmpty()) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = CrownContextPanelUi.rounded(
                    context,
                    CrownContextPanelUi.CARD_BG,
                    CrownContextPanelUi.BORDER,
                    12
                )
            }
            card.addView(
                CrownContextPanelUi.text(context, "暂无可配置的按键控件", 13f, CrownContextPanelUi.TEXT_PRIMARY, true)
            )
            val guide = CrownContextPanelUi.text(
                context,
                    "请先在画布上添加按键、方向键或摇杆。",
                11.5f,
                CrownContextPanelUi.TEXT_SECONDARY
            )
            guide.setLineSpacing(0f, 1.15f)
            card.addView(
                guide,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            )
            root.addView(card, matchWrap(dp(8)))
            return root
        }

        val element = supportedElements.firstOrNull { it.elementId == selectedElementId }
            ?: supportedElements.first()
        val slots = contextSlots(element)
        val slot = selectedSlot?.takeIf { it in slots } ?: defaultSlot(slots) ?: return root
        val elementId = element.elementId ?: return root

        // Element selector chips.
        root.addView(sectionLabel("选择控件（${supportedElements.size}）"), matchWrap(dp(6)))
        val elementScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val elementRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        var selectedChip: TextView? = null
        for (item in supportedElements) {
            val id = item.elementId ?: continue
            val label = elementLabel(item)
            val selected = id == elementId
            val chip = CrownContextPanelUi.button(
                context,
                label,
                if (selected) CrownContextPanelUi.ButtonStyle.OUTLINE else CrownContextPanelUi.ButtonStyle.NORMAL,
                "选择控件 $label",
                38,
                11.5f,
                10
            )
            chip.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            if (selected) selectedChip = chip
            chip.setOnClickListener {
                if (!alive) return@setOnClickListener
                if (selectedElementId != id) {
                    selectedElementId = id
                    val newSlots = contextSlots(item)
                    if (selectedSlot == null || selectedSlot !in newSlots) {
                        selectedSlot = defaultSlot(newSlots)
                    }
                    message = null
                    render()
                }
            }
            elementRow.addView(chip)
        }
        elementScroll.addView(
            elementRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(elementScroll, matchWrap(dp(4)))
        selectedChip?.let { chip ->
            elementScroll.post {
                if (alive) {
                    val target = (chip.left - dp(12)).coerceAtLeast(0)
                    elementScroll.smoothScrollTo(target, 0)
                }
            }
        }

        // Slot selector chips.
        if (slots.size > 1) root.addView(sectionLabel("选择槽位"), matchWrap(dp(8)))
        val slotScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val slotRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for ((slotKey, slotLabel) in slots) {
            val selected = slotKey == slot
            val hasOverride = model.get(elementId, session.setId, editingLayerId, slotKey) != null
            val desc = if (hasOverride) "选择槽位 $slotLabel，当前有覆盖" else "选择槽位 $slotLabel"
            val chip = CrownContextPanelUi.button(
                context,
                slotLabel,
                if (selected) CrownContextPanelUi.ButtonStyle.OUTLINE else CrownContextPanelUi.ButtonStyle.NORMAL,
                desc,
                36,
                11.5f,
                10
            )
            chip.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            chip.setOnClickListener {
                if (!alive) return@setOnClickListener
                if (selectedSlot != slotKey) {
                    selectedSlot = slotKey
                    message = null
                    render()
                }
            }
            slotRow.addView(chip)
        }
        slotScroll.addView(
            slotRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        if (slots.size > 1) root.addView(slotScroll, matchWrap(dp(4)))

        // Binding detail card.
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), dp(10), dp(11), dp(10))
            background = CrownContextPanelUi.rounded(
                context,
                CrownContextPanelUi.CARD_BG,
                CrownContextPanelUi.BORDER,
                12
            )
        }
        val slotLabel = slots[slot] ?: slot
        card.addView(
            CrownContextPanelUi.text(context, "${elementLabel(element)} · $slotLabel", 13f, CrownContextPanelUi.TEXT_PRIMARY, true)
        )
        val targetLayerText = if (editingLayerId.isEmpty()) "基础层" else "层「${layerName(currentSet, editingLayerId)}」"
        card.addView(
            CrownContextPanelUi.text(
                context,
                "编辑目标：${currentSet?.name ?: "—"} / $targetLayerText",
                10.5f,
                CrownContextPanelUi.TEXT_MUTED
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        )

        val targetOverride = model.get(elementId, session.setId, editingLayerId, slot)
        val overrideText: String
        val overrideColor: Int
        if (targetOverride == null) {
            overrideText = if (editingLayerId.isEmpty()) "继承原绑定（未覆盖）" else "继承下层（未覆盖）"
            overrideColor = CrownContextPanelUi.TEXT_SECONDARY
        } else if (targetOverride.tag == "null") {
            overrideText = "禁用（阻断下层）"
            overrideColor = CrownContextPanelUi.DANGER
        } else {
            overrideText = "覆盖：" + displayOverride(currentSet, targetOverride, includeTag = true)
            overrideColor = accent()
        }
        addInfoRow(card, "当前覆盖", overrideText, overrideColor)

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val inheritButton = CrownContextPanelUi.button(
            context,
            "设为继承",
            CrownContextPanelUi.ButtonStyle.NORMAL,
            "设为继承（清除当前覆盖）",
            42,
            11.5f,
            4
        )
        inheritButton.setOnClickListener {
            if (!alive) return@setOnClickListener
            val target = currentElement(elementId) ?: return@setOnClickListener
            applyOverride(target, slot, null, "已设为继承")
        }
        val disableButton = CrownContextPanelUi.button(
            context,
            "禁用",
            CrownContextPanelUi.ButtonStyle.DANGER,
            "设为禁用（阻断下层）",
            42,
            11.5f,
            4
        )
        disableButton.setOnClickListener {
            if (!alive) return@setOnClickListener
            val target = currentElement(elementId) ?: return@setOnClickListener
            applyOverride(target, slot, CrownOverride("null", "禁用"), "已设为禁用")
        }
        val rebindButton = CrownContextPanelUi.button(
            context,
            "改绑动作…",
            CrownContextPanelUi.ButtonStyle.ACCENT,
            "改绑动作（打开动作选择器）",
            42,
            11.5f,
            4
        )
        rebindButton.setOnClickListener {
            if (!alive) return@setOnClickListener
            val target = currentElement(elementId) ?: return@setOnClickListener
            openActionPicker(target, slot)
        }
        actionRow.addView(inheritButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actionRow.addView(
            disableButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        )
        actionRow.addView(
            rebindButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        )
        card.addView(actionRow, matchWrap(dp(8)))

        val specialButton = CrownContextPanelUi.button(
            context,
            "切换动作集 / 按住层 / 锁定层…",
            CrownContextPanelUi.ButtonStyle.NORMAL,
            "绑定切集、按住层或锁定层特殊动作",
            36,
            11f,
            4
        )
        specialButton.setOnClickListener {
            if (!alive) return@setOnClickListener
            val target = currentElement(elementId) ?: return@setOnClickListener
            openSpecialMenu(target, slot)
        }
        card.addView(specialButton, matchWrap(dp(5)))

        val original = cachedOriginals[elementId]?.get(slot)
        addInfoRow(card, "原绑定", originalValue(currentSet, original), CrownContextPanelUi.TEXT_PRIMARY)
        effectiveValueView = addInfoRow(card, "最终生效", "—", CrownContextPanelUi.TEXT_PRIMARY)
        effectiveSourceView = addInfoRow(card, "生效来源", "—", CrownContextPanelUi.TEXT_SECONDARY)

        val note = CrownContextPanelUi.text(context, "", 10.5f, CrownContextPanelUi.TEXT_MUTED)
        note.setLineSpacing(0f, 1.12f)
        previewNoteView = note
        card.addView(
            note,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        val hint = CrownContextPanelUi.text(
            context,
            "所有动作集共用画布。详细属性页可修改共享的原绑定。",
            10.5f,
            CrownContextPanelUi.TEXT_MUTED
        )
        hint.setLineSpacing(0f, 1.12f)
        card.addView(
            hint,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )
        root.addView(card, matchWrap(dp(6)))
        return root
    }

    private fun sectionLabel(value: String): TextView {
        return CrownContextPanelUi.text(context, value, 11f, CrownContextPanelUi.TEXT_SECONDARY, true)
    }

    private fun addInfoRow(
        parent: LinearLayout,
        label: String,
        value: String,
        color: Int
    ): TextView {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val labelView = CrownContextPanelUi.text(context, label, 11f, CrownContextPanelUi.TEXT_SECONDARY)
        val valueView = CrownContextPanelUi.text(context, value, 12f, color, true)
        valueView.setLineSpacing(0f, 1.1f)
        row.addView(labelView, LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(valueView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(
            row,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )
        return valueView
    }

    private fun currentElement(elementId: Long): Element? {
        return controller.elements.firstOrNull { it.elementId == elementId && contextSlots(it).isNotEmpty() }
    }

    // --- Runtime state refresh (hold / toggle without rebuilding rows) -----------

    private fun refreshRuntimeIndicators() {
        val session = controller.contexts
        val model = session.model
        val currentSet = model.sets.firstOrNull { it.id == session.setId } ?: model.sets.firstOrNull()
        val activeSet = session.activeLayers.toSet()
        headerSubtitle?.text = headerStatusText(session, currentSet)
        val accentColor = accent()
        for ((layerId, row) in layerRows) {
            val active = layerId in activeSet
            row.statusView.text = if (active) "激活中" else "未激活"
            row.statusView.setTextColor(
                if (active) accentColor else CrownContextPanelUi.TEXT_MUTED
            )
            row.lockButton.background = if (active) {
                CrownContextPanelUi.selectedBackground(context)
            } else {
                CrownContextPanelUi.stateful(
                    context,
                    CrownContextPanelUi.CARD_BG_ALT,
                    CrownContextPanelUi.CARD_PRESSED,
                    CrownContextPanelUi.BORDER,
                    11,
                    null
                )
            }
            row.lockButton.setTextColor(CrownContextPanelUi.TEXT_PRIMARY)
            row.lockButton.alpha = 1f
        }
        updateBindingPreview(session, model, currentSet)
    }

    private fun updateBindingPreview(
        session: CrownContextSession,
        model: CrownContexts,
        currentSet: CrownSet?
    ) {
        val valueView = effectiveValueView ?: return
        val sourceView = effectiveSourceView
        val noteView = previewNoteView
        val id = selectedElementId
        val slot = selectedSlot
        val element = id?.let { currentElement(it) }
        if (id == null || slot == null || element == null || currentSet == null) {
            valueView.text = "—"
            sourceView?.text = "—"
            noteView?.text = ""
            return
        }
        val active = session.activeLayers
        val override = model.resolve(id, session.setId, active, slot)
        val original = cachedOriginals[id]?.get(slot)
        val info = effectiveInfo(currentSet, model, id, session.setId, active, slot, override, original)
        valueView.text = info.value
        valueView.setTextColor(info.color)
        sourceView?.text = info.source
        sourceView?.setTextColor(CrownContextPanelUi.TEXT_SECONDARY)
        val editingActive = editingLayerId.isEmpty() || editingLayerId in active
        noteView?.text = if (editingActive) {
            "点层名编辑绑定，按住或锁定该层可预览效果。"
        } else {
            "「${layerName(currentSet, editingLayerId)}」未激活。按住或锁定该层可预览效果。"
        }
    }

    private fun bindHoldButton(button: TextView, layerId: String) {
        var pressOwner: Any? = null
        var suppressClick = false
        button.setOnTouchListener { view, event ->
            if (!alive) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (pressOwner == null) {
                        val owner = Any()
                        pressOwner = owner
                        holdOwners[owner] = layerId
                        view.isPressed = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        controller.contexts.hold(layerId, owner, true)
                        refreshRuntimeIndicators()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    pressOwner?.let { owner ->
                        pressOwner = null
                        releaseHold(owner)
                    }
                    view.isPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    suppressClick = true
                    view.performClick()
                    suppressClick = false
                    if (alive) refreshRuntimeIndicators()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressOwner?.let { owner ->
                        pressOwner = null
                        releaseHold(owner)
                    }
                    view.isPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (alive) refreshRuntimeIndicators()
                    true
                }
                else -> true
            }
        }
        button.setOnClickListener {
            if (suppressClick || !alive) return@setOnClickListener
            // Accessibility click without a held touch: pulse the hold briefly.
            val owner = Any()
            holdOwners[owner] = layerId
            controller.contexts.hold(layerId, owner, true)
            refreshRuntimeIndicators()
            button.postDelayed({
                if (holdOwners.containsKey(owner)) {
                    releaseHold(owner)
                    if (alive) refreshRuntimeIndicators()
                }
            }, 200L)
        }
    }

    private fun releaseHold(owner: Any) {
        val layerId = holdOwners.remove(owner) ?: return
        controller.contexts.hold(layerId, owner, false)
    }

    // --- Operations -------------------------------------------------------------

    private fun showBanner(value: String, error: Boolean) {
        message = value
        messageIsError = error
        if (alive) render()
    }

    private fun promptCopySet(source: CrownSet?) {
        if (source == null) return
        val currentModel = controller.contexts.model
        val existing = currentModel.sets.map { it.name }.toSet()
        val suggested = suggestCopyName(source.name, existing)
        popup = CrownContextPanelUi.showInputDialog(
            context = context,
            title = "复制当前集",
            message = "从「${source.name}」复制基础绑定、动作层与覆盖，创建后自动切换。",
            hint = "动作集名称（1–16 字）",
            initial = suggested,
            maxLength = 16,
            confirmLabel = "复制并切换"
        ) { raw ->
            if (!alive) return@showInputDialog "面板已关闭"
            val session = controller.contexts
            val model = session.model
            val sourceId = session.setId
            if (model.sets.none { it.id == sourceId }) return@showInputDialog "当前动作集已不存在"
            val next = try {
                model.copySet(sourceId, raw, cachedOriginals)
            } catch (error: IllegalArgumentException) {
                return@showInputDialog error.message ?: "动作集名称无效"
            }
            val created = next.sets.lastOrNull { candidate -> model.sets.none { it.id == candidate.id } }
                ?: return@showInputDialog "复制动作集失败"
            if (!session.save(next)) return@showInputDialog "保存失败，请确认当前处于编辑模式"
            holdOwners.clear()
            editingLayerId = ""
            session.select(created.id)
            message = "已复制并切换到「${created.name}」"
            messageIsError = false
            if (alive) render()
            null
        }
    }

    private fun promptRenameSet(currentSet: CrownSet?) {
        if (currentSet == null) return
        popup = CrownContextPanelUi.showInputDialog(
            context = context,
            title = "重命名动作集",
            message = "重命名后，已有按键仍会切换到这个动作集。",
            hint = "动作集名称（1–16 字）",
            initial = currentSet.name,
            maxLength = 16,
            confirmLabel = "保存"
        ) { raw ->
            if (!alive) return@showInputDialog "面板已关闭"
            val session = controller.contexts
            val model = session.model
            val id = session.setId
            val next = try {
                model.renameSet(id, raw)
            } catch (error: IllegalArgumentException) {
                return@showInputDialog error.message ?: "动作集名称无效"
            }
            if (!session.save(next, id)) return@showInputDialog "保存失败，请确认当前处于编辑模式"
            val renamed = next.sets.firstOrNull { it.id == id }?.name ?: raw.trim()
            message = "已重命名动作集为「$renamed」"
            messageIsError = false
            if (alive) render()
            null
        }
    }

    private fun promptDeleteSet(set: CrownSet?) {
        if (set == null) return
        val session = controller.contexts
        val model = session.model
        if (model.sets.size <= 1) {
            popup = CrownContextPanelUi.showMessageDialog(context, "无法删除动作集", "至少保留一个动作集")
            return
        }
        val remaining = model.sets.filter { it.id != set.id }
        val fallback = remaining.firstOrNull { it.id == "base" } ?: remaining.firstOrNull()
        val wasActive = session.setId == set.id
        val text = buildString {
            append("将删除动作集「").append(set.name).append("」及其 ")
            append(set.layers.size).append(" 个动作层和全部覆盖。")
            if (wasActive) {
                append("当前正在使用该集，删除后会清理输入并切换到「")
                append(fallback?.name ?: remaining.firstOrNull()?.name ?: "首个剩余集")
                append("」。")
            } else {
                append("当前集不受影响。")
            }
        }
        popup = CrownContextPanelUi.showConfirmDialog(
            context = context,
            title = "删除动作集",
            message = text,
            confirmLabel = "删除",
            danger = true
        ) {
            if (!alive) return@showConfirmDialog
            val liveSession = controller.contexts
            val liveModel = liveSession.model
            val wasCurrent = liveSession.setId == set.id
            val next = try {
                liveModel.deleteSet(set.id)
            } catch (error: IllegalArgumentException) {
                popup = CrownContextPanelUi.showMessageDialog(
                    context,
                    "无法删除动作集",
                    error.message ?: "删除失败"
                )
                return@showConfirmDialog
            }
            val targetId = if (wasCurrent) {
                (next.sets.firstOrNull { it.id == "base" } ?: next.sets.firstOrNull())?.id
            } else {
                liveSession.setId
            }
            if (targetId == null) {
                popup = CrownContextPanelUi.showMessageDialog(context, "无法删除动作集", "至少保留一个动作集")
                return@showConfirmDialog
            }
            if (!liveSession.save(next, targetId)) {
                popup = CrownContextPanelUi.showMessageDialog(
                    context,
                    "保存失败",
                    "动作集修改未写入，请确认当前处于编辑模式。"
                )
                return@showConfirmDialog
            }
            if (wasCurrent) {
                holdOwners.clear()
                controller.cancelActiveInput()
                liveSession.select(targetId)
            }
            if (wasCurrent) editingLayerId = ""
            val fallbackName = next.sets.firstOrNull { it.id == targetId }?.name
            message = if (wasCurrent) {
                "已删除动作集「${set.name}」，当前切换到「${fallbackName ?: targetId}」"
            } else {
                "已删除动作集「${set.name}」"
            }
            messageIsError = false
            if (alive) render()
        }
        return
    }

    private fun promptAddLayer(currentSet: CrownSet?) {
        if (currentSet == null) return
        popup = CrownContextPanelUi.showInputDialog(
            context = context,
            title = "新增动作层",
            message = "在当前集「${currentSet.name}」添加覆盖层（每集最多 12 层）；新增后选为编辑目标。",
            hint = "动作层名称（1–16 字）",
            initial = "",
            maxLength = 16,
            confirmLabel = "新增"
        ) { raw ->
            if (!alive) return@showInputDialog "面板已关闭"
            val session = controller.contexts
            val setId = session.setId
            val model = session.model
            val set = model.sets.firstOrNull { it.id == setId }
                ?: return@showInputDialog "当前动作集已不存在"
            val beforeIds = set.layers.map { it.id }.toSet()
            val next = try {
                model.addLayer(setId, raw)
            } catch (error: IllegalArgumentException) {
                return@showInputDialog error.message ?: "无法新增动作层"
            }
            val created = next.sets.firstOrNull { it.id == setId }
                ?.layers?.firstOrNull { it.id !in beforeIds }
            if (!session.save(next, setId)) return@showInputDialog "保存失败，请确认当前处于编辑模式"
            if (created != null) editingLayerId = created.id
            message = "已新增动作层「${raw.trim()}」"
            messageIsError = false
            if (alive) render()
            null
        }
    }

    private fun promptRenameLayer(currentSet: CrownSet?, layer: CrownLayer) {
        popup = CrownContextPanelUi.showInputDialog(
            context = context,
            title = "重命名动作层",
            message = "重命名后，已有按键仍会启用这个动作层。",
            hint = "动作层名称（1–16 字）",
            initial = layer.name,
            maxLength = 16,
            confirmLabel = "保存"
        ) { raw ->
            if (!alive) return@showInputDialog "面板已关闭"
            val session = controller.contexts
            val setId = session.setId
            val model = session.model
            val next = try {
                model.renameLayer(setId, layer.id, raw)
            } catch (error: IllegalArgumentException) {
                return@showInputDialog error.message ?: "动作层名称无效"
            }
            if (!session.save(next, setId)) return@showInputDialog "保存失败，请确认当前处于编辑模式"
            val renamed = next.sets.firstOrNull { it.id == setId }
                ?.layers?.firstOrNull { it.id == layer.id }?.name ?: raw.trim()
            message = "已重命名动作层为「$renamed」"
            messageIsError = false
            if (alive) render()
            null
        }
    }

    private fun promptDeleteLayer(layer: CrownLayer) {
        popup = CrownContextPanelUi.showConfirmDialog(
            context = context,
            title = "删除动作层",
            message = "仅删除当前集中的层「${layer.name}」及其全部覆盖；其他层与已按下输出保留，之后可重新新增层。",
            confirmLabel = "删除",
            danger = true
        ) {
            if (!alive) return@showConfirmDialog
            val session = controller.contexts
            val setId = session.setId
            val next = try {
                session.model.deleteLayer(setId, layer.id)
            } catch (error: IllegalArgumentException) {
                popup = CrownContextPanelUi.showMessageDialog(
                    context,
                    "无法删除动作层",
                    error.message ?: "删除失败"
                )
                return@showConfirmDialog
            }
            if (!session.save(next, setId)) {
                popup = CrownContextPanelUi.showMessageDialog(
                    context,
                    "保存失败",
                    "动作层修改未写入，请确认当前处于编辑模式。"
                )
                return@showConfirmDialog
            }
            if (editingLayerId == layer.id) editingLayerId = ""
            message = "已删除动作层「${layer.name}」"
            messageIsError = false
            if (alive) render()
        }
    }

    private fun applyOverride(
        element: Element,
        slot: String,
        value: CrownOverride?,
        successText: String
    ) {
        if (!alive) return
        val session = controller.contexts
        val elementId = element.elementId
        if (elementId == null || controller.elements.none { it.elementId == elementId } ||
            slot !in contextSlots(element)
        ) {
            showBanner("控件或槽位已变化，请重新选择", true)
            return
        }
        if (value != null && value.tag != "null" && !CrownContexts.supports(value.tag)) {
            showBanner("不支持的动作：${value.label.ifBlank { value.tag }}（${value.tag}）", true)
            return
        }
        val setId = session.setId
        val layerId = editingLayerId
        val model = session.model
        if (layerId.isNotEmpty()) {
            val set = model.sets.firstOrNull { it.id == setId }
            if (set == null || set.layers.none { it.id == layerId }) {
                showBanner("当前编辑层已不存在，请重新选择", true)
                return
            }
        }
        val next = try {
            model.bind(elementId, setId, layerId, slot, value)
        } catch (error: IllegalArgumentException) {
            showBanner(error.message ?: "无法保存该绑定", true)
            return
        }
        if (!session.save(next)) {
            message = "保存失败：仅编辑模式可修改动作集"
            messageIsError = true
            render()
            popup = CrownContextPanelUi.showMessageDialog(
                context,
                "保存失败",
                "当前不在编辑模式，动作集修改未写入。"
            )
            return
        }
        showBanner(successText, false)
    }

    private fun openActionPicker(element: Element, slot: String) {
        val host = rootHost ?: return
        val elementId = element.elementId ?: return
        val session = controller.contexts
        val setId = session.setId
        val layerId = editingLayerId
        val set = session.model.sets.firstOrNull { it.id == setId }
        val targetOverride = session.model.get(elementId, setId, layerId, slot)
        val original = cachedOriginals[elementId]?.get(slot)
        val initialTag = targetOverride?.tag?.takeIf { it != "null" && it.isNotBlank() }
            ?: original?.tag?.takeIf { it != "null" && it.isNotBlank() }
        val subtitle = "${elementLabel(element)} · ${contextSlots(element)[slot] ?: slot} · " +
            "${set?.name ?: setId} / ${layerName(set, layerId)}"
        val token = ++pickerSequence
        pickerOpen = true
        CrownUnifiedActionPicker.show(
            host = host,
            title = "选择覆盖动作",
            subtitle = subtitle,
            initialTag = initialTag,
            scrimDismiss = true,
            onSelected = { tag, label ->
                handlePickerSelected(token, elementId, slot, setId, layerId, tag, label)
            },
            onDismiss = {
                if (token == pickerSequence) pickerOpen = false
            }
        )
    }

    private fun handlePickerSelected(
        token: Long,
        elementId: Long,
        slot: String,
        setId: String,
        layerId: String,
        tag: String,
        label: String
    ) {
        if (!alive || token != pickerSequence) return
        pickerOpen = false
        val session = controller.contexts
        if (session.setId != setId || editingLayerId != layerId) return
        val liveElement = controller.elements.firstOrNull { it.elementId == elementId } ?: return
        if (slot !in contextSlots(liveElement)) return
        if (tag == "null") {
            applyOverride(liveElement, slot, CrownOverride("null", "禁用"), "已设为禁用")
            return
        }
        if (!CrownContexts.supports(tag)) {
            showBanner("不支持的动作：${label.ifBlank { tag }}（$tag）", true)
            return
        }
        val picked = CrownOverride(tag, label.ifBlank { controller.contextKeyName(tag) })
        val set = session.model.sets.firstOrNull { it.id == setId }
        val actionText = displayOverride(set, picked)
        applyOverride(liveElement, slot, picked, "已绑定：$actionText")
    }

    private fun openSpecialMenu(element: Element, slot: String) {
        val entries = listOf(
            CrownContextPanelUi.ChoiceEntry("切换动作集", "按下时切换到另一套按键绑定"),
            CrownContextPanelUi.ChoiceEntry("按住动作层", "按住时启用，松开时恢复"),
            CrownContextPanelUi.ChoiceEntry("锁定动作层", "按一次启用，再按一次解除锁定")
        )
        popup = CrownContextPanelUi.showChoiceDialog(
            context,
            "特殊动作",
            "为当前槽位绑定切集或动作层控制；仅支持已存在的目标。",
            entries
        ) { index ->
            if (!alive) return@showChoiceDialog
            when (index) {
                0 -> chooseSetForSpecial(element, slot)
                1 -> chooseLayerForSpecial(element, slot, hold = true)
                2 -> chooseLayerForSpecial(element, slot, hold = false)
            }
        }
    }

    private fun chooseSetForSpecial(element: Element, slot: String) {
        val entries = controller.contexts.model.sets.map { set ->
            CrownContextPanelUi.ChoiceEntry(set.name, if (set.id == controller.contexts.setId) "当前动作集" else "切换到「${set.name}」")
        }
        popup = CrownContextPanelUi.showChoiceDialog(
            context,
            "切换动作集",
            "选择按下时要切换到的动作集。",
            entries
        ) { index ->
            if (!alive) return@showChoiceDialog
            val set = controller.contexts.model.sets.getOrNull(index) ?: return@showChoiceDialog
            applySpecialOverride(element, slot, "@set:${set.id}", "切换动作集：${set.name}")
        }
    }

    private fun chooseLayerForSpecial(element: Element, slot: String, hold: Boolean) {
        val session = controller.contexts
        val set = session.model.sets.firstOrNull { it.id == session.setId }
        val layers = set?.layers.orEmpty()
        if (layers.isEmpty()) {
            popup = CrownContextPanelUi.showMessageDialog(
                context,
                if (hold) "按住动作层" else "锁定动作层",
                "当前集「${set?.name.orEmpty()}」还没有动作层。请先在左侧「动作层」点击「新增层」。"
            )
            return
        }
        val entries = layers.map { CrownContextPanelUi.ChoiceEntry(it.name, if (hold) "按住时启用" else "按一下切换锁定") }
        popup = CrownContextPanelUi.showChoiceDialog(
            context,
            if (hold) "按住动作层" else "锁定动作层",
            "选择目标动作层。",
            entries
        ) { index ->
            if (!alive) return@showChoiceDialog
            val liveLayers = controller.contexts.model.sets
                .firstOrNull { it.id == controller.contexts.setId }?.layers.orEmpty()
            val layer = liveLayers.getOrNull(index) ?: return@showChoiceDialog
            val prefix = if (hold) "@hold:" else "@toggle:"
            val labelPrefix = if (hold) "按住层：" else "锁定层："
            applySpecialOverride(element, slot, prefix + layer.id, labelPrefix + layer.name)
        }
    }

    private fun applySpecialOverride(element: Element, slot: String, tag: String, label: String) {
        if (!alive) return
        // An empty caption follows the target's name after later renames.
        val picked = CrownOverride(tag, "")
        if (!CrownContexts.supports(tag)) {
            showBanner("不支持的特殊动作：$label（$tag）", true)
            return
        }
        applyOverride(element, slot, picked, "已绑定特殊动作：$label")
    }

    private fun suggestCopyName(sourceName: String, existing: Set<String>): String {
        val stem = sourceName.replace(Regex("\\s*副本(?:\\s*\\d+)?$"), "").trim().ifEmpty { "动作集" }
        for (index in 1..99) {
            val suffix = if (index == 1) " 副本" else " 副本$index"
            val room = (16 - suffix.length).coerceAtLeast(1)
            val candidate = (stem.take(room) + suffix).take(16).trim()
            if (candidate.isNotEmpty() && candidate !in existing) return candidate
        }
        return ("副本" + (System.currentTimeMillis() % 100000)).take(16)
    }
}
