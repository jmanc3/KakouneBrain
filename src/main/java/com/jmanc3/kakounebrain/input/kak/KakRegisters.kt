package com.jmanc3.kakounebrain.input.kak

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.RangeMarker

/**
 * Kakoune's register system (src/register_manager.cc + src/main.cc:343-404).
 *
 * Registers hold lists of strings (to support multi-selection).
 * Static registers: a-z (case-insensitive), '"', '^', '@'
 * History registers (reverse chronological, deduplicated, cap 1000): '/', '|', ':', '\'
 * Dynamic registers: '%', '.', '#', '0'-'9', '_'
 */
class KakRegisterManager {
    private val staticRegisters = HashMap<Char, List<String>>()
    private val historyRegisters = HashMap<Char, MutableList<String>>()
    private val markSnapshots = HashMap<Char, SavedMark>()

    companion object {
        const val HISTORY_LIMIT = 1000
        private const val STATIC_NAMES = "abcdefghijklmnopqrstuvwxyz\"^@"
        private const val HISTORY_NAMES = "/|:\\"
        val NAMED_REGISTERS = mapOf(
            "slash" to '/',
            "dquote" to '"',
            "pipe" to '|',
            "caret" to '^',
            "arobase" to '@',
            "percent" to '%',
            "dot" to '.',
            "hash" to '#',
            "underscore" to '_',
            "colon" to ':',
        )
        val REGISTER_DOC = listOf(
            "enter target register",
            "[0-9]: selections capture group",
            "%:     buffer name",
            ".:     selection contents",
            "#:     selection index",
            "_:     null register",
            "\":     default yank/paste register",
            "@:     default macro register",
            "/:     default search register",
            "^:     default mark register",
            "|:     default shell command register",
            "::     last entered command",
        )
    }

    interface RegisterContext {
        val bufferName: String
        val selectionsContent: List<String>
        val selections: KakSelectionList
        fun setCaptures(groupIndex: Int, values: List<String>)
    }

    data class TrackedSelection(
        val anchorMarker: RangeMarker,
        val cursorMarker: RangeMarker,
        val targetColumn: Int,
        val captures: List<String>,
    ) {
        fun dispose() {
            anchorMarker.dispose()
            cursorMarker.dispose()
        }
    }

    class SavedMark(
        val document: Document,
        val fileUrl: String?,
        val entries: List<TrackedSelection>,
        val mainIndex: Int,
    ) {
        fun toSelectionList(): KakSelectionList {
            val buffer = KakBuffer(document.charsSequence, document)
            val sels = entries.map { e ->
                KakSelection(
                    anchor = buffer.clamp(e.anchorMarker.startOffset),
                    cursor = buffer.clamp(e.cursorMarker.startOffset),
                    targetColumn = e.targetColumn,
                    captures = e.captures,
                )
            }
            return KakSelectionList(sels, mainIndex.coerceIn(sels.indices)).sortAndMergeOverlapping()
        }

        fun dispose() {
            entries.forEach { it.dispose() }
        }
    }

    fun resolveName(name: String): Char? {
        if (name.length == 1) {
            val r = normalize(name[0])
            return if (isValid(r)) r else null
        }
        return NAMED_REGISTERS[name]
    }

    fun normalize(reg: Char): Char = KakUnicode.toLower(reg)

    fun isValid(reg: Char): Boolean {
        val r = normalize(reg)
        return r in STATIC_NAMES || r in HISTORY_NAMES || r in "%.#_" || r in '0'..'9'
    }

    fun isMarkRegister(reg: Char): Boolean {
        val r = normalize(reg)
        return r == '^' || r in 'a'..'z'
    }

    fun isMacroRegister(reg: Char): Boolean {
        val r = normalize(reg)
        return r == '@' || r in 'a'..'z'
    }

    fun get(reg: Char, ctx: RegisterContext): List<String> {
        val r = normalize(reg)
        return when {
            r == '_' -> listOf("")
            r == '%' -> listOf(ctx.bufferName)
            r == '.' -> ctx.selectionsContent.ifEmpty { listOf("") }
            r == '#' -> (1..ctx.selections.size).map { it.toString() }
            r in '0'..'9' -> {
                val idx = r - '0'
                ctx.selections.selections.map { it.captures.getOrElse(idx) { "" } }.ifEmpty { listOf("") }
            }
            r in HISTORY_NAMES -> historyRegisters[r]?.takeIf { it.isNotEmpty() }?.toList() ?: listOf("")
            r in STATIC_NAMES -> staticRegisters[r]?.takeIf { it.isNotEmpty() }?.toList() ?: listOf("")
            else -> listOf("")
        }
    }

    fun getMain(reg: Char, ctx: RegisterContext): String {
        val r = normalize(reg)
        val values = get(r, ctx)
        if (values.isEmpty()) return ""
        return if (r in HISTORY_NAMES) {
            values.first()
        } else {
            values[ctx.selections.mainIndex.coerceIn(values.indices)]
        }
    }

    fun set(reg: Char, values: List<String>, ctx: RegisterContext? = null, restoring: Boolean = false) {
        val r = normalize(reg)
        when {
            r == '_' || r == '%' || r == '.' || r == '#' -> return
            r in '0'..'9' -> if (values.isNotEmpty()) ctx?.setCaptures(r - '0', values)
            r in HISTORY_NAMES -> {
                val list = historyRegisters.getOrPut(r) { ArrayList() }
                if (restoring) {
                    list.clear()
                    values.filterTo(list) { it.isNotEmpty() }
                    return
                }
                for (entry in values.asReversed()) {
                    list.remove(entry)
                    list.add(0, entry)
                }
                if (list.size > HISTORY_LIMIT) {
                    list.subList(HISTORY_LIMIT, list.size).clear()
                }
            }
            r in STATIC_NAMES -> {
                staticRegisters[r] = values.toList()
                // Overwriting a mark register with plain strings invalidates any RangeMarker snapshot.
                if (!restoring) {
                    markSnapshots.remove(r)?.dispose()
                }
            }
        }
    }

    fun setSingle(reg: Char, value: String, ctx: RegisterContext? = null) = set(reg, listOf(value), ctx)

    fun save(reg: Char): List<String>? {
        val r = normalize(reg)
        return when {
            r in HISTORY_NAMES -> historyRegisters[r]?.toList() ?: emptyList()
            r in STATIC_NAMES -> staticRegisters[r]?.toList()
            else -> null
        }
    }

    fun restore(reg: Char, saved: List<String>?) {
        val r = normalize(reg)
        when {
            r in HISTORY_NAMES -> set(r, saved ?: emptyList(), restoring = true)
            r in STATIC_NAMES -> {
                if (saved == null) staticRegisters.remove(r) else staticRegisters[r] = saved
            }
        }
    }

    fun saveMark(reg: Char, mark: SavedMark, descValues: List<String>) {
        val r = normalize(reg)
        markSnapshots.remove(r)?.dispose()
        markSnapshots[r] = mark
        staticRegisters[r] = descValues
    }

    fun getMark(reg: Char): SavedMark? = markSnapshots[normalize(reg)]

    fun clearMarksForDocument(document: Document) {
        val it = markSnapshots.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.document === document) {
                entry.value.dispose()
                it.remove()
            }
        }
    }

    fun clear() {
        staticRegisters.clear()
        historyRegisters.clear()
        markSnapshots.values.forEach { it.dispose() }
        markSnapshots.clear()
    }
}
