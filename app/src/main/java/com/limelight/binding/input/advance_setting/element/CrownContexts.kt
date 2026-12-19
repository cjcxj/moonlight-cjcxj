package com.limelight.binding.input.advance_setting.element

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.util.Collections
import java.util.IdentityHashMap

internal data class CrownLayer(val id: String, val name: String)

internal data class CrownSet(
    val id: String,
    val name: String,
    val layers: List<CrownLayer> = emptyList()
)

internal data class CrownOverride(val tag: String, val label: String) {
    companion object {
        /** Kept alongside [CrownContexts.supports] so callers holding an override can validate its tag. */
        fun supports(tag: String): Boolean = CrownContexts.supports(tag)
    }
}

internal data class CrownContexts(
    val sets: List<CrownSet> = listOf(CrownSet("base", "默认")),
    val overrides: Map<Long, Map<String, CrownOverride>> = emptyMap()
) {
    fun get(elementId: Long, setId: String, layerId: String, slot: String): CrownOverride? {
        if (!isSupportedSlot(slot)) return null
        return overrides[elementId]?.get(keyOf(setId, layerId, slot))
    }

    /**
     * Last active layer wins, then the set base, then null (inherit the element's original slot).
     * A stored ["null", "禁用"] override is returned as an explicit blocking value.
     */
    fun resolve(elementId: Long, setId: String, active: List<String>, slot: String): CrownOverride? {
        if (!isSupportedSlot(slot)) return null
        val set = sets.firstOrNull { it.id == setId } ?: return null
        val elementOverrides = overrides[elementId] ?: return null
        for (index in active.indices.reversed()) {
            val layerId = active[index]
            if (layerId.isEmpty() || set.layers.none { it.id == layerId }) continue
            val found = elementOverrides[keyOf(setId, layerId, slot)]
            if (found != null) return found
        }
        return elementOverrides[keyOf(setId, "", slot)]
    }

    fun bind(
        elementId: Long,
        setId: String,
        layerId: String,
        slot: String,
        value: CrownOverride?
    ): CrownContexts {
        val set = requireSet(setId)
        if (layerId.isNotEmpty() && set.layers.none { it.id == layerId }) {
            throw IllegalArgumentException("动作层不存在")
        }
        if (!isSupportedSlot(slot)) throw IllegalArgumentException("不支持的按键槽位")
        if (value != null) {
            if (!supports(value.tag)) throw IllegalArgumentException("不支持的动作：${value.tag}")
            if (value.label.length > MAX_LABEL_LENGTH) {
                throw IllegalArgumentException("动作标签不能超过 $MAX_LABEL_LENGTH 个字符")
            }
            val setById = sets.associateBy { it.id }
            if (!supportsTagReferences(value.tag, setId, setById)) {
                throw IllegalArgumentException("动作引用的动作集或动作层不存在")
            }
        }
        val existingElement = overrides[elementId].orEmpty()
        val updatedElement = LinkedHashMap(existingElement)
        val key = keyOf(setId, layerId, slot)
        if (value == null) updatedElement.remove(key) else updatedElement[key] = value
        val updatedOverrides = LinkedHashMap(overrides)
        if (updatedElement.isEmpty()) updatedOverrides.remove(elementId)
        else updatedOverrides[elementId] = updatedElement
        return copy(overrides = updatedOverrides)
    }

    /**
     * Appends a copy of [sourceId]. Layers keep their local IDs so @hold/@toggle references
     * remain valid inside the copy. Portable originals and existing overrides become base
     * overrides; non-portable originals are omitted so they keep inheriting.
     */
    fun copySet(
        sourceId: String,
        name: String,
        originals: Map<Long, Map<String, CrownOverride>>
    ): CrownContexts {
        val source = requireSet(sourceId)
        val normalizedName = validateName(name, "动作集")
        if (sets.size >= MAX_SETS) throw IllegalArgumentException("最多只能有 $MAX_SETS 个动作集")
        if (sets.any { it.name == normalizedName }) throw IllegalArgumentException("动作集名称已存在")
        val newId = nextId("set-", sets.map { it.id }.toSet())
        val newSet = CrownSet(newId, normalizedName, source.layers.toList())
        val newSets = sets + newSet
        val setById = newSets.associateBy { it.id }
        val elements = LinkedHashSet<Long>()
        elements.addAll(overrides.keys)
        elements.addAll(originals.keys)
        val updated = LinkedHashMap(overrides)
        for (elementId in elements) {
            val additions = LinkedHashMap<String, CrownOverride>()
            for ((slot, value) in originals[elementId].orEmpty()) {
                if (!isSupportedSlot(slot)) continue
                if (!isPortableValue(value, newId, setById)) continue
                additions[keyOf(newId, "", slot)] = value
            }
            for ((key, value) in overrides[elementId].orEmpty()) {
                val parts = splitKey(key) ?: continue
                val (entrySetId, layerId, slot) = parts
                if (entrySetId != sourceId || !isSupportedSlot(slot)) continue
                if (layerId.isNotEmpty() && newSet.layers.none { it.id == layerId }) continue
                if (!isPortableValue(value, newId, setById)) continue
                additions[keyOf(newId, layerId, slot)] = value
            }
            if (additions.isEmpty()) continue
            val merged = LinkedHashMap(overrides[elementId].orEmpty())
            merged.putAll(additions)
            updated[elementId] = merged
        }
        return CrownContexts(newSets, updated)
    }

    fun renameSet(id: String, name: String): CrownContexts {
        requireSet(id)
        val normalizedName = validateName(name, "动作集")
        if (sets.any { it.id != id && it.name == normalizedName }) {
            throw IllegalArgumentException("动作集名称已存在")
        }
        return copy(sets = sets.map { if (it.id == id) it.copy(name = normalizedName) else it })
    }

    fun deleteSet(id: String): CrownContexts {
        requireSet(id)
        if (sets.size <= 1) throw IllegalArgumentException("至少保留一个动作集")
        val remainingSets = sets.filterNot { it.id == id }
        val remainingById = remainingSets.associateBy { it.id }
        val updatedOverrides = cleanOverrides(remainingById) { parts, value ->
            parts.first != id && value.tag != "@set:$id"
        }
        return CrownContexts(remainingSets, updatedOverrides)
    }

    fun addLayer(setId: String, name: String): CrownContexts {
        val set = requireSet(setId)
        val normalizedName = validateName(name, "动作层")
        if (set.layers.size >= MAX_LAYERS) {
            throw IllegalArgumentException("每个动作集最多只能有 $MAX_LAYERS 个动作层")
        }
        if (set.layers.any { it.name == normalizedName }) throw IllegalArgumentException("动作层名称已存在")
        val id = nextId("layer-", set.layers.map { it.id }.toSet())
        val layer = CrownLayer(id, normalizedName)
        return copy(sets = sets.map {
            if (it.id == setId) it.copy(layers = it.layers + layer) else it
        })
    }

    fun renameLayer(setId: String, id: String, name: String): CrownContexts {
        val set = requireSet(setId)
        if (set.layers.none { it.id == id }) throw IllegalArgumentException("动作层不存在")
        val normalizedName = validateName(name, "动作层")
        if (set.layers.any { it.id != id && it.name == normalizedName }) {
            throw IllegalArgumentException("动作层名称已存在")
        }
        return copy(sets = sets.map { candidate ->
            if (candidate.id != setId) candidate
            else candidate.copy(layers = candidate.layers.map {
                if (it.id == id) it.copy(name = normalizedName) else it
            })
        })
    }

    fun deleteLayer(setId: String, id: String): CrownContexts {
        val set = requireSet(setId)
        if (set.layers.none { it.id == id }) throw IllegalArgumentException("动作层不存在")
        val updatedSets = sets.map {
            if (it.id == setId) it.copy(layers = it.layers.filterNot { layer -> layer.id == id }) else it
        }
        val setById = updatedSets.associateBy { it.id }
        val updatedOverrides = cleanOverrides(setById) { parts, value ->
            if (parts.first == setId) {
                parts.second != id && value.tag != "@hold:$id" && value.tag != "@toggle:$id"
            } else {
                true
            }
        }
        return CrownContexts(updatedSets, updatedOverrides)
    }

    /** Serializes the set catalog and only [elementId]'s overrides into an extras JSON string. */
    fun encode(elementId: Long): String {
        val root = JsonObject()
        root.addProperty("version", VERSION)
        val setsJson = JsonArray()
        for (set in sets) {
            val setJson = JsonObject()
            setJson.addProperty("id", set.id)
            setJson.addProperty("name", set.name)
            val layersJson = JsonArray()
            for (layer in set.layers) {
                val layerJson = JsonObject()
                layerJson.addProperty("id", layer.id)
                layerJson.addProperty("name", layer.name)
                layersJson.add(layerJson)
            }
            setJson.add("layers", layersJson)
            setsJson.add(setJson)
        }
        root.add("sets", setsJson)
        val overridesJson = JsonArray()
        val elementOverrides = overrides[elementId].orEmpty()
        for (key in elementOverrides.keys.sorted()) {
            val parts = splitKey(key) ?: continue
            val value = elementOverrides[key] ?: continue
            if (!isSupportedSlot(parts.third) || !supports(value.tag)) continue
            val overrideJson = JsonObject()
            overrideJson.addProperty("setId", parts.first)
            overrideJson.addProperty("layerId", parts.second)
            overrideJson.addProperty("slot", parts.third)
            overrideJson.addProperty("tag", value.tag)
            overrideJson.addProperty("label", value.label)
            overridesJson.add(overrideJson)
        }
        root.add("overrides", overridesJson)
        return GSON.toJson(root).also { require(it.length <= MAX_JSON_LENGTH) { "此控件的动作集数据过大" } }
    }

    companion object {
        const val EXTRA = "crownContextsV1"
        const val MAX_SETS = 12
        const val MAX_LAYERS = 12
        const val MAX_NAME_LENGTH = 16

        val SUPPORTED_SLOTS: List<String> = listOf(
            "element_value",
            "element_up_value",
            "element_down_value",
            "element_left_value",
            "element_right_value",
            "element_middle_value"
        )

        private const val VERSION = 1
        private const val MAX_TAG_LENGTH = 32_768
        private val GSON = Gson()

        fun isSupportedSlot(slot: String): Boolean = slot in SUPPORTED_SLOTS

        /** Portable override actions: keys, mouse, wheel, gamepad numeric codes, macros and context actions. */
        fun supports(tag: String): Boolean {
            if (tag.isEmpty() || tag.length > MAX_TAG_LENGTH) return false
            if (tag == "null" || tag == "SU" || tag == "SD" || tag == "lt" || tag == "rt") return true
            if (tag.startsWith(CrownBindingActions.MACRO_PREFIX)) {
                return CrownBindingActions.parseMacro(tag).isValid
            }
            return when {
                tag.startsWith("@set:") -> isValidIdRef(tag.removePrefix("@set:"))
                tag.startsWith("@hold:") -> isValidIdRef(tag.removePrefix("@hold:"))
                tag.startsWith("@toggle:") -> isValidIdRef(tag.removePrefix("@toggle:"))
                hasNumericSuffix(tag, 'k') -> boundedNumber(tag, 'k') in 1..32_767
                hasNumericSuffix(tag, 'm') -> boundedNumber(tag, 'm') in 1..5
                hasNumericSuffix(tag, 'g') -> boundedNumber(tag, 'g') in 1..65_535
                else -> false
            }
        }

        /** Decodes rows keyed by the caller's element row IDs; bad rows/entries safely fall back. */
        fun decode(rows: Map<Long, String>): CrownContexts {
            if (rows.isEmpty()) return CrownContexts()
            val parsedRows = rows.entries.sortedBy { it.key }.mapNotNull { entry ->
                val payload = parsePayload(entry.value) ?: return@mapNotNull null
                entry.key to payload
            }
            if (parsedRows.isEmpty()) return CrownContexts()
            val chosenSets = parsedRows.maxWithOrNull(
                compareBy<Pair<Long, ParsedPayload>> { it.second.sets.size }
                    .thenBy { it.second.sets.sumOf { set -> set.layers.size } }
            )?.second?.sets ?: return CrownContexts()
            val setById = chosenSets.associateBy { it.id }
            val decodedOverrides = LinkedHashMap<Long, Map<String, CrownOverride>>()
            for ((elementId, payload) in parsedRows) {
                val entries = LinkedHashMap<String, CrownOverride>()
                for (raw in payload.overrides) {
                    val set = setById[raw.setId] ?: continue
                    if (raw.layerId.isNotEmpty() && set.layers.none { it.id == raw.layerId }) continue
                    if (!isSupportedSlot(raw.slot) || !supports(raw.tag)) continue
                    if (!supportsTagReferences(raw.tag, raw.setId, setById)) continue
                    entries[keyOf(raw.setId, raw.layerId, raw.slot)] = CrownOverride(raw.tag, raw.label)
                }
                if (entries.isNotEmpty()) decodedOverrides[elementId] = entries
            }
            return CrownContexts(chosenSets, decodedOverrides)
        }
    }

    private fun requireSet(id: String): CrownSet =
        sets.firstOrNull { it.id == id } ?: throw IllegalArgumentException("动作集不存在")

    private fun cleanOverrides(
        setById: Map<String, CrownSet>,
        keep: (Triple<String, String, String>, CrownOverride) -> Boolean
    ): Map<Long, Map<String, CrownOverride>> {
        val result = LinkedHashMap<Long, Map<String, CrownOverride>>()
        for ((elementId, elementOverrides) in overrides) {
            val kept = LinkedHashMap<String, CrownOverride>()
            for ((key, value) in elementOverrides) {
                val parts = splitKey(key) ?: continue
                if (!isSupportedSlot(parts.third) || !supports(value.tag)) continue
                val ownerSet = setById[parts.first] ?: continue
                if (parts.second.isNotEmpty() && ownerSet.layers.none { it.id == parts.second }) continue
                if (!supportsTagReferences(value.tag, parts.first, setById)) continue
                if (!keep(parts, value)) continue
                kept[key] = value
            }
            if (kept.isNotEmpty()) result[elementId] = kept
        }
        return result
    }
}

/**
 * Independent ordered layer activation state. Layers are listed in activation order,
 * so the last entry takes priority. Holds are keyed by owner identity.
 */
internal class CrownLayerStack {
    private val order = ArrayList<String>()
    private val activeView: List<String> = Collections.unmodifiableList(order)
    private val owners = HashMap<String, IdentityHashMap<Any, Boolean>>()
    private val locked = HashSet<String>()

    val active: List<String>
        get() = activeView

    fun hold(id: String, owner: Any, down: Boolean) {
        if (id.isEmpty()) return
        if (down) {
            val set = owners.getOrPut(id) { IdentityHashMap<Any, Boolean>() }
            set[owner] = true
            if (id !in order) order.add(id)
        } else {
            val set = owners[id] ?: return
            if (set.remove(owner) == null) return
            if (set.isEmpty()) {
                owners.remove(id)
                if (id !in locked) order.remove(id)
            }
        }
    }

    fun toggle(id: String) {
        if (id.isEmpty()) return
        if (id in locked) {
            locked.remove(id)
            if (id !in owners) order.remove(id)
        } else {
            locked.add(id)
            if (id !in order) order.add(id)
        }
    }

    fun retain(validIds: Set<String>) {
        order.retainAll(validIds)
        owners.keys.retainAll(validIds)
        locked.retainAll(validIds)
    }

    fun clear() {
        order.clear()
        owners.clear()
        locked.clear()
    }
}

private const val MAX_LABEL_LENGTH = 256
private const val MAX_JSON_LENGTH = 1_048_576
private const val MAX_JSON_DEPTH = 16

private data class RawOverride(
    val setId: String,
    val layerId: String,
    val slot: String,
    val tag: String,
    val label: String
)

private data class ParsedPayload(
    val sets: List<CrownSet>,
    val overrides: List<RawOverride>
)

private fun keyOf(setId: String, layerId: String, slot: String): String = "$setId/$layerId/$slot"

private fun splitKey(key: String): Triple<String, String, String>? {
    val first = key.indexOf('/')
    if (first <= 0) return null
    val second = key.indexOf('/', first + 1)
    if (second < first + 1) return null
    if (key.indexOf('/', second + 1) >= 0) return null
    val setId = key.substring(0, first)
    val layerId = key.substring(first + 1, second)
    val slot = key.substring(second + 1)
    if (setId.isEmpty() || slot.isEmpty()) return null
    return Triple(setId, layerId, slot)
}

private fun validateName(raw: String, kind: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) throw IllegalArgumentException("${kind}名称不能为空")
    if (trimmed.length > CrownContexts.MAX_NAME_LENGTH) {
        throw IllegalArgumentException("${kind}名称不能超过 ${CrownContexts.MAX_NAME_LENGTH} 个字符")
    }
    if (trimmed.any { it.isISOControl() }) {
        throw IllegalArgumentException("${kind}名称不能包含控制字符")
    }
    return trimmed
}

private fun nextId(prefix: String, existing: Set<String>): String {
    var max = 0L
    for (id in existing) {
        if (!id.startsWith(prefix)) continue
        val suffix = id.substring(prefix.length)
        if (suffix.isEmpty() || suffix.any { it !in '0'..'9' }) continue
        val number = suffix.toLongOrNull() ?: continue
        if (number > max) max = number
    }
    var next = if (max == Long.MAX_VALUE) 1L else max + 1
    while ("$prefix$next" in existing) next++
    return "$prefix$next"
}

private fun isPortableValue(
    value: CrownOverride,
    setId: String,
    setById: Map<String, CrownSet>
): Boolean = CrownContexts.supports(value.tag) &&
    supportsTagReferences(value.tag, setId, setById)

private fun supportsTagReferences(
    tag: String,
    setId: String,
    setById: Map<String, CrownSet>
): Boolean = when {
    tag.startsWith("@set:") -> tag.removePrefix("@set:") in setById
    tag.startsWith("@hold:") -> {
        val layerId = tag.removePrefix("@hold:")
        setById[setId]?.layers?.any { it.id == layerId } == true
    }
    tag.startsWith("@toggle:") -> {
        val layerId = tag.removePrefix("@toggle:")
        setById[setId]?.layers?.any { it.id == layerId } == true
    }
    else -> true
}

private fun isValidId(id: String): Boolean =
    id.isNotEmpty() && id.length <= 64 &&
        id.none { it == '/' || it.isWhitespace() || it.isISOControl() }

private fun isValidIdRef(id: String): Boolean = isValidId(id)

private fun isValidStoredName(name: String): Boolean =
    name.isNotEmpty() && name.length <= CrownContexts.MAX_NAME_LENGTH &&
        name.none { it.isISOControl() }

private fun hasNumericSuffix(tag: String, prefix: Char): Boolean =
    tag.length > 1 && tag[0] == prefix && (1 until tag.length).all { tag[it] in '0'..'9' }

private fun boundedNumber(tag: String, prefix: Char): Int? {
    if (!hasNumericSuffix(tag, prefix)) return null
    return tag.substring(1).toIntOrNull()
}

private fun parsePayload(json: String): ParsedPayload? {
    val root = parseStrictJson(json) ?: return null
    if (!root.isJsonObject) return null
    val obj = root.asJsonObject
    if (obj.keySet().any { it != "version" && it != "sets" && it != "overrides" }) return null
    val version = obj.get("version") ?: return null
    if (!version.isJsonPrimitive || !version.asJsonPrimitive.isNumber || version.asString != "1") {
        return null
    }
    val setsElement = obj.get("sets") ?: return null
    if (!setsElement.isJsonArray) return null
    val setsArray = setsElement.asJsonArray
    if (setsArray.size() !in 1..CrownContexts.MAX_SETS) return null
    val sets = ArrayList<CrownSet>(setsArray.size())
    val seenSetIds = HashSet<String>()
    val seenSetNames = HashSet<String>()
    for (setItem in setsArray) {
        if (!setItem.isJsonObject) return null
        val setObj = setItem.asJsonObject
        if (setObj.keySet().any { it != "id" && it != "name" && it != "layers" }) return null
        val setId = setObj.strictString("id") ?: return null
        val setNameRaw = setObj.strictString("name") ?: return null
        val setName = setNameRaw.trim()
        if (!isValidId(setId) || !isValidStoredName(setName)) return null
        if (!seenSetIds.add(setId) || !seenSetNames.add(setName)) return null
        val layersElement = setObj.get("layers") ?: return null
        if (!layersElement.isJsonArray) return null
        val layersArray = layersElement.asJsonArray
        if (layersArray.size() > CrownContexts.MAX_LAYERS) return null
        val layers = ArrayList<CrownLayer>(layersArray.size())
        val seenLayerIds = HashSet<String>()
        val seenLayerNames = HashSet<String>()
        for (layerItem in layersArray) {
            if (!layerItem.isJsonObject) return null
            val layerObj = layerItem.asJsonObject
            if (layerObj.keySet().any { it != "id" && it != "name" }) return null
            val layerId = layerObj.strictString("id") ?: return null
            val layerNameRaw = layerObj.strictString("name") ?: return null
            val layerName = layerNameRaw.trim()
            if (!isValidId(layerId) || !isValidStoredName(layerName)) return null
            if (!seenLayerIds.add(layerId) || !seenLayerNames.add(layerName)) return null
            layers += CrownLayer(layerId, layerName)
        }
        sets += CrownSet(setId, setName, layers)
    }
    val overrides = ArrayList<RawOverride>()
    val overridesElement = obj.get("overrides")
    if (overridesElement != null) {
        if (!overridesElement.isJsonArray) return null
        for (overrideItem in overridesElement.asJsonArray) {
            if (!overrideItem.isJsonObject) continue
            val overrideObj = overrideItem.asJsonObject
            if (overrideObj.keySet() != setOf("setId", "layerId", "slot", "tag", "label")) continue
            val setId = overrideObj.strictString("setId") ?: continue
            val layerId = overrideObj.strictString("layerId") ?: continue
            val slot = overrideObj.strictString("slot") ?: continue
            val tag = overrideObj.strictString("tag") ?: continue
            val label = overrideObj.strictString("label") ?: continue
            if (layerId.isNotEmpty() && !isValidId(layerId)) continue
            if (!CrownContexts.isSupportedSlot(slot) || !CrownContexts.supports(tag)) continue
            if (label.length > MAX_LABEL_LENGTH) continue
            overrides += RawOverride(setId, layerId, slot, tag, label)
        }
    }
    return ParsedPayload(sets, overrides)
}

private fun parseStrictJson(json: String): JsonElement? {
    if (json.isEmpty() || json.length > MAX_JSON_LENGTH) return null
    return try {
        val reader = JsonReader(StringReader(json))
        reader.strictness = Strictness.STRICT
        val value = readStrictValue(reader, 0)
        if (reader.peek() != JsonToken.END_DOCUMENT) null else value
    } catch (_: Exception) {
        null
    }
}

private fun readStrictValue(reader: JsonReader, depth: Int): JsonElement {
    if (depth > MAX_JSON_DEPTH) error("JSON too deep")
    return when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> {
            val obj = JsonObject()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(!obj.has(name)) { "Duplicate field" }
                obj.add(name, readStrictValue(reader, depth + 1))
            }
            reader.endObject()
            obj
        }
        JsonToken.BEGIN_ARRAY -> {
            val array = JsonArray()
            reader.beginArray()
            while (reader.hasNext()) array.add(readStrictValue(reader, depth + 1))
            reader.endArray()
            array
        }
        JsonToken.STRING -> JsonPrimitive(reader.nextString())
        JsonToken.NUMBER -> JsonPrimitive(BigDecimal(reader.nextString()))
        JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
        JsonToken.NULL -> {
            reader.nextNull()
            JsonNull.INSTANCE
        }
        else -> error("Unexpected JSON token")
    }
}

private fun JsonObject.strictString(name: String): String? {
    val value = get(name) ?: return null
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
    return value.asString
}
