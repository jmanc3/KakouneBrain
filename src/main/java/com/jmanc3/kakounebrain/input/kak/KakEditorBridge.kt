package com.jmanc3.kakounebrain.input.kak

import com.intellij.application.options.CodeStyle
import com.intellij.openapi.Disposable
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.CaretState
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.jmanc3.kakounebrain.KakOnFileOpen
import com.jmanc3.kakounebrain.input.implementation.other.State
import javax.swing.KeyStroke

private val undoGroupCounter = java.util.concurrent.atomic.AtomicLong(0)

fun nextUndoGroupId(): String = "KakouneBrain.group.${undoGroupCounter.incrementAndGet()}"

enum class InsertMode {
    INSERT,
    APPEND,
    REPLACE,
    INSERT_AT_LINE_BEGIN,
    APPEND_AT_LINE_END,
    OPEN_LINE_BELOW,
    OPEN_LINE_ABOVE,
}

data class NormalParams(
    val count: Int = 0,
    val reg: Char = '\u0000',
    val hooksDisabled: Boolean = false,
) {
    fun effectiveCount(default: Int = 1): Int = if (count > 0) count else default
    fun effectiveReg(default: Char): Char = if (reg != '\u0000') reg else default
}

data class LastInsert(
    val mode: InsertMode,
    val count: Int,
    val keys: List<KeyStroke>,
    val disableHooks: Boolean = false,
)

class InsertSession(
    val mode: InsertMode,
    val count: Int,
    val restoreCursor: Boolean,
    val recordForRepeat: Boolean,
    val disableHooks: Boolean = false,
    var undoGroupId: String = nextUndoGroupId(),
    val beforeSelections: KakSelectionList? = null,
    val beforeTracked: TrackedSelectionList? = null,
    val anchorMarkers: MutableList<RangeMarker> = ArrayList(),
    val autoIndentLineMarkers: MutableList<RangeMarker> = ArrayList(),
    val recordedKeys: MutableList<KeyStroke> = ArrayList(),
) {
    var beforeTrackedConsumed: Boolean = false

    fun dropAnchors() {
        anchorMarkers.forEach { it.dispose() }
        anchorMarkers.clear()
    }

    fun dispose() {
        dropAnchors()
        autoIndentLineMarkers.forEach { it.dispose() }
        autoIndentLineMarkers.clear()
        if (!beforeTrackedConsumed) {
            beforeTracked?.dispose()
            beforeTrackedConsumed = true
        }
    }
}

class TrackedSelectionList(
    val document: Document,
    val fileUrl: String?,
    private val entries: List<KakRegisterManager.TrackedSelection>,
    val mainIndex: Int,
) {
    fun toSelectionList(): KakSelectionList? {
        if (entries.isEmpty()) return null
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

    companion object {
        fun capture(editor: Editor, list: KakSelectionList): TrackedSelectionList {
            val doc = editor.document
            val len = doc.textLength
            val url = FileDocumentManager.getInstance().getFile(doc)?.url
            val entries = list.selections.map { sel ->
                val a = doc.createRangeMarker(sel.anchor.coerceIn(0, len), sel.anchor.coerceIn(0, len))
                val c = doc.createRangeMarker(sel.cursor.coerceIn(0, len), sel.cursor.coerceIn(0, len))
                KakRegisterManager.TrackedSelection(a, c, sel.targetColumn, sel.captures)
            }
            return TrackedSelectionList(doc, url, entries, list.mainIndex)
        }

        fun captureForMark(editor: Editor, list: KakSelectionList): KakRegisterManager.SavedMark {
            val doc = editor.document
            val len = doc.textLength
            val url = FileDocumentManager.getInstance().getFile(doc)?.url
            val entries = list.selections.map { sel ->
                val a = doc.createRangeMarker(sel.anchor.coerceIn(0, len), sel.anchor.coerceIn(0, len))
                val c = doc.createRangeMarker(sel.cursor.coerceIn(0, len), sel.cursor.coerceIn(0, len))
                KakRegisterManager.TrackedSelection(a, c, sel.targetColumn, sel.captures)
            }
            return KakRegisterManager.SavedMark(doc, url, entries, list.mainIndex)
        }
    }
}

/**
 * Per-editor selection undo/redo tree (modeled after Context::SelectionHistory in src/context.cc).
 */
class KakSelectionHistory {
    private class Node(
        var snapshot: TrackedSelectionList,
        var parent: Int,
        var redoChild: Int = -1,
    )

    private val nodes = ArrayList<Node>()
    private var currentId = -1
    private val maxNodes = 500

    fun recordBeforeChange(editor: Editor, before: KakSelectionList, after: KakSelectionList) {
        if (before.sameRanges(after)) return
        val beforeTracked = TrackedSelectionList.capture(editor, before)
        commitChange(editor, before, beforeTracked, after)
    }

    fun commitChange(
        editor: Editor,
        beforeRaw: KakSelectionList,
        beforeTracked: TrackedSelectionList,
        after: KakSelectionList,
    ) {
        if (beforeRaw.sameRanges(after)) {
            beforeTracked.dispose()
            return
        }
        if (currentId == -1) {
            nodes.add(Node(beforeTracked, -1))
            currentId = 0
        } else {
            val cur = nodes[currentId].snapshot.toSelectionList()
            val updatedBefore = beforeTracked.toSelectionList()
            if (cur == null || updatedBefore == null || !cur.sameRanges(updatedBefore)) {
                nodes[currentId].snapshot.dispose()
                nodes[currentId].snapshot = beforeTracked
            } else {
                beforeTracked.dispose()
            }
        }
        val newNode = Node(TrackedSelectionList.capture(editor, after), currentId)
        val nextId = nodes.size
        nodes.add(newNode)
        nodes[currentId].redoChild = nextId
        currentId = nextId
        trimIfNeeded()
    }

    fun undo(current: KakSelectionList): KakSelectionList? {
        if (currentId < 0) return null
        var id = currentId
        while (true) {
            val parent = nodes[id].parent
            if (parent < 0) return null
            nodes[parent].redoChild = id
            currentId = parent
            id = parent
            val restored = nodes[id].snapshot.toSelectionList()
            if (restored != null && !restored.sameRanges(current)) return restored
        }
    }

    fun redo(current: KakSelectionList): KakSelectionList? {
        if (currentId < 0) return null
        var id = currentId
        while (true) {
            val child = nodes[id].redoChild
            if (child < 0) return null
            currentId = child
            id = child
            val restored = nodes[id].snapshot.toSelectionList()
            if (restored != null && !restored.sameRanges(current)) return restored
        }
    }

    private fun trimIfNeeded() {
        if (nodes.size <= maxNodes) return
        val drop = nodes.size - maxNodes
        for (i in 0 until drop) {
            nodes[i].snapshot.dispose()
        }
        nodes.subList(0, drop).clear()
        for (node in nodes) {
            node.parent = (node.parent - drop).coerceAtLeast(-1)
            node.redoChild = (node.redoChild - drop).coerceAtLeast(-1)
        }
        currentId = (currentId - drop).coerceIn(-1, nodes.size - 1)
    }

    fun dispose() {
        nodes.forEach { it.snapshot.dispose() }
        nodes.clear()
        currentId = -1
    }
}

/**
 * Jump list matching JumpList in src/context.cc:103-155.
 */
class KakJumpList {
    private val jumps = ArrayList<TrackedSelectionList>()
    private var current = 0
    private val maxJumps = 200

    data class JumpResult(
        val fileUrl: String?,
        val document: Document,
        val selections: KakSelectionList,
        val index: Int,
        val total: Int,
    )

    fun push(editor: Editor, list: KakSelectionList) {
        if (current < jumps.size) {
            for (i in current + 1 until jumps.size) jumps[i].dispose()
            if (current + 1 < jumps.size) jumps.subList(current + 1, jumps.size).clear()
        }
        val doc = editor.document
        val it = jumps.iterator()
        while (it.hasNext()) {
            val existing = it.next()
            val exList = existing.toSelectionList()
            if (existing.document === doc && exList != null && exList.sameRanges(list)) {
                existing.dispose()
                it.remove()
            }
        }
        jumps.add(TrackedSelectionList.capture(editor, list))
        while (jumps.size > maxJumps) {
            jumps.removeAt(0).dispose()
        }
        current = jumps.size
    }

    fun backward(editor: Editor, currentList: KakSelectionList, count: Int): JumpResult? {
        val doc = editor.document
        val shouldPush = current == jumps.size || run {
            val cur = jumps.getOrNull(current)
            cur == null || cur.document !== doc || cur.toSelectionList()?.sameRanges(currentList) != true
        }
        if (shouldPush) push(editor, currentList)
        val steps = count.coerceAtLeast(1) + if (shouldPush) 1 else 0
        if (current - steps < 0) return null
        current -= steps
        val entry = jumps[current]
        val sels = entry.toSelectionList() ?: return null
        return JumpResult(entry.fileUrl, entry.document, sels, current, (jumps.size - 1).coerceAtLeast(0))
    }

    fun forward(count: Int): JumpResult? {
        val steps = count.coerceAtLeast(1)
        if (current == jumps.size || current + steps >= jumps.size) return null
        current += steps
        val entry = jumps[current]
        val sels = entry.toSelectionList() ?: return null
        return JumpResult(entry.fileUrl, entry.document, sels, current, (jumps.size - 1).coerceAtLeast(0))
    }

    fun forgetDocument(document: Document) {
        var i = 0
        while (i < jumps.size) {
            if (jumps[i].document === document) {
                if (i < current) current--
                else if (i == current) current = jumps.size - 1
                jumps.removeAt(i).dispose()
            } else {
                i++
            }
        }
        current = current.coerceIn(0, jumps.size)
    }

    fun dispose() {
        jumps.forEach { it.dispose() }
        jumps.clear()
        current = 0
    }
}

internal data class CaretSnapshotEntry(
    val offset: Int,
    val selStart: Int,
    val selEnd: Int,
)

/**
 * Per-editor Kakoune state attached to [State]. Disposed when the editor detaches or plugin disables.
 */
class KakEditorState : Disposable {
    var pendingParams: NormalParams = NormalParams()
    var hooksDisabled: Boolean = false
    var insertSession: InsertSession? = null
    var lastInsert: LastInsert? = null
    var repeatingInsert: Boolean = false
    var lastSelect: ((Editor, State) -> Unit)? = null

    // One-shot Normal mode entered via <a-;> from Insert or Prompt mode.
    var returnToInsertAfterNormal: Boolean = false
    var returnToPromptAfterNormal: Boolean = false
    var suspendedInsertSession: InsertSession? = null
    var pendingOneShotPopOnReturn: Boolean = false

    // Active prompt or next-key menu (owned by KakCommands).
    var activeNextKey: ActiveNextKey? = null
    var activePrompt: ActivePrompt? = null
    var suspendedPrompt: ActivePrompt? = null

    // Status message shown in the bottom-left overlay (cleared on next key).
    var statusMessage: String? = null
    var statusIsError: Boolean = false

    // Whether the editor currently tracks a canonical KakSelectionList matching its CaretModel.
    internal var cachedSelections: KakSelectionList? = null
    internal var cachedDocStamp: Long = -1L
    internal var cachedCaretSnapshot: List<CaretSnapshotEntry> = emptyList()
    internal var syncingCarets: Boolean = false

    val selectionHistory = KakSelectionHistory()
    val jumpList = KakJumpList()

    fun hasPendingInput(): Boolean = activeNextKey != null || activePrompt != null

    fun clearParams() {
        pendingParams = NormalParams()
        hooksDisabled = false
    }

    fun invalidateSelectionCache() {
        cachedSelections = null
        cachedDocStamp = -1L
        cachedCaretSnapshot = emptyList()
    }

    override fun dispose() {
        insertSession?.dispose()
        insertSession = null
        suspendedInsertSession?.dispose()
        suspendedInsertSession = null
        activeNextKey = null
        activePrompt = null
        suspendedPrompt = null
        lastSelect = null
        selectionHistory.dispose()
        jumpList.dispose()
        invalidateSelectionCache()
    }
}

class ActiveNextKey(
    val title: String,
    val infoLines: List<String>,
    val locked: Boolean = false,
    val handler: (KakKey) -> Boolean,
)

class ActivePrompt(
    val label: String,
    val lineEditor: KakLineEditor,
    val historyReg: Char,
    val dropBlankPrefix: Boolean,
    val defaultValue: String,
    var isError: Boolean = false,
    var historyIndex: Int = -1,
    var historyPrefix: String = "",
    var wasInteractive: Boolean = true,
    val onEvent: (String, PromptEvent) -> Unit,
)

object KakEditorBridge {
    fun stateOf(editor: Editor): State? = editor.getUserData(KakOnFileOpen.kakStateKey)

    fun kakState(editor: Editor): KakEditorState? = stateOf(editor)?.kak

    fun buffer(editor: Editor): KakBuffer = KakBuffer(editor.document.charsSequence, editor.document)

    fun tabSize(editor: Editor): Int = editor.settings.getTabSize(editor.project).coerceAtLeast(1)

    fun useTabs(editor: Editor): Boolean {
        val project = editor.project
        if (project != null) {
            val file = FileDocumentManager.getInstance().getFile(editor.document)
            if (file != null) {
                return CodeStyle.getIndentOptions(project, file).USE_TAB_CHARACTER
            }
        }
        return editor.settings.isUseTabCharacter(project)
    }

    fun indentWidth(editor: Editor): Int {
        val project = editor.project
        if (project != null) {
            val file = FileDocumentManager.getInstance().getFile(editor.document)
            if (file != null) {
                val opts = CodeStyle.getIndentOptions(project, file)
                if (opts.USE_TAB_CHARACTER) return 0
                return opts.INDENT_SIZE.coerceAtLeast(1)
            }
        }
        return if (editor.settings.isUseTabCharacter(project)) 0 else tabSize(editor)
    }

    fun bufferDisplayName(editor: Editor): String {
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return "*scratch*"
        val base = editor.project?.basePath
        val path = file.path
        if (base != null && path.startsWith("$base/")) return path.removePrefix("$base/")
        return file.name
    }

    fun registerContext(editor: Editor, state: State, overrideList: KakSelectionList? = null): KakRegisterManager.RegisterContext {
        val buf = buffer(editor)
        val list = overrideList ?: readSelections(editor, state)
        return object : KakRegisterManager.RegisterContext {
            override val bufferName: String get() = bufferDisplayName(editor)
            override val selectionsContent: List<String> get() = list.selections.map { buf.slice(it) }
            override val selections: KakSelectionList get() = list
            override fun setCaptures(groupIndex: Int, values: List<String>) {
                val cur = readSelections(editor, state)
                val updated = cur.selections.mapIndexed { idx, sel ->
                    val caps = sel.captures.toMutableList()
                    while (caps.size <= groupIndex) caps.add("")
                    caps[groupIndex] = if (values.isEmpty()) "" else values[idx.coerceAtMost(values.size - 1)]
                    sel.copy(captures = caps)
                }
                writeSelections(editor, state, KakSelectionList(updated, cur.mainIndex), recordHistory = false, scroll = false)
            }
        }
    }

    internal fun snapshotCarets(editor: Editor): List<CaretSnapshotEntry> =
        editor.caretModel.allCarets.map { c ->
            CaretSnapshotEntry(c.offset, if (c.hasSelection()) c.selectionStart else -1, if (c.hasSelection()) c.selectionEnd else -1)
        }

    fun readSelections(editor: Editor, state: State): KakSelectionList {
        val ks = state.kak
        val doc = editor.document
        val stamp = doc.modificationStamp
        val snap = snapshotCarets(editor)
        val cached = ks.cachedSelections
        if (cached != null && ks.cachedDocStamp == stamp && ks.cachedCaretSnapshot == snap) {
            return cached.clamp(buffer(editor))
        }
        val buf = buffer(editor)
        val carets = editor.caretModel.allCarets
        if (carets.isEmpty()) {
            val single = KakSelectionList.single(buf.clamp(editor.caretModel.offset))
            ks.cachedSelections = single
            ks.cachedDocStamp = stamp
            ks.cachedCaretSnapshot = snap
            return single
        }
        val primary = editor.caretModel.primaryCaret
        var mainIdx = 0
        val sels = carets.mapIndexed { idx, caret ->
            if (caret === primary) mainIdx = idx
            caretToSelection(buf, caret)
        }
        val list = KakSelectionList(sels, mainIdx).sort()
        ks.cachedSelections = list
        ks.cachedDocStamp = stamp
        ks.cachedCaretSnapshot = snap
        return list
    }

    private fun caretToSelection(buf: KakBuffer, caret: Caret): KakSelection {
        if (buf.isEmpty) return KakSelection(0, 0)
        if (!caret.hasSelection()) {
            val pos = buf.clamp(caret.offset)
            return KakSelection(pos, pos)
        }
        val start = buf.clamp(caret.selectionStart)
        val rawEnd = caret.selectionEnd.coerceIn(0, buf.length)
        if (rawEnd <= start + 1) {
            return KakSelection(start, start)
        }
        val max = buf.clamp(rawEnd - 1)
        return if (caret.offset <= start) {
            KakSelection(max, start)
        } else {
            KakSelection(start, max)
        }
    }

    fun writeSelections(
        editor: Editor,
        state: State,
        list: KakSelectionList,
        recordHistory: Boolean = true,
        scroll: Boolean = true,
        scrollType: ScrollType = ScrollType.MAKE_VISIBLE,
    ) {
        if (editor.isDisposed) return
        val ks = state.kak
        val buf = buffer(editor)
        val clamped = list.clamp(buf)
        if (recordHistory) {
            val before = readSelections(editor, state)
            ks.selectionHistory.recordBeforeChange(editor, before, clamped)
        }

        // Build CaretStates for IntelliJ, keeping the main selection last so CaretModel treats it as primaryCaret.
        val orderedIndices = ArrayList<Int>(clamped.size)
        for (i in clamped.selections.indices) {
            if (i != clamped.mainIndex) orderedIndices.add(i)
        }
        orderedIndices.add(clamped.mainIndex)

        val states = ArrayList<CaretState>(orderedIndices.size)
        val seenOffsets = HashSet<Int>(orderedIndices.size)
        val docLen = editor.document.textLength
        for (i in orderedIndices) {
            val sel = clamped.selections[i]
            val cursor = if (docLen == 0) 0 else sel.cursor.coerceIn(0, docLen - 1)
            // IntelliJ CaretModel merges carets at the exact same offset; if duplicates exist (e.g. via '+'),
            // still keep the full list in ks.cachedSelections for Normal-mode operations.
            if (!seenOffsets.add(cursor) && i != clamped.mainIndex) continue
            val caretPos = editor.offsetToLogicalPosition(cursor)
            if (docLen == 0 || sel.anchor == sel.cursor) {
                states.add(CaretState(caretPos, caretPos, caretPos))
            } else {
                val min = sel.min.coerceIn(0, docLen - 1)
                val maxExcl = buf.charNext(sel.max.coerceIn(0, docLen - 1)).coerceAtMost(docLen)
                if (maxExcl <= min + 1) {
                    states.add(CaretState(caretPos, caretPos, caretPos))
                } else {
                    val startPos = editor.offsetToLogicalPosition(min)
                    val endPos = editor.offsetToLogicalPosition(maxExcl)
                    states.add(CaretState(caretPos, startPos, endPos))
                }
            }
        }

        ks.syncingCarets = true
        try {
            editor.caretModel.setCaretsAndSelections(states, false)
            for (caret in editor.caretModel.allCarets) {
                if (caret.hasSelection() && caret.selectionStart == caret.selectionEnd) {
                    caret.removeSelection()
                }
            }
            applyCaretVisuals(editor, state.mode, clamped.main.cursor)
        } finally {
            ks.syncingCarets = false
        }

        ks.cachedSelections = clamped
        ks.cachedDocStamp = editor.document.modificationStamp
        ks.cachedCaretSnapshot = snapshotCarets(editor)

        if (scroll) {
            expandCollapsedFoldAt(editor, clamped.main.cursor)
            scrollToOffset(editor, clamped.main.cursor, scrollType)
        }
    }

    fun expandCollapsedFoldAt(editor: Editor, offset: Int) {
        if (editor.isDisposed) return
        val clamped = offset.coerceIn(0, editor.document.textLength)
        val folding = editor.foldingModel
        val region = folding.getCollapsedRegionAtOffset(clamped) ?: return
        folding.runBatchFoldingOperation {
            region.isExpanded = true
        }
    }

    fun applyCaretVisuals(editor: Editor, mode: State.Mode, mainCursorOffset: Int = -1) {
        if (editor.isDisposed) return
        val carets = editor.caretModel.allCarets
        val primary = editor.caretModel.primaryCaret
        val primaryAttr = if (mode == State.Mode.INSERT) State.INSERT_CARET else State.NORMAL_CARET
        val secondaryAttr = if (mode == State.Mode.INSERT) State.SECONDARY_INSERT_CARET else State.SECONDARY_NORMAL_CARET
        for (caret in carets) {
            val isMain = if (carets.size == 1) true
            else if (mainCursorOffset >= 0) caret.offset == mainCursorOffset
            else caret === primary
            caret.setVisualAttributes(if (isMain) primaryAttr else secondaryAttr)
        }
    }

    fun scrollToOffset(editor: Editor, offset: Int, scrollType: ScrollType = ScrollType.MAKE_VISIBLE) {
        if (editor.isDisposed) return
        val settings = editor.settings
        val refrain = settings.isRefrainFromScrolling
        try {
            if (refrain) settings.isRefrainFromScrolling = false
            val clamped = offset.coerceIn(0, editor.document.textLength)
            editor.scrollingModel.scrollTo(editor.offsetToLogicalPosition(clamped), scrollType)
        } finally {
            if (refrain) settings.isRefrainFromScrolling = true
        }
    }

    fun runWrite(editor: Editor, name: String, groupId: String? = null, action: () -> Unit) {
        WriteCommandAction.runWriteCommandAction(editor.project, name, groupId, Runnable {
            action()
        })
    }

    fun runCommand(editor: Editor, name: String, groupId: String?, action: () -> Unit) {
        val processor = CommandProcessor.getInstance()
        if (processor.isCommandInProgress) {
            action()
        } else {
            processor.executeCommand(editor.project, action, name, groupId)
        }
    }

    /**
     * Erase all selections in a single WriteCommandAction (matching SelectionList::erase in src/selection.cc).
     * Returns the resulting collapsed single-char selection list.
     */
    fun eraseSelections(editor: Editor, state: State, commandName: String = "Delete", recordHistory: Boolean = true): KakSelectionList {
        val before = readSelections(editor, state)
        val beforeTracked = if (recordHistory) TrackedSelectionList.capture(editor, before) else null
        val merged = before.sortAndMergeOverlapping()
        var resultList = merged
        runWrite(editor, commandName) {
            val doc = editor.document
            val updated = ArrayList<KakSelection>(merged.size)
            var delta = 0
            for (sel in merged.selections) {
                if (doc.textLength == 0) {
                    updated.add(KakSelection(0, 0))
                    continue
                }
                val buf = KakBuffer(doc.charsSequence, doc)
                val min = (sel.min + delta).coerceIn(0, buf.backOffset)
                val max = (sel.max + delta).coerceIn(min, buf.backOffset)
                val endExcl = buf.charNext(max).coerceAtMost(doc.textLength)
                doc.deleteString(min, endExcl)
                delta -= (endExcl - min)
                val newPos = if (doc.textLength == 0) 0 else min.coerceIn(0, doc.textLength - 1)
                updated.add(KakSelection(newPos, newPos))
            }
            val finalBuf = KakBuffer(doc.charsSequence, doc)
            resultList = KakSelectionList(updated, merged.mainIndex.coerceIn(updated.indices)).clamp(finalBuf)
        }
        if (beforeTracked != null) {
            state.kak.selectionHistory.commitChange(editor, before, beforeTracked, resultList)
        }
        writeSelections(editor, state, resultList, recordHistory = false)
        return resultList
    }

    /**
     * Erase selections for InsertMode.REPLACE ('c' / '<a-c>'), returning exact raw caret offsets in [0, textLength].
     */
    fun eraseSelectionsForInsert(
        editor: Editor,
        state: State,
        commandName: String = "Change",
        groupId: String? = null,
    ): Pair<List<Int>, Int> {
        val before = readSelections(editor, state)
        val merged = before.sortAndMergeOverlapping()
        val offsets = ArrayList<Int>(merged.size)
        runWrite(editor, commandName, groupId) {
            val doc = editor.document
            var delta = 0
            for (sel in merged.selections) {
                if (doc.textLength == 0) {
                    offsets.add(0)
                    continue
                }
                val buf = KakBuffer(doc.charsSequence, doc)
                val min = (sel.min + delta).coerceIn(0, doc.textLength)
                val max = (sel.max + delta).coerceIn(min.coerceAtMost(buf.backOffset), buf.backOffset)
                val endExcl = if (min >= doc.textLength) doc.textLength else buf.charNext(max).coerceAtMost(doc.textLength)
                if (endExcl > min) {
                    doc.deleteString(min, endExcl)
                    delta -= (endExcl - min)
                }
                offsets.add(min.coerceIn(0, doc.textLength))
            }
        }
        return offsets to merged.mainIndex.coerceIn(offsets.indices)
    }

    /**
     * Replace each selection [min, charNext(max)) with strings[index] (or last/cycled),
     * selecting the newly inserted text while preserving selection direction.
     */
    fun replaceSelections(
        editor: Editor,
        state: State,
        strings: List<String>,
        cycle: Boolean = false,
        commandName: String = "Replace",
        recordHistory: Boolean = true,
    ): KakSelectionList {
        val before = readSelections(editor, state)
        if (strings.isEmpty()) return before
        val beforeTracked = if (recordHistory) TrackedSelectionList.capture(editor, before) else null
        val sorted = before.sortAndMergeOverlapping()
        var resultList = sorted
        runWrite(editor, commandName) {
            val doc = editor.document
            val updated = ArrayList<KakSelection>(sorted.size)
            var delta = 0
            for (i in sorted.selections.indices) {
                val sel = sorted.selections[i]
                val replacement = if (cycle) strings[i % strings.size] else strings[i.coerceAtMost(strings.size - 1)]
                val curLen = doc.textLength
                val min: Int
                val endExcl: Int
                if (curLen == 0) {
                    min = 0
                    endExcl = 0
                } else {
                    val buf = KakBuffer(doc.charsSequence, doc)
                    min = (sel.min + delta).coerceIn(0, curLen)
                    val max = (sel.max + delta).coerceIn(min.coerceAtMost(buf.backOffset), buf.backOffset)
                    endExcl = if (min >= curLen) curLen else buf.charNext(max).coerceAtMost(curLen)
                }
                doc.replaceString(min, endExcl, replacement)
                delta += replacement.length - (endExcl - min)
                val newEndExcl = min + replacement.length
                val newBuf = KakBuffer(doc.charsSequence, doc)
                val newSel = if (replacement.isNotEmpty()) {
                    val last = newBuf.charPrev(newEndExcl).coerceAtLeast(min)
                    if (sel.isForward) KakSelection(min, last) else KakSelection(last, min)
                } else {
                    val pos = newBuf.clamp(min)
                    KakSelection(pos, pos)
                }
                updated.add(newSel)
            }
            val finalBuf = KakBuffer(doc.charsSequence, doc)
            resultList = KakSelectionList(updated, sorted.mainIndex.coerceIn(updated.indices)).clamp(finalBuf)
        }
        if (beforeTracked != null) {
            state.kak.selectionHistory.commitChange(editor, before, beforeTracked, resultList)
        }
        writeSelections(editor, state, resultList, recordHistory = false)
        return resultList
    }

    /**
     * Opens (or returns the editor for) the file given by [fileUrl], if different from [editor].
     */
    fun openEditorByUrl(editor: Editor, fileUrl: String?, fallbackDoc: Document?): Editor? {
        if (fallbackDoc != null && fallbackDoc === editor.document) return editor
        val project = editor.project ?: return null
        val vf = fileUrl?.let { VirtualFileManager.getInstance().findFileByUrl(it) }
            ?: fallbackDoc?.let { FileDocumentManager.getInstance().getFile(it) }
            ?: return null
        val fem = FileEditorManager.getInstance(project)
        val opened = fem.openFile(vf, true)
        for (fe in opened) {
            if (fe is com.intellij.openapi.fileEditor.TextEditor) return fe.editor
        }
        return fem.selectedTextEditor
    }
}
