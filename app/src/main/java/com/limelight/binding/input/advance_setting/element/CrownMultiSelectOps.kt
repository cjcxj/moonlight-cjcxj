package com.limelight.binding.input.advance_setting.element

import android.content.ContentValues
import android.content.Context
import android.widget.FrameLayout
import com.limelight.R
import com.limelight.binding.input.advance_setting.ControllerManager
import kotlin.math.roundToInt

internal class CrownMultiSelectOps(
    private val context: Context,
    private val controllerManager: ControllerManager,
    private val elementController: ElementController,
    private val elementsLayout: FrameLayout,
    private val historyManager: CrownEditHistoryManager,
    private val currentConfigIdProvider: () -> Long,
    private val multiSelectionProvider: () -> MutableSet<Element>,
    private val selectedElementProvider: () -> Element?,
    private val setSelectedElement: (Element?) -> Unit,
    private val applySmartBindIcon: (Element, String, String) -> Unit,
    private val refreshToolbar: () -> Unit
) {

    fun alignMultiSelectionLeft() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val left = multiSelection.minOf { it.getElementCentralX() - it.getElementWidth() / 2 }
        moveSelectedElements(multiSelection) { el -> Pair(left + el.getElementWidth() / 2, el.getElementCentralY()) }
    }

    fun alignMultiSelectionBottom() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val bottom = multiSelection.maxOf { it.getElementCentralY() + (it.getElementHeight() + 1) / 2 }
        moveSelectedElements(multiSelection) { el -> Pair(el.getElementCentralX(), bottom - (el.getElementHeight() + 1) / 2) }
    }

    fun alignMultiSelectionTop() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val top = multiSelection.minOf { it.getElementCentralY() - it.getElementHeight() / 2 }
        moveSelectedElements(multiSelection) { el -> Pair(el.getElementCentralX(), top + el.getElementHeight() / 2) }
    }

    fun alignMultiSelectionRight() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val right = multiSelection.maxOf { it.getElementCentralX() + (it.getElementWidth() + 1) / 2 }
        moveSelectedElements(multiSelection) { el -> Pair(right - (el.getElementWidth() + 1) / 2, el.getElementCentralY()) }
    }

    fun distributeMultiSelectionHorizontally() = distributeMultiSelection(horizontal = true)

    fun distributeMultiSelectionVertically() = distributeMultiSelection(horizontal = false)

    private fun distributeMultiSelection(horizontal: Boolean) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 3) return
        fun center(el: Element) = if (horizontal) el.getElementCentralX() else el.getElementCentralY()
        val sorted = multiSelection.sortedBy(::center)
        val start = center(sorted.first())
        val step = (center(sorted.last()) - start).toFloat() / sorted.lastIndex
        val targets = sorted.mapIndexed { index, el ->
            val target = (start + step * index).roundToInt()
            el to if (horizontal) Pair(target, el.getElementCentralY()) else Pair(el.getElementCentralX(), target)
        }.toMap()
        applyLayoutPositions(targets)
    }

    fun mirrorMultiSelectionHorizontally() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val canvasW = elementsLayout.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val byId = multiSelection.associateBy { it.elementId }
        val targets = CrownBatchOps.mirrorX(multiSelection.mapNotNull(::batchItem), canvasW)
        if (applyLayoutPositions(targets.mapNotNull { placement ->
                byId[placement.id]?.let { it to Pair(placement.centralX, placement.centralY) }
            }.toMap())) {
            elementController.showToast(context.getString(R.string.crown_multi_mirrored, multiSelection.size))
        }
    }

    private fun moveSelectedElements(multiSelection: MutableSet<Element>, position: (Element) -> Pair<Int, Int>) =
        applyLayoutPositions(multiSelection.associateWith(position))

    private fun batchItem(el: Element): CrownBatchOps.Item? {
        val id = el.elementId ?: return null
        return CrownBatchOps.Item(id, el.elementType, el.getElementCentralX(), el.getElementCentralY(),
            el.getElementWidth(), el.getElementHeight())
    }

    private fun applyLayoutPositions(targets: Map<Element, Pair<Int, Int>>): Boolean {
        if (targets.isEmpty()) return false
        val db = controllerManager.superConfigDatabaseHelper ?: return false
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        val visited = HashSet<Element>()
        fun move(el: Element, x: Int, y: Int) {
            if (!visited.add(el)) return
            val oldX = el.getElementCentralX()
            val oldY = el.getElementCentralY()
            el.applySnappedCentralPosition(x, y)
            val dx = el.getElementCentralX() - oldX
            val dy = el.getElementCentralY() - oldY
            if (dx == 0 && dy == 0) return
            el.updatePage()
            el.save()
            el.persistCrownLayoutExtras()
            (el as? GroupButton)?.positionFollowers()?.forEach { child ->
                // A selected child has its own target. Apply that target exactly once.
                if (child !in targets) move(child, child.getElementCentralX() + dx, child.getElementCentralY() + dy)
            }
        }
        for ((el, position) in targets) move(el, position.first, position.second)
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
        return true
    }

    fun unifyMultiSelectionOpacity() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val reference = selectedElementProvider()?.getOverallOpacityPercent()
            ?: multiSelection.firstOrNull()?.getOverallOpacityPercent()
            ?: 100
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            el.setOverallOpacityPercent(reference)
            el.updatePage()
            el.save()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun scaleMultiSelectionBy(factor: Float) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            val newW = (el.getElementWidth() * factor).roundToInt()
            val newH = (el.getElementHeight() * factor).roundToInt()
            el.resizeTo(newW, newH)
            el.save()
            el.persistCrownLayoutExtras()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun duplicateMultiSelection() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        val sources = multiSelection.toList()
        val created = ArrayList<Element>()
        val canvasW = elementsLayout.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val canvasH = elementsLayout.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        for (source in sources) {
            val snapshot = elementController.captureSnapshot(source) ?: continue
            val width = source.getElementWidth()
            val height = source.getElementHeight()
            val cx = (source.getElementCentralX() + dp(20)).coerceIn(width / 2, (canvasW - width / 2).coerceAtLeast(width / 2))
            val cy = (source.getElementCentralY() + dp(20)).coerceIn(height / 2, (canvasH - height / 2).coerceAtLeast(height / 2))
            snapshot.put(Element.COLUMN_INT_ELEMENT_CENTRAL_X, cx)
            snapshot.put(Element.COLUMN_INT_ELEMENT_CENTRAL_Y, cy)
            created.add(elementController.addElement(snapshot))
        }
        if (created.isEmpty()) return
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, created.lastOrNull()?.elementId)
        multiSelection.clear()
        multiSelection.addAll(created)
        setSelectedElement(created.lastOrNull())
        for (el in elementController.elements) el.invalidate()
        refreshToolbar()
    }

    fun deleteMultiSelection() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        val targets = multiSelection.toList()
        multiSelection.clear()
        val selected = selectedElementProvider()
        if (selected != null && targets.contains(selected)) {
            setSelectedElement(null)
        }
        for (el in targets) {
            controllerManager.superPagesController?.let { pages ->
                if (pages.pageNow === el.getInfoPage()) {
                    pages.openNewPage(pages.pageNull)
                }
            }
            elementController.deleteElement(el)
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, null)
        refreshToolbar()
    }

    fun centerMultiSelectionHorizontally() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val canvasW = elementsLayout.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val minLeft = multiSelection.minOf { it.getElementCentralX() - it.getElementWidth() / 2f }
        val maxRight = multiSelection.maxOf { it.getElementCentralX() + it.getElementWidth() / 2f }
        val delta = (canvasW / 2f - (minLeft + maxRight) / 2f).roundToInt()
        if (delta == 0) return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            el.setElementCentralX(el.getElementCentralX() + delta)
            el.updatePage()
            el.save()
            el.persistCrownLayoutExtras()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun centerMultiSelectionVertically() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val canvasH = elementsLayout.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val minTop = multiSelection.minOf { it.getElementCentralY() - it.getElementHeight() / 2f }
        val maxBottom = multiSelection.maxOf { it.getElementCentralY() + it.getElementHeight() / 2f }
        val delta = (canvasH / 2f - (minTop + maxBottom) / 2f).roundToInt()
        if (delta == 0) return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            el.setElementCentralY(el.getElementCentralY() + delta)
            el.updatePage()
            el.save()
            el.persistCrownLayoutExtras()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun multiSelectionOpacityPercent(): Int {
        val multiSelection = multiSelectionProvider()
        val selectedOpacity = selectedElementProvider()?.takeIf { it in multiSelection }?.getOverallOpacityPercent()
        return selectedOpacity ?: multiSelection.firstNotNullOfOrNull { it.getOverallOpacityPercent() } ?: 100
    }

    fun beginMultiBatch(): List<ContentValues>? {
        val db = controllerManager.superConfigDatabaseHelper ?: return null
        return historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
    }

    fun previewMultiSelectionOpacity(percent: Int) {
        val multiSelection = multiSelectionProvider()
        val p = percent.coerceIn(10, 100)
        for (el in multiSelection) {
            el.setOverallOpacityPercent(p)
            el.invalidate()
        }
    }

    fun commitMultiBatch(before: List<ContentValues>?) {
        if (before == null) return
        val multiSelection = multiSelectionProvider()
        val db = controllerManager.superConfigDatabaseHelper ?: return
        for (el in multiSelection) {
            el.updatePage()
            el.save()
            el.persistCrownLayoutExtras()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun setMultiSelectionOpacity(percent: Int) {
        val before = beginMultiBatch() ?: return
        previewMultiSelectionOpacity(percent)
        commitMultiBatch(before)
    }

    fun applyRadiusPresetToMultiSelection(preset: Int) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            if (!CrownBatchOps.radiusEligible(el.elementType)) continue
            el.setRoundedPreset(preset)
            el.updatePage()
            el.save()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun applyContentModeToMultiSelection(mode: Int) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            if (!CrownBatchOps.quickFillEligible(el.elementType)) continue
            if (mode != Element.CROWN_CONTENT_MODE_TEXT && el.crownIconId() == null) {
                val tag = el.getPrimaryKeyValue()
                if (tag != null) applySmartBindIcon(el, tag, "")
                if (el.crownIconId() == null) {
                    el.setCrownIcon(
                        if (tag?.startsWith("k") == true) CrownSurfaceRenderer.ICON_KEYBOARD
                        else CrownSurfaceRenderer.ICON_GAMEPAD
                    )
                }
            }
            el.setCrownContentMode(mode)
            el.updatePage()
            el.save()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
    }

    fun applyAnchorStyleToMultiSelection() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val anchor = selectedElementProvider()?.takeIf { multiSelection.contains(it) } ?: multiSelection.firstOrNull() ?: return
        val style = anchor.getCrownStyle() ?: return
        val preset = anchor.crownMaterialPresetId()
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            el.applyCrownStyle(style)
            if (preset != null) {
                el.setCrownExtra(Element.CROWN_EXTRA_MATERIAL_PRESET, preset)
                el.persistCrownExtras()
            }
            el.updatePage()
            el.save()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, anchor.elementId)
        refreshToolbar()
        elementController.showToast(context.getString(R.string.crown_brush_applied))
    }

    fun applyMaterialThemeToSelected(theme: CrownMaterialTheme) {
        val el = selectedElementProvider() ?: return
        if (!theme.supports(el.elementType)) return
        val before = elementController.captureSnapshot(el)
        elementController.applyThemeToElement(el, theme)
        elementController.commitElementChange(el, before)
        refreshToolbar()
        elementController.showThemeFeedback(theme, listOfNotNull(before), listOf(el))
    }

    fun applyMaterialThemeToSelection(theme: CrownMaterialTheme) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        multiSelection.forEach { elementController.applyThemeToElement(it, theme) }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
        elementController.showThemeFeedback(theme, before, multiSelection, confirm = false)
    }

    fun applyQuickFillToSelection(entries: List<Pair<String, String>>) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.isEmpty() || entries.isEmpty()) return
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        val items = multiSelection.mapNotNull { el ->
            val id = el.elementId ?: return@mapNotNull null
            CrownBatchOps.Item(
                id, el.elementType, el.getElementCentralX(), el.getElementCentralY(),
                el.getElementWidth(), el.getElementHeight()
            )
        }
        val eligibleIds = multiSelection.filter { it.supportsPrimaryKeyBinding() }.mapNotNull { it.elementId }.toSet()
        val orderedIds = CrownBatchOps.visualOrder(items).map { it.id }.filter { it in eligibleIds }
        val byId = multiSelection.associateBy { it.elementId }
        val session = elementController.contexts
        val slot = Element.COLUMN_STRING_ELEMENT_VALUE
        val set = session.setId
        if (session.model.sets.first().id != set || orderedIds.any { session.model.get(it, set, "", slot) != null }) {
            var updated = session.model
            var count = 0
            try {
                for (id in orderedIds) {
                    if (slot !in contextSlots(byId.getValue(id))) continue
                    val (tag, label) = entries[count % entries.size]
                    updated = updated.bind(id, set, "", slot, CrownOverride(tag, label))
                    count++
                }
            } catch (error: IllegalArgumentException) {
                elementController.showToast(error.message ?: "无法绑定此动作")
                return
            }
            if (count > 0 && session.save(updated)) {
                elementController.showToast(context.getString(R.string.crown_multi_fill_applied, count))
            }
            return
        }
        var filled = 0
        orderedIds.forEachIndexed { index, id ->
            val el = byId[id] ?: return@forEachIndexed
            val (tag, label) = entries[index % entries.size]
            el.bindPrimaryKey(tag, label)
            applySmartBindIcon(el, tag, label)
            el.updatePage()
            el.save()
            filled++
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, selectedElementProvider()?.elementId)
        refreshToolbar()
        elementController.showToast(context.getString(R.string.crown_multi_fill_applied, filled))
    }

    fun layoutMultiSelectionAsRow() = layoutMultiSelection(LayoutMode.ROW)

    fun layoutMultiSelectionAsColumn() = layoutMultiSelection(LayoutMode.COLUMN)

    fun layoutMultiSelectionAsGrid() = layoutMultiSelection(LayoutMode.GRID)

    private enum class LayoutMode { ROW, COLUMN, GRID }

    private fun layoutMultiSelection(mode: LayoutMode) {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        if (mode == LayoutMode.GRID && multiSelection.size < 4) return
        val canvasW = elementsLayout.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val canvasH = elementsLayout.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val gap = dp(10)
        val items = multiSelection.mapNotNull(::batchItem)
        val placements = when (mode) {
            LayoutMode.ROW -> CrownBatchOps.layoutRow(items, canvasW, canvasH, gap)
            LayoutMode.COLUMN -> CrownBatchOps.layoutColumn(items, canvasW, canvasH, gap)
            LayoutMode.GRID -> CrownBatchOps.layoutGrid(items, canvasW, canvasH, gap)
        }
        val byId = multiSelection.associateBy { it.elementId }
        applyLayoutPositions(placements.mapNotNull { placement ->
            byId[placement.id]?.let { it to Pair(placement.centralX, placement.centralY) }
        }.toMap())
    }

    fun alignMultiSelectionCenterH() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val center = (multiSelection.minOf { it.getElementCentralX() - it.getElementWidth() / 2 } +
            multiSelection.maxOf { it.getElementCentralX() + (it.getElementWidth() + 1) / 2 }) / 2f
        moveSelectedElements(multiSelection) { el -> Pair(center.roundToInt(), el.getElementCentralY()) }
    }

    fun alignMultiSelectionCenterV() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val center = (multiSelection.minOf { it.getElementCentralY() - it.getElementHeight() / 2 } +
            multiSelection.maxOf { it.getElementCentralY() + (it.getElementHeight() + 1) / 2 }) / 2f
        moveSelectedElements(multiSelection) { el -> Pair(el.getElementCentralX(), center.roundToInt()) }
    }

    fun unifyMultiSelectionSize() {
        val multiSelection = multiSelectionProvider()
        if (multiSelection.size < 2) return
        val reference = selectedElementProvider()?.takeIf { multiSelection.contains(it) } ?: multiSelection.first()
        val targetW = reference.getElementWidth()
        val targetH = reference.getElementHeight()
        val db = controllerManager.superConfigDatabaseHelper ?: return
        val before = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        for (el in multiSelection) {
            if (el === reference) continue
            if (el.isAspectRatioLocked()) {
                val side = minOf(targetW, targetH)
                el.resizeTo(side, side)
            } else {
                el.resizeTo(targetW, targetH)
            }
            el.updatePage()
            el.save()
            el.persistCrownLayoutExtras()
        }
        val after = historyManager.captureConfigSnapshot(db, currentConfigIdProvider())
        historyManager.commitFullConfig(before, after, reference.elementId)
        refreshToolbar()
    }

    private fun dp(value: Int): Int {
        return Math.round(value * context.resources.displayMetrics.density)
    }
}
