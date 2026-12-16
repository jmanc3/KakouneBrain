package com.jmanc3.kakounebrain.input.kak

import com.intellij.codeInsight.completion.CompletionPhase
import com.intellij.codeInsight.completion.impl.CompletionServiceImpl
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.CaretState
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCoreUtil
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.VisualPosition
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.jmanc3.kakounebrain.KakOnFileOpen
import com.jmanc3.kakounebrain.input.KakInput
import com.jmanc3.kakounebrain.input.implementation.executeAction
import com.jmanc3.kakounebrain.input.implementation.other.State
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import javax.swing.KeyStroke

/**
 * Full modal command dispatcher ported from Kakoune's src/normal.cc and src/input_handler.cc.
 */
object KakCommands {
    private enum class PasteMode { INSERT, APPEND, REPLACE }
    private enum class CombineOp { APPEND, UNION, INTERSECT, LEFTMOST, RIGHTMOST, LONGEST, SHORTEST }

    private fun registers(): KakRegisterManager = KakInput.getInstance().registers

    fun setStatus(editor: Editor, state: State, message: String?, isError: Boolean = false) {
        state.kak.statusMessage = message
        state.kak.statusIsError = isError
        refreshOverlays(editor, state)
    }

    fun clearStatus(editor: Editor, state: State) {
        if (state.kak.statusMessage != null) {
            state.kak.statusMessage = null
            state.kak.statusIsError = false
        }
    }

    fun refreshOverlays(editor: Editor, state: State) {
        val input = KakInput.getInstance() ?: return
        if (editor.isDisposed) return
        val ks = state.kak

        val nextKey = ks.activeNextKey
        if (nextKey != null && nextKey.infoLines.isNotEmpty()) {
            input.menuRenderer.text.clear()
            input.menuRenderer.text.addAll(nextKey.infoLines)
            input.menuRenderer.showIt(editor)
        } else {
            input.menuRenderer.hideIt(editor)
        }

        val prompt = ks.activePrompt
        if (prompt != null) {
            input.promptRenderer.showPrompt(
                editor,
                prompt.label,
                prompt.lineEditor.line,
                prompt.lineEditor.cursorPos,
                prompt.defaultValue,
                prompt.isError,
            )
            return
        }

        val parts = ArrayList<String>()
        if (input.macro.isRecording) {
            parts.add("Recording (${input.macro.recordingRegister})")
        }
        if (ks.pendingParams.count != 0) {
            parts.add("param=${ks.pendingParams.count}")
        }
        if (ks.pendingParams.reg != '\u0000') {
            parts.add("reg=${ks.pendingParams.reg}")
        }
        if (ks.hooksDisabled) {
            parts.add("no-hooks")
        }
        val status = ks.statusMessage
        if (status != null) {
            parts.add(status)
        }

        if (parts.isNotEmpty()) {
            input.promptRenderer.showStatus(editor, parts.joinToString("  |  "), ks.statusIsError)
        } else {
            input.promptRenderer.hideIt(editor)
        }
    }

    fun hasPendingInput(editor: Editor?): Boolean {
        if (editor == null || editor.isDisposed) return false
        return KakEditorBridge.stateOf(editor)?.kak?.hasPendingInput() == true
    }

    fun hasActivePrompt(editor: Editor?): Boolean {
        if (editor == null || editor.isDisposed) return false
        return KakEditorBridge.stateOf(editor)?.kak?.activePrompt != null
    }

    fun cancelPending(editor: Editor) {
        if (editor.isDisposed) return
        val state = KakEditorBridge.stateOf(editor) ?: return
        val ks = state.kak
        val hadNextKey = ks.activeNextKey != null
        ks.activeNextKey = null
        val prompt = ks.activePrompt
        if (prompt != null) {
            ks.activePrompt = null
            prompt.onEvent(prompt.lineEditor.line, PromptEvent.ABORT)
        }
        if (hadNextKey || prompt != null) {
            finishOneShotNormalIfNeeded(editor, state)
        }
        refreshOverlays(editor, state)
    }

    fun enterInsertMode(
        editor: Editor,
        state: State,
        mode: InsertMode,
        count: Int = 0,
        recordForRepeat: Boolean = true,
        disableHooks: Boolean = false,
    ) {
        if (editor.isDisposed) return
        val ks = state.kak
        val doc = editor.document
        if (!doc.isWritable) {
            setStatus(editor, state, "buffer is read-only", isError = true)
            return
        }
        val before = KakEditorBridge.readSelections(editor, state).sort()
        ks.returnToInsertAfterNormal = false
        ks.pendingOneShotPopOnReturn = false
        ks.suspendedInsertSession?.dispose()
        ks.suspendedInsertSession = null
        ks.insertSession?.dispose()
        val session = InsertSession(
            mode = mode,
            count = count,
            restoreCursor = mode == InsertMode.APPEND,
            recordForRepeat = recordForRepeat && !ks.repeatingInsert && !KakInput.getInstance().macro.isExecutingMacro,
            disableHooks = disableHooks,
            beforeSelections = before,
            beforeTracked = TrackedSelectionList.capture(editor, before),
        )
        ks.insertSession = session

        val caretOffsets = ArrayList<Int>()
        var mainIdx = before.mainIndex
        val buf = KakEditorBridge.buffer(editor)

        when (mode) {
            InsertMode.INSERT -> {
                for (sel in before.selections) {
                    val min = if (buf.isEmpty) 0 else buf.clamp(sel.min)
                    val max = if (buf.isEmpty) 0 else buf.clamp(sel.max)
                    caretOffsets.add(min)
                    // Track max with greedyToLeft = false so inserting at min shifts anchor right.
                    val marker = doc.createRangeMarker(max, max)
                    marker.isGreedyToLeft = false
                    session.anchorMarkers.add(marker)
                }
            }
            InsertMode.APPEND -> {
                for (sel in before.selections) {
                    val min = if (buf.isEmpty) 0 else buf.clamp(sel.min)
                    val max = if (buf.isEmpty) 0 else buf.clamp(sel.max)
                    val insertPos = if (buf.isEmpty) 0 else buf.charNext(max).coerceAtMost(doc.textLength)
                    caretOffsets.add(insertPos)
                    val marker = doc.createRangeMarker(min, min)
                    marker.isGreedyToLeft = true
                    session.anchorMarkers.add(marker)
                }
            }
            InsertMode.REPLACE -> {
                val (offsets, mIdx) = KakEditorBridge.eraseSelectionsForInsert(editor, state, "Change", session.undoGroupId)
                caretOffsets.addAll(offsets)
                mainIdx = mIdx
            }
            InsertMode.INSERT_AT_LINE_BEGIN -> {
                for (sel in before.selections) {
                    val line = buf.lineOf(sel.min)
                    val lineStart = buf.lineStart(line)
                    val contentEnd = buf.lineContentEnd(line)
                    var pos = lineStart
                    while (pos < contentEnd && (buf[pos] == ' ' || buf[pos] == '\t')) pos++
                    caretOffsets.add(if (pos < contentEnd) pos else lineStart)
                }
            }
            InsertMode.APPEND_AT_LINE_END -> {
                for (sel in before.selections) {
                    val line = buf.lineOf(sel.max)
                    caretOffsets.add(buf.lineContentEnd(line))
                }
            }
            InsertMode.OPEN_LINE_BELOW -> {
                val (offsets, mIdx) = openLines(editor, state, before, above = false, count = count.coerceAtLeast(1), session = session)
                caretOffsets.addAll(offsets)
                mainIdx = mIdx
            }
            InsertMode.OPEN_LINE_ABOVE -> {
                val (offsets, mIdx) = openLines(editor, state, before, above = true, count = count.coerceAtLeast(1), session = session)
                caretOffsets.addAll(offsets)
                mainIdx = mIdx
            }
        }

        if (caretOffsets.isEmpty()) caretOffsets.add(0)
        placeInsertCarets(editor, state, caretOffsets, mainIdx)
        KakOnFileOpen.setMode(editor, State.Mode.INSERT)
        KakEditorBridge.applyCaretVisuals(editor, State.Mode.INSERT, caretOffsets[mainIdx.coerceIn(caretOffsets.indices)])
        ks.invalidateSelectionCache()
        if (caretOffsets.isNotEmpty()) {
            KakEditorBridge.scrollToOffset(editor, caretOffsets[mainIdx.coerceIn(caretOffsets.indices)])
        }
        refreshOverlays(editor, state)
    }

    private fun openLines(
        editor: Editor,
        state: State,
        before: KakSelectionList,
        above: Boolean,
        count: Int,
        session: InsertSession,
    ): Pair<List<Int>, Int> {
        val doc = editor.document
        val commandName = if (above) "Open line above" else "Open line below"
        if (session.disableHooks) {
            val caretOffsets = ArrayList<Int>(before.size * count)
            val newLines = "\n".repeat(count)
            KakEditorBridge.runWrite(editor, commandName, session.undoGroupId) {
                var delta = 0
                for (sel in before.selections) {
                    val curBuf = KakBuffer(doc.charsSequence, doc)
                    val anchorOff = if (above) sel.min else sel.max
                    val clamped = (anchorOff + delta).coerceIn(0, curBuf.backOffset)
                    val line = curBuf.lineOf(clamped)
                    val hasNl = curBuf.lineHasNewline(line)
                    val insertPos = when {
                        above -> curBuf.lineStart(line)
                        hasNl -> curBuf.lineEndExcl(line)
                        else -> curBuf.lineContentEnd(line)
                    }
                    doc.insertString(insertPos, newLines)
                    delta += count
                    val baseCaret = if (!above && !hasNl) insertPos + 1 else insertPos
                    for (i in 0 until count) caretOffsets.add((baseCaret + i).coerceAtMost(doc.textLength))
                }
            }
            val mainIdx = (before.mainIndex * count + count - 1).coerceIn(0, (caretOffsets.size - 1).coerceAtLeast(0))
            return caretOffsets to mainIdx
        }

        // Group selections by target line (preserving order) so IntelliJ's native start-new-line
        // actions run once per distinct line with full language-aware auto-indentation.
        val buf0 = KakEditorBridge.buffer(editor)
        data class LineTarget(val line: Int, var copies: Int, val origIndent: String)
        fun leadingBlank(line: Int): String {
            val ls = buf0.lineStart(line)
            val le = buf0.lineContentEnd(line)
            var i = ls
            while (i < le && KakUnicode.isHorizontalBlank(buf0[i])) i++
            return buf0.text.subSequence(ls, i).toString()
        }
        val targets = ArrayList<LineTarget>()
        val targetByLine = LinkedHashMap<Int, LineTarget>()
        for (sel in before.selections) {
            val line = buf0.lineOf(if (above) sel.min else sel.max)
            val existing = targetByLine[line]
            if (existing != null) {
                existing.copies += count
            } else {
                val t = LineTarget(line, count, leadingBlank(line))
                targetByLine[line] = t
                targets.add(t)
            }
        }
        targets.sortBy { it.line }
        val mainLine = buf0.lineOf(if (above) before.main.min else before.main.max)
        val seedOffsets = targets.map { t ->
            if (above) buf0.lineStart(t.line) else buf0.lineContentEnd(t.line)
        }
        val seedMainIdx = targets.indexOfFirst { it.line == mainLine }.coerceAtLeast(0)
        placeInsertCarets(editor, state, seedOffsets, seedMainIdx)

        val actionId = if (above) "EditorStartNewLineBefore" else IdeActions.ACTION_EDITOR_START_NEW_LINE
        KakEditorBridge.runCommand(editor, commandName, session.undoGroupId) {
            executeAction(editor, actionId, false)
        }

        // Snapshot integer offsets before mutating so live Caret tracking cannot double-count delta.
        val postOffsets = editor.caretModel.allCarets.map { it.offset }.sorted()
        val finalOffsets = ArrayList<Int>(before.size * count)
        if (postOffsets.size == targets.size) {
            val needsIndentFallback = above && targets.indices.any { i ->
                val t = targets[i]
                if (t.origIndent.isEmpty()) return@any false
                val off = postOffsets[i].coerceIn(0, doc.textLength)
                val ln = doc.getLineNumber(off)
                off == doc.getLineStartOffset(ln) && doc.getLineStartOffset(ln) == doc.getLineEndOffset(ln)
            }
            if (needsIndentFallback || targets.any { it.copies > 1 }) {
                KakEditorBridge.runWrite(editor, commandName, session.undoGroupId) {
                    var delta = 0
                    for (i in targets.indices) {
                        var caretOff = (postOffsets[i] + delta).coerceIn(0, doc.textLength)
                        val lineNum = doc.getLineNumber(caretOff)
                        val lineStart = doc.getLineStartOffset(lineNum)
                        val lineEnd = doc.getLineEndOffset(lineNum)
                        // EditorStartNewLineBefore on line 0 (or after a blank line in plain text) leaves
                        // the new line unindented; preserve the source line's leading whitespace in that case.
                        // Restricted to 'O' so intentional language dedent on 'o' (e.g. after return) is kept.
                        if (above && caretOff == lineStart && lineStart == lineEnd && targets[i].origIndent.isNotEmpty()) {
                            val indent = targets[i].origIndent
                            doc.insertString(caretOff, indent)
                            caretOff += indent.length
                            delta += indent.length
                        }
                        val prefix = doc.charsSequence.subSequence(lineStart, caretOff).toString()
                        val copies = targets[i].copies
                        finalOffsets.add(caretOff)
                        if (copies > 1) {
                            val extra = "\n$prefix"
                            doc.insertString(caretOff, extra.repeat(copies - 1))
                            delta += extra.length * (copies - 1)
                            for (c in 1 until copies) {
                                finalOffsets.add((caretOff + extra.length * c).coerceAtMost(doc.textLength))
                            }
                        }
                    }
                }
            } else {
                finalOffsets.addAll(postOffsets)
            }
        } else {
            finalOffsets.addAll(postOffsets)
        }

        // Mark opened lines so untouched auto-inserted horizontal whitespace is trimmed on exit (like Kakoune).
        for (off in finalOffsets) {
            val clamped = off.coerceIn(0, doc.textLength)
            val lineStart = doc.getLineStartOffset(doc.getLineNumber(clamped))
            val marker = doc.createRangeMarker(lineStart, lineStart)
            marker.isGreedyToLeft = true
            session.autoIndentLineMarkers.add(marker)
        }
        val mainIdx = (before.mainIndex * count + count - 1).coerceIn(0, (finalOffsets.size - 1).coerceAtLeast(0))
        return finalOffsets to mainIdx
    }

    private fun placeInsertCarets(editor: Editor, state: State, offsets: List<Int>, mainIndex: Int) {
        val safeMain = mainIndex.coerceIn(offsets.indices)
        val ordered = ArrayList<Int>(offsets.size)
        for (i in offsets.indices) if (i != safeMain) ordered.add(offsets[i])
        ordered.add(offsets[safeMain])
        val states = ArrayList<CaretState>(ordered.size)
        val seen = HashSet<Int>(ordered.size)
        val len = editor.document.textLength
        for ((idx, raw) in ordered.withIndex()) {
            val off = raw.coerceIn(0, len)
            if (!seen.add(off) && idx != ordered.lastIndex) continue
            val pos = editor.offsetToLogicalPosition(off)
            states.add(CaretState(pos, pos, pos))
        }
        state.kak.syncingCarets = true
        try {
            editor.caretModel.setCaretsAndSelections(states, false)
            editor.caretModel.runForEachCaret { it.removeSelection() }
        } finally {
            state.kak.syncingCarets = false
        }
    }

    fun exitInsertMode(editor: Editor, state: State, saveLastInsert: Boolean = true) {
        if (editor.isDisposed) return
        val ks = state.kak
        val session = ks.insertSession
        ks.insertSession = null

        if (saveLastInsert && session != null && session.recordForRepeat) {
            ks.lastInsert = LastInsert(session.mode, session.count, session.recordedKeys.toList(), session.disableHooks)
        }

        // Trim untouched auto-inserted horizontal whitespace on lines opened by o/O (like Kakoune's trim-indent hook).
        if (session != null && !session.disableHooks && session.autoIndentLineMarkers.isNotEmpty() && editor.document.isWritable) {
            val doc = editor.document
            val linesToTrim = session.autoIndentLineMarkers
                .filter { it.isValid }
                .map { doc.getLineNumber(it.startOffset.coerceIn(0, doc.textLength)) }
                .distinct()
                .sortedDescending()
            val ranges = ArrayList<Pair<Int, Int>>()
            val chars = doc.charsSequence
            for (line in linesToTrim) {
                val ls = doc.getLineStartOffset(line)
                val le = doc.getLineEndOffset(line)
                if (ls < le && (ls until le).all { KakUnicode.isHorizontalBlank(chars[it]) }) {
                    ranges.add(ls to le)
                }
            }
            if (ranges.isNotEmpty()) {
                KakEditorBridge.runWrite(editor, "Trim indent", session.undoGroupId) {
                    for ((ls, le) in ranges) {
                        if (ls < le && le <= doc.textLength) doc.deleteString(ls, le)
                    }
                }
            }
        }

        val buf = KakEditorBridge.buffer(editor)
        val carets = editor.caretModel.allCarets
        val primary = editor.caretModel.primaryCaret
        var mainIdx = 0
        val anchors = session?.anchorMarkers ?: emptyList()
        val sels = if (carets.isEmpty()) {
            listOf(KakSelection(0, 0))
        } else {
            carets.mapIndexed { idx, caret ->
                if (caret === primary) mainIdx = idx
                var cursor = caret.offset
                val anchorMarker = anchors.getOrNull(idx)
                if (anchorMarker != null && anchorMarker.isValid && carets.size == anchors.size) {
                    val anchor = buf.clamp(anchorMarker.startOffset)
                    if (session != null && session.restoreCursor && cursor > anchor && cursor > 0) {
                        cursor = buf.charPrev(cursor.coerceAtMost(buf.length))
                    }
                    cursor = buf.clamp(cursor)
                    if (session?.mode == InsertMode.INSERT && anchor < cursor) {
                        KakSelection(cursor, cursor)
                    } else {
                        KakSelection(anchor, cursor)
                    }
                } else {
                    val c = buf.clamp(cursor)
                    KakSelection(c, c)
                }
            }
        }

        val finalList = if (sels.isNotEmpty()) {
            KakSelectionList(sels, mainIdx.coerceIn(sels.indices)).sortAndMergeOverlapping()
        } else null
        if (session != null && session.beforeSelections != null && session.beforeTracked != null && finalList != null) {
            session.beforeTrackedConsumed = true
            ks.selectionHistory.commitChange(editor, session.beforeSelections, session.beforeTracked, finalList)
        }
        session?.dispose()

        KakOnFileOpen.setMode(editor, State.Mode.NORMAL)
        if (finalList != null) {
            KakEditorBridge.writeSelections(
                editor,
                state,
                finalList,
                recordHistory = false,
                scroll = false,
            )
        }
        refreshOverlays(editor, state)
    }

    fun dropInsertAnchors(editor: Editor) {
        KakEditorBridge.stateOf(editor)?.kak?.insertSession?.dropAnchors()
    }

    fun recordInsertKey(editor: Editor, keyStroke: KeyStroke) {
        val state = KakEditorBridge.stateOf(editor) ?: return
        val session = state.kak.insertSession ?: state.kak.suspendedInsertSession ?: return
        if (session.recordForRepeat && !state.kak.repeatingInsert) {
            session.recordedKeys.add(keyStroke)
        }
    }

    fun popLastInsertKey(editor: Editor, expected: KeyStroke) {
        val state = KakEditorBridge.stateOf(editor) ?: return
        val session = state.kak.insertSession ?: return
        if (session.recordForRepeat && !state.kak.repeatingInsert && session.recordedKeys.lastOrNull() == expected) {
            session.recordedKeys.removeAt(session.recordedKeys.lastIndex)
        }
    }

    fun handleKey(editor: Editor, state: State, key: KakKey, context: DataContext): Boolean {
        if (editor.isDisposed) return false
        val ks = state.kak

        // 1. Active next-key mode (goto, view, object, to-char, replace-char, register, combine, user, raw-key).
        val nextKey = ks.activeNextKey
        if (nextKey != null) {
            if (!nextKey.locked) {
                ks.activeNextKey = null
            }
            if (key == KakKey.special(SpecialKey.ESCAPE) || key == KakKey.ctrl('c')) {
                ks.activeNextKey = null
                finishOneShotNormalIfNeeded(editor, state)
                refreshOverlays(editor, state)
                return true
            }
            val consumed = nextKey.handler(key)
            if (!nextKey.locked && ks.activeNextKey == null && ks.activePrompt == null) {
                finishOneShotNormalIfNeeded(editor, state)
            }
            refreshOverlays(editor, state)
            return consumed
        }

        // 2. Active inline prompt mode.
        val prompt = ks.activePrompt
        if (prompt != null) {
            handlePromptKey(editor, state, prompt, key)
            refreshOverlays(editor, state)
            return true
        }

        // 3. Normal mode.
        if (state.mode == State.Mode.NORMAL) {
            clearStatus(editor, state)
            handleNormalKey(editor, state, key, context)
            if (ks.activeNextKey == null && ks.activePrompt == null && state.mode == State.Mode.NORMAL) {
                finishOneShotNormalIfNeeded(editor, state)
            }
            refreshOverlays(editor, state)
            return true
        }

        // 4. Insert mode special Kakoune keys.
        return handleInsertSpecialKey(editor, state, key)
    }

    private fun handleInsertSpecialKey(editor: Editor, state: State, key: KakKey): Boolean {
        val ks = state.kak
        when {
            key == KakKey.special(SpecialKey.ESCAPE) || key == KakKey.ctrl('c') -> {
                exitInsertMode(editor, state, saveLastInsert = true)
                return true
            }
            key == KakKey.ctrl('r') -> {
                pushNextKey(editor, state, "register", KakRegisterManager.REGISTER_DOC) { regKey ->
                    val cp = regKey.codepointChar() ?: return@pushNextKey true
                    if (!registers().isValid(cp)) {
                        setStatus(editor, state, "no such register: '$cp'", isError = true)
                        return@pushNextKey true
                    }
                    val values = registers().get(cp, KakEditorBridge.registerContext(editor, state))
                    insertStringsAtCarets(editor, state, values)
                    true
                }
                return true
            }
            key == KakKey.ctrl('v') -> {
                pushNextKey(editor, state, "raw-insert", listOf("raw insert", "enter key to insert")) { rawKey ->
                    val ch = rawKey.rawChar() ?: return@pushNextKey true
                    insertStringsAtCarets(editor, state, listOf(ch.toString()))
                    true
                }
                return true
            }
            key == KakKey.ctrl('u') -> {
                ks.insertSession?.undoGroupId = nextUndoGroupId()
                setStatus(editor, state, "committed undo group")
                return true
            }
            key == KakKey.alt(';') -> {
                ks.suspendedInsertSession = ks.insertSession
                ks.insertSession = null
                ks.returnToInsertAfterNormal = true
                ks.pendingOneShotPopOnReturn = false
                KakOnFileOpen.setMode(editor, State.Mode.NORMAL)
                val carets = editor.caretModel.allCarets
                val buf = KakEditorBridge.buffer(editor)
                val primary = editor.caretModel.primaryCaret
                var mainIdx = 0
                val sels = carets.mapIndexed { idx, c ->
                    if (c === primary) mainIdx = idx
                    val off = buf.clamp(c.offset)
                    KakSelection(off, off)
                }.ifEmpty { listOf(KakSelection(0, 0)) }
                KakEditorBridge.writeSelections(editor, state, KakSelectionList(sels, mainIdx), recordHistory = false, scroll = false)
                refreshOverlays(editor, state)
                return true
            }
        }
        return false
    }

    private fun insertStringsAtCarets(editor: Editor, state: State, values: List<String>) {
        if (values.isEmpty() || !editor.document.isWritable) return
        val carets = editor.caretModel.allCarets
        val offsets = carets.map { it.offset }
        val primaryIdx = carets.indexOf(editor.caretModel.primaryCaret).coerceAtLeast(0)
        val newOffsets = ArrayList<Int>(offsets.size)
        val groupId = state.kak.insertSession?.undoGroupId
        KakEditorBridge.runWrite(editor, "Insert register", groupId) {
            val doc = editor.document
            var delta = 0
            for (i in offsets.indices) {
                val pos = (offsets[i] + delta).coerceIn(0, doc.textLength)
                val str = values[i.coerceAtMost(values.size - 1)]
                doc.insertString(pos, str)
                delta += str.length
                newOffsets.add(pos + str.length)
            }
        }
        if (newOffsets.isNotEmpty()) {
            placeInsertCarets(editor, state, newOffsets, primaryIdx)
        }
    }

    private fun finishOneShotNormalIfNeeded(editor: Editor, state: State) {
        val ks = state.kak
        if (!ks.pendingOneShotPopOnReturn) return
        ks.pendingOneShotPopOnReturn = false
        if (ks.returnToInsertAfterNormal) {
            ks.returnToInsertAfterNormal = false
            val saved = ks.suspendedInsertSession
            ks.suspendedInsertSession = null
            if (state.mode == State.Mode.NORMAL) {
                val list = KakEditorBridge.readSelections(editor, state)
                val offsets = list.selections.map { it.cursor }
                ks.insertSession = saved?.apply { dropAnchors() }
                placeInsertCarets(editor, state, offsets, list.mainIndex)
                KakOnFileOpen.setMode(editor, State.Mode.INSERT)
            } else {
                saved?.dispose()
            }
        } else if (ks.returnToPromptAfterNormal) {
            ks.returnToPromptAfterNormal = false
            ks.activePrompt = ks.suspendedPrompt
            ks.suspendedPrompt = null
        }
    }

    private fun handlePromptKey(editor: Editor, state: State, prompt: ActivePrompt, key: KakKey) {
        val ks = state.kak
        val le = prompt.lineEditor
        val regMgr = registers()
        val regCtx = KakEditorBridge.registerContext(editor, state)

        fun pushHistory(entry: String) {
            if (entry.isEmpty() || !prompt.wasInteractive) return
            if (prompt.dropBlankPrefix && KakUnicode.isHorizontalBlank(entry[0])) return
            if (prompt.historyReg != '\u0000' && prompt.historyReg != '_') {
                regMgr.setSingle(prompt.historyReg, entry, regCtx)
            }
        }

        when {
            key == KakKey.special(SpecialKey.ENTER) -> {
                val line = le.line
                pushHistory(line)
                ks.activePrompt = null
                prompt.onEvent(line, PromptEvent.VALIDATE)
                finishOneShotNormalIfNeeded(editor, state)
            }
            key == KakKey.special(SpecialKey.ESCAPE) || key == KakKey.ctrl('c') ||
                ((key == KakKey.special(SpecialKey.BACKSPACE) ||
                    key == KakKey.special(SpecialKey.BACKSPACE, shift = true) ||
                    key == KakKey.ctrl('h')) && le.line.isEmpty()) -> {
                val line = le.line
                pushHistory(line)
                ks.activePrompt = null
                prompt.onEvent(line, PromptEvent.ABORT)
                finishOneShotNormalIfNeeded(editor, state)
            }
            key == KakKey.ctrl('r') -> {
                pushNextKey(editor, state, "register", KakRegisterManager.REGISTER_DOC) { regKey ->
                    val cp = regKey.ch ?: return@pushNextKey true
                    if (!regMgr.isValid(cp)) return@pushNextKey true
                    val text = if (regKey.alt) {
                        regMgr.get(cp, regCtx).joinToString(" ")
                    } else {
                        regMgr.getMain(cp, regCtx)
                    }
                    le.insert(text)
                    prompt.onEvent(le.line, PromptEvent.CHANGE)
                    true
                }
            }
            key == KakKey.ctrl('v') -> {
                pushNextKey(editor, state, "raw-key", listOf("raw insert", "enter key to insert")) { rawKey ->
                    val ch = rawKey.rawChar() ?: return@pushNextKey true
                    le.insert(ch)
                    prompt.onEvent(le.line, PromptEvent.CHANGE)
                    true
                }
            }
            key == KakKey.special(SpecialKey.UP) || key == KakKey.ctrl('p') -> {
                val history = if (prompt.historyReg != '\u0000') regMgr.get(prompt.historyReg, regCtx).filter { it.isNotEmpty() } else emptyList()
                if (prompt.historyIndex == -1) prompt.historyPrefix = le.line
                val nextIdx = ((prompt.historyIndex + 1) until history.size).firstOrNull { history[it].startsWith(prompt.historyPrefix) }
                if (nextIdx != null) {
                    prompt.historyIndex = nextIdx
                    le.reset(history[nextIdx])
                    prompt.onEvent(le.line, PromptEvent.CHANGE)
                }
            }
            key == KakKey.special(SpecialKey.DOWN) || key == KakKey.ctrl('n') -> {
                val history = if (prompt.historyReg != '\u0000') regMgr.get(prompt.historyReg, regCtx).filter { it.isNotEmpty() } else emptyList()
                if (prompt.historyIndex >= 0) {
                    val prevIdx = ((prompt.historyIndex - 1) downTo 0).firstOrNull { history[it].startsWith(prompt.historyPrefix) }
                    if (prevIdx != null) {
                        prompt.historyIndex = prevIdx
                        le.reset(history[prevIdx])
                    } else {
                        prompt.historyIndex = -1
                        le.reset(prompt.historyPrefix)
                    }
                    prompt.onEvent(le.line, PromptEvent.CHANGE)
                }
            }
            key == KakKey.alt(';') -> {
                ks.suspendedPrompt = prompt
                ks.activePrompt = null
                ks.returnToPromptAfterNormal = true
                ks.pendingOneShotPopOnReturn = false
            }
            else -> {
                val prev = le.line
                if (le.handleKey(key) && le.line != prev) {
                    prompt.historyIndex = -1
                    prompt.onEvent(le.line, PromptEvent.CHANGE)
                }
            }
        }
    }

    private fun pushNextKey(
        editor: Editor,
        state: State,
        title: String,
        infoLines: List<String>,
        locked: Boolean = false,
        handler: (KakKey) -> Boolean,
    ) {
        state.kak.activeNextKey = ActiveNextKey(title, infoLines, locked, handler)
        refreshOverlays(editor, state)
    }

    private fun pushPrompt(
        editor: Editor,
        state: State,
        label: String,
        defaultValue: String,
        historyReg: Char,
        dropBlankPrefix: Boolean = false,
        initial: String = "",
        onEvent: (String, PromptEvent) -> Unit,
    ) {
        val wasInteractive = !KakInput.getInstance().macro.isExecutingMacro
        state.kak.activePrompt = ActivePrompt(
            label = label,
            lineEditor = KakLineEditor(initial, defaultValue),
            historyReg = historyReg,
            dropBlankPrefix = dropBlankPrefix,
            defaultValue = defaultValue,
            wasInteractive = wasInteractive,
            onEvent = onEvent,
        )
        refreshOverlays(editor, state)
    }

    private fun handleNormalKey(editor: Editor, state: State, key: KakKey, context: DataContext) {
        val ks = state.kak

        // Digits accumulate count (including 0, matching input_handler.cc:306).
        if (key.isPlainChar && key.ch != null && KakUnicode.isBasicDigit(key.ch)) {
            val next = ks.pendingParams.count.toLong() * 10L + (key.ch - '0')
            if (next > Int.MAX_VALUE) {
                setStatus(editor, state, "parameter overflowed", isError = true)
            } else {
                ks.pendingParams = ks.pendingParams.copy(count = next.toInt())
            }
            return
        }
        if (key == KakKey.special(SpecialKey.BACKSPACE) || key == KakKey.special(SpecialKey.BACKSPACE, shift = true)) {
            ks.pendingParams = ks.pendingParams.copy(count = ks.pendingParams.count / 10)
            return
        }
        if (key.isPlainChar && key.ch == '\\') {
            ks.hooksDisabled = true
            return
        }
        if (key.isPlainChar && key.ch == '"') {
            pushNextKey(editor, state, "register", KakRegisterManager.REGISTER_DOC) { regKey ->
                val cp = regKey.codepointChar() ?: return@pushNextKey true
                if (cp.code <= 127 && registers().isValid(cp)) {
                    ks.pendingParams = ks.pendingParams.copy(reg = cp)
                } else {
                    setStatus(editor, state, "invalid register '$cp'", isError = true)
                }
                true
            }
            return
        }

        if (ks.returnToInsertAfterNormal || ks.returnToPromptAfterNormal) {
            ks.pendingOneShotPopOnReturn = true
        }

        // Snapshot and reset params before running command (reentrant, matching input_handler.cc:368).
        val params = ks.pendingParams.copy(hooksDisabled = ks.hooksDisabled)
        ks.clearParams()

        // Map Kakoune default arrow/home/end normal mappings (src/main.cc:409-424).
        val effectiveKey = when (key) {
            KakKey.special(SpecialKey.LEFT) -> KakKey.char('h')
            KakKey.special(SpecialKey.RIGHT) -> KakKey.char('l')
            KakKey.special(SpecialKey.DOWN) -> KakKey.char('j')
            KakKey.special(SpecialKey.UP) -> KakKey.char('k')
            KakKey.special(SpecialKey.LEFT, shift = true) -> KakKey.char('H')
            KakKey.special(SpecialKey.RIGHT, shift = true) -> KakKey.char('L')
            KakKey.special(SpecialKey.DOWN, shift = true) -> KakKey.char('J')
            KakKey.special(SpecialKey.UP, shift = true) -> KakKey.char('K')
            KakKey.special(SpecialKey.HOME) -> KakKey.alt('h')
            KakKey.special(SpecialKey.END) -> KakKey.alt('l')
            KakKey.special(SpecialKey.HOME, shift = true) -> KakKey.alt('H', shift = true)
            KakKey.special(SpecialKey.END, shift = true) -> KakKey.alt('L', shift = true)
            KakKey.special(SpecialKey.PAGE_UP) -> KakKey.ctrl('b')
            KakKey.special(SpecialKey.PAGE_DOWN) -> KakKey.ctrl('f')
            else -> key
        }

        when {
            effectiveKey.isPlainChar -> dispatchPlainNormal(editor, state, effectiveKey.ch!!, params, context)
            effectiveKey.alt && !effectiveKey.ctrl && effectiveKey.ch != null ->
                dispatchAltNormal(editor, state, effectiveKey.ch, effectiveKey.shift, params)
            effectiveKey.ctrl && !effectiveKey.alt && effectiveKey.ch != null ->
                dispatchCtrlNormal(editor, state, effectiveKey.ch, params)
            effectiveKey == KakKey.special(SpecialKey.ESCAPE) || effectiveKey == KakKey.ctrl('c') -> {
                // Already cleared params and status.
            }
            else -> {
                // Unmapped special key (Enter, Tab, Delete, etc.): no-op in Normal mode.
            }
        }
    }

    private fun dispatchPlainNormal(editor: Editor, state: State, ch: Char, params: NormalParams, context: DataContext) {
        when (ch) {
            'h' -> moveChars(editor, state, Direction.BACKWARD, SelectMode.REPLACE, params)
            'l' -> moveChars(editor, state, Direction.FORWARD, SelectMode.REPLACE, params)
            'j' -> moveLines(editor, state, Direction.FORWARD, SelectMode.REPLACE, params)
            'k' -> moveLines(editor, state, Direction.BACKWARD, SelectMode.REPLACE, params)
            'H' -> moveChars(editor, state, Direction.BACKWARD, SelectMode.EXTEND, params)
            'L' -> moveChars(editor, state, Direction.FORWARD, SelectMode.EXTEND, params)
            'J' -> moveLines(editor, state, Direction.FORWARD, SelectMode.EXTEND, params)
            'K' -> moveLines(editor, state, Direction.BACKWARD, SelectMode.EXTEND, params)

            'w' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToNextWord(b, s, WordType.WORD) }
            'e' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToNextWordEnd(b, s, WordType.WORD) }
            'b' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToPreviousWord(b, s, WordType.WORD) }
            'W' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToNextWord(b, s, WordType.WORD) }
            'E' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToNextWordEnd(b, s, WordType.WORD) }
            'B' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToPreviousWord(b, s, WordType.WORD) }

            't' -> promptToChar(editor, state, params, reverse = false, inclusive = false, extend = false)
            'f' -> promptToChar(editor, state, params, reverse = false, inclusive = true, extend = false)
            'T' -> promptToChar(editor, state, params, reverse = false, inclusive = false, extend = true)
            'F' -> promptToChar(editor, state, params, reverse = false, inclusive = true, extend = true)

            'd' -> erase(editor, state, params, yank = true)
            'c' -> change(editor, state, params, yank = true)
            'i' -> enterInsertMode(editor, state, InsertMode.INSERT, params.count, disableHooks = params.hooksDisabled)
            'I' -> enterInsertMode(editor, state, InsertMode.INSERT_AT_LINE_BEGIN, params.count, disableHooks = params.hooksDisabled)
            'a' -> enterInsertMode(editor, state, InsertMode.APPEND, params.count, disableHooks = params.hooksDisabled)
            'A' -> enterInsertMode(editor, state, InsertMode.APPEND_AT_LINE_END, params.count, disableHooks = params.hooksDisabled)
            'o' -> enterInsertMode(editor, state, InsertMode.OPEN_LINE_BELOW, params.count, disableHooks = params.hooksDisabled)
            'O' -> enterInsertMode(editor, state, InsertMode.OPEN_LINE_ABOVE, params.count, disableHooks = params.hooksDisabled)
            'r' -> promptReplaceWithChar(editor, state)

            'g' -> gotoCommand(editor, state, SelectMode.REPLACE, params)
            'G' -> gotoCommand(editor, state, SelectMode.EXTEND, params)
            'v' -> viewCommand(editor, state, locked = false, params = params)
            'V' -> viewCommand(editor, state, locked = true, params = params)

            'y' -> yank(editor, state, params)
            'p' -> {
                val group = nextUndoGroupId()
                KakEditorBridge.runCommand(editor, "Paste", group) {
                    repeat(params.effectiveCount()) { paste(editor, state, PasteMode.APPEND, params, group) }
                }
            }
            'P' -> {
                val group = nextUndoGroupId()
                KakEditorBridge.runCommand(editor, "Paste", group) {
                    repeat(params.effectiveCount()) { paste(editor, state, PasteMode.INSERT, params, group) }
                }
            }
            'R' -> paste(editor, state, PasteMode.REPLACE, params)

            's' -> promptSelectRegex(editor, state, params)
            'S' -> promptSplitRegex(editor, state, params)

            '.' -> repeatLastInsert(editor, state, context)
            '%' -> selectWholeBuffer(editor, state)

            ':' -> promptCommand(editor, state, params)
            '|' -> promptPipe(editor, state, params, replace = true)
            '!' -> promptInsertOutput(editor, state, params, PasteMode.INSERT)
            '$' -> promptKeepPipe(editor, state, params)

            ',' -> keepSelection(editor, state, params)
            ';' -> clearSelections(editor, state)
            '+' -> duplicateSelections(editor, state, params)

            'x' -> runSelect(editor, state, SelectMode.REPLACE) { b, s -> KakSelectors.selectLines(b, s) }
            'm' -> runSelect(editor, state, SelectMode.REPLACE) { b, s -> KakSelectors.selectMatching(b, s, forward = true) }
            'M' -> runSelect(editor, state, SelectMode.EXTEND) { b, s -> KakSelectors.selectMatching(b, s, forward = true) }

            '/' -> promptSearch(editor, state, params, SelectMode.REPLACE, forward = true)
            '?' -> promptSearch(editor, state, params, SelectMode.EXTEND, forward = true)
            'n' -> searchNext(editor, state, params, SelectMode.REPLACE, forward = true)
            'N' -> searchNext(editor, state, params, SelectMode.APPEND, forward = true)
            '*' -> useSelectionAsSearchPattern(editor, state, params, smart = true)

            'u' -> runUndoRedo(editor, IdeActions.ACTION_UNDO, params)
            'U' -> runUndoRedo(editor, IdeActions.ACTION_REDO, params)

            '[' -> promptObject(editor, state, params, ObjectFlags.TO_BEGIN, SelectMode.REPLACE)
            ']' -> promptObject(editor, state, params, ObjectFlags.TO_END, SelectMode.REPLACE)
            '{' -> promptObject(editor, state, params, ObjectFlags.TO_BEGIN, SelectMode.EXTEND)
            '}' -> promptObject(editor, state, params, ObjectFlags.TO_END, SelectMode.EXTEND)

            '<' -> deindent(editor, state, params, deindentIncomplete = true)
            '>' -> indent(editor, state, params, indentEmpty = false)

            ')' -> rotateMain(editor, state, Direction.FORWARD, params)
            '(' -> rotateMain(editor, state, Direction.BACKWARD, params)

            'Q' -> toggleMacroRecording(editor, state, params)
            'q' -> replayMacro(editor, state, params, context)

            '`' -> transformCase(editor, state, "Lowercase") { KakUnicode.toLower(it) }
            '~' -> transformCase(editor, state, "Uppercase") { KakUnicode.toUpper(it) }

            '&' -> alignSelections(editor, state)
            '@' -> tabsToSpaces(editor, state, params)
            '_' -> trimSelections(editor, state)

            'C' -> copySelectionsOnLines(editor, state, Direction.FORWARD, params)
            ' ' -> userMode(editor, state)

            'Z' -> saveSelectionsMark(editor, state, params, combine = false)
            'z' -> restoreSelectionsMark(editor, state, params, combine = false)
        }
    }

    private fun dispatchAltNormal(editor: Editor, state: State, rawCh: Char, shift: Boolean, params: NormalParams) {
        // Normalize shifted ASCII letters (so alt('w', shift=true) and alt('W') both map to 'W').
        val ch = when {
            rawCh in 'a'..'z' && shift -> rawCh.uppercaseChar()
            rawCh in 'A'..'Z' && !shift -> rawCh
            else -> rawCh
        }
        when (ch) {
            't' -> promptToChar(editor, state, params, reverse = true, inclusive = false, extend = false)
            'f' -> promptToChar(editor, state, params, reverse = true, inclusive = true, extend = false)
            'T' -> promptToChar(editor, state, params, reverse = true, inclusive = false, extend = true)
            'F' -> promptToChar(editor, state, params, reverse = true, inclusive = true, extend = true)

            'd' -> erase(editor, state, params, yank = false)
            'c' -> change(editor, state, params, yank = false)

            'o' -> addEmptyLines(editor, state, params, above = false)
            'O' -> addEmptyLines(editor, state, params, above = true)

            'p' -> pasteAll(editor, state, PasteMode.APPEND, params)
            'P' -> pasteAll(editor, state, PasteMode.INSERT, params)
            'R' -> pasteAll(editor, state, PasteMode.REPLACE, params)

            's' -> splitLines(editor, state, params)
            'S' -> selectBoundaries(editor, state)

            '.' -> {
                val fn = state.kak.lastSelect
                if (fn != null) fn(editor, state)
            }

            '|' -> promptPipe(editor, state, params, replace = false)
            '!' -> promptInsertOutput(editor, state, params, PasteMode.APPEND)

            ',' -> removeSelection(editor, state, params)
            ';' -> flipSelections(editor, state)
            ':' -> ensureForward(editor, state)
            '_' -> mergeConsecutive(editor, state)
            '+' -> mergeOverlapping(editor, state)

            'w' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToNextWord(b, s, WordType.BIG_WORD) }
            'e' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToNextWordEnd(b, s, WordType.BIG_WORD) }
            'b' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToPreviousWord(b, s, WordType.BIG_WORD) }
            'W' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToNextWord(b, s, WordType.BIG_WORD) }
            'E' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToNextWordEnd(b, s, WordType.BIG_WORD) }
            'B' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToPreviousWord(b, s, WordType.BIG_WORD) }

            'l' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToLineEnd(b, s, onlyMove = false) }
            'L' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToLineEnd(b, s, onlyMove = false) }
            'h' -> repeatSelect(editor, state, SelectMode.REPLACE, params) { b, s -> KakSelectors.selectToLineBegin(b, s, onlyMove = false) }
            'H' -> repeatSelect(editor, state, SelectMode.EXTEND, params) { b, s -> KakSelectors.selectToLineBegin(b, s, onlyMove = false) }

            'x' -> runSelect(editor, state, SelectMode.REPLACE) { b, s -> KakSelectors.trimPartialLines(b, s) }
            'm' -> runSelect(editor, state, SelectMode.REPLACE) { b, s -> KakSelectors.selectMatching(b, s, forward = false) }
            'M' -> runSelect(editor, state, SelectMode.EXTEND) { b, s -> KakSelectors.selectMatching(b, s, forward = false) }

            '/' -> promptSearch(editor, state, params, SelectMode.REPLACE, forward = false)
            '?' -> promptSearch(editor, state, params, SelectMode.EXTEND, forward = false)
            'n' -> searchNext(editor, state, params, SelectMode.REPLACE, forward = false)
            'N' -> searchNext(editor, state, params, SelectMode.APPEND, forward = false)
            '*' -> useSelectionAsSearchPattern(editor, state, params, smart = false)

            'u' -> undoSelection(editor, state, Direction.BACKWARD, params)
            'U' -> undoSelection(editor, state, Direction.FORWARD, params)

            'i' -> promptObject(editor, state, params, ObjectFlags.WHOLE or ObjectFlags.INNER, SelectMode.REPLACE)
            'a' -> promptObject(editor, state, params, ObjectFlags.WHOLE, SelectMode.REPLACE)
            '[' -> promptObject(editor, state, params, ObjectFlags.TO_BEGIN or ObjectFlags.INNER, SelectMode.REPLACE)
            ']' -> promptObject(editor, state, params, ObjectFlags.TO_END or ObjectFlags.INNER, SelectMode.REPLACE)
            '{' -> promptObject(editor, state, params, ObjectFlags.TO_BEGIN or ObjectFlags.INNER, SelectMode.EXTEND)
            '}' -> promptObject(editor, state, params, ObjectFlags.TO_END or ObjectFlags.INNER, SelectMode.EXTEND)
            'I' -> promptObject(editor, state, params, ObjectFlags.NESTED or ObjectFlags.WHOLE or ObjectFlags.INNER, SelectMode.REPLACE)
            'A' -> promptObject(editor, state, params, ObjectFlags.NESTED or ObjectFlags.WHOLE, SelectMode.REPLACE)

            'j' -> joinLines(editor, state, selectSpaces = false)
            'J' -> joinLines(editor, state, selectSpaces = true)

            'k' -> promptKeep(editor, state, params, matching = true)
            'K' -> promptKeep(editor, state, params, matching = false)

            '<' -> deindent(editor, state, params, deindentIncomplete = false)
            '>' -> indent(editor, state, params, indentEmpty = true)

            ')' -> rotateContent(editor, state, Direction.FORWARD, params)
            '(' -> rotateContent(editor, state, Direction.BACKWARD, params)

            '`' -> transformCase(editor, state, "Swap case") { KakUnicode.swapCase(it) }
            '&' -> copyIndent(editor, state, params)
            '@' -> spacesToTabs(editor, state, params)

            'C' -> copySelectionsOnLines(editor, state, Direction.BACKWARD, params)

            'z' -> restoreSelectionsMark(editor, state, params, combine = true)
            'Z' -> saveSelectionsMark(editor, state, params, combine = true)
        }
    }

    private fun dispatchCtrlNormal(editor: Editor, state: State, rawCh: Char, params: NormalParams) {
        when (rawCh.lowercaseChar()) {
            'b' -> scrollPage(editor, state, Direction.BACKWARD, half = false, params = params)
            'f' -> scrollPage(editor, state, Direction.FORWARD, half = false, params = params)
            'u' -> scrollPage(editor, state, Direction.BACKWARD, half = true, params = params)
            'd' -> scrollPage(editor, state, Direction.FORWARD, half = true, params = params)
            'k' -> runUndoRedo(editor, IdeActions.ACTION_UNDO, params)
            'j' -> runUndoRedo(editor, IdeActions.ACTION_REDO, params)
            'i' -> jump(editor, state, Direction.FORWARD, params)
            'o' -> jump(editor, state, Direction.BACKWARD, params)
            's' -> {
                val list = KakEditorBridge.readSelections(editor, state)
                state.kak.jumpList.push(editor, list)
                setStatus(editor, state, "saved ${list.size} selections")
            }
            'l' -> editor.component.repaint()
        }
    }

    // ---- Movement & selection helpers ----

    private fun runSelect(
        editor: Editor,
        state: State,
        mode: SelectMode,
        func: (KakBuffer, KakSelection) -> KakSelection?,
    ): Boolean {
        val buf = KakEditorBridge.buffer(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val next = KakSelectors.applySelect(cur, mode) { sel -> func(buf, sel) }
        if (next == null) {
            setStatus(editor, state, "no selections remaining", isError = true)
            return false
        }
        KakEditorBridge.writeSelections(editor, state, next, recordHistory = true)
        return true
    }

    private fun repeatSelect(
        editor: Editor,
        state: State,
        mode: SelectMode,
        params: NormalParams,
        func: (KakBuffer, KakSelection) -> KakSelection?,
    ) {
        val before = KakEditorBridge.readSelections(editor, state)
        var cur = before
        val buf = KakEditorBridge.buffer(editor)
        var remaining = params.effectiveCount()
        do {
            val next = KakSelectors.applySelect(cur, mode) { sel -> func(buf, sel) }
            if (next == null) {
                setStatus(editor, state, "no selections remaining", isError = true)
                return
            }
            cur = next
        } while (--remaining > 0)
        state.kak.selectionHistory.recordBeforeChange(editor, before, cur)
        KakEditorBridge.writeSelections(editor, state, cur, recordHistory = false)
    }

    private fun selectAndSetLast(
        editor: Editor,
        state: State,
        mode: SelectMode,
        func: (KakBuffer, KakSelection) -> KakSelection?,
    ) {
        state.kak.lastSelect = { ed, st -> runSelect(ed, st, mode, func) }
        runSelect(editor, state, mode, func)
    }

    private fun selectCoord(editor: Editor, state: State, mode: SelectMode, rawOffset: Int, scrollType: ScrollType = ScrollType.MAKE_VISIBLE) {
        val buf = KakEditorBridge.buffer(editor)
        val coord = buf.clamp(rawOffset)
        val cur = KakEditorBridge.readSelections(editor, state)
        val next = when (mode) {
            SelectMode.REPLACE -> KakSelectionList.single(coord)
            SelectMode.EXTEND -> {
                val updated = cur.selections.map { it.copy(cursor = coord, targetColumn = -1) }
                KakSelectionList(updated, cur.mainIndex).sortAndMergeOverlapping()
            }
            SelectMode.APPEND -> {
                val updated = cur.selections + KakSelection(coord, coord)
                KakSelectionList(updated, updated.lastIndex).sortAndMergeOverlapping()
            }
        }
        KakEditorBridge.writeSelections(editor, state, next, recordHistory = true, scroll = true, scrollType = scrollType)
    }

    private fun moveChars(editor: Editor, state: State, dir: Direction, mode: SelectMode, params: NormalParams) {
        val buf = KakEditorBridge.buffer(editor)
        val delta = dir.sign * params.effectiveCount()
        val cur = KakEditorBridge.readSelections(editor, state)
        val updated = cur.selections.map { sel ->
            val newCursor = buf.offsetChar(sel.cursor, delta)
            val newAnchor = if (mode == SelectMode.EXTEND) sel.anchor else newCursor
            sel.copy(anchor = newAnchor, cursor = newCursor, targetColumn = -1)
        }
        KakEditorBridge.writeSelections(
            editor,
            state,
            KakSelectionList(updated, cur.mainIndex).sortAndMergeOverlapping(),
            recordHistory = true,
        )
    }

    private fun moveLines(editor: Editor, state: State, dir: Direction, mode: SelectMode, params: NormalParams) {
        val buf = KakEditorBridge.buffer(editor)
        val tabstop = KakEditorBridge.tabSize(editor)
        val delta = dir.sign * params.effectiveCount()
        val cur = KakEditorBridge.readSelections(editor, state)
        val updated = cur.selections.map { sel ->
            val (newCursor, newTarget) = buf.offsetLine(sel.cursor, sel.targetColumn, delta, tabstop)
            val newAnchor = if (mode == SelectMode.EXTEND) sel.anchor else newCursor
            sel.copy(anchor = newAnchor, cursor = newCursor, targetColumn = newTarget)
        }
        KakEditorBridge.writeSelections(
            editor,
            state,
            KakSelectionList(updated, cur.mainIndex).sortAndMergeOverlapping(),
            recordHistory = true,
        )
    }

    private fun selectWholeBuffer(editor: Editor, state: State) {
        val buf = KakEditorBridge.buffer(editor)
        val sel = KakSelection(0, buf.backOffset, MAX_COLUMN)
        KakEditorBridge.writeSelections(editor, state, KakSelectionList.single(sel), recordHistory = true)
    }

    private fun keepSelection(editor: Editor, state: State, params: NormalParams) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val idx = if (params.count > 0) params.count - 1 else cur.mainIndex
        if (idx !in cur.selections.indices) {
            setStatus(editor, state, "invalid selection index: $idx", isError = true)
            return
        }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList.single(cur.selections[idx]), recordHistory = true)
    }

    private fun removeSelection(editor: Editor, state: State, params: NormalParams) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val idx = if (params.count > 0) params.count - 1 else cur.mainIndex
        if (idx !in cur.selections.indices) {
            setStatus(editor, state, "invalid selection index: $idx", isError = true)
            return
        }
        if (cur.size == 1) {
            setStatus(editor, state, "no selections remaining", isError = true)
            return
        }
        KakEditorBridge.writeSelections(editor, state, cur.removeAt(idx), recordHistory = true)
    }

    private fun clearSelections(editor: Editor, state: State) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val updated = cur.selections.map { it.copy(anchor = it.cursor) }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(updated, cur.mainIndex), recordHistory = true)
    }

    private fun flipSelections(editor: Editor, state: State) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val updated = cur.selections.map { it.copy(anchor = it.cursor, cursor = it.anchor, targetColumn = -1) }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(updated, cur.mainIndex), recordHistory = true)
    }

    private fun ensureForward(editor: Editor, state: State) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val updated = cur.selections.map { it.copy(anchor = it.min, cursor = it.max, targetColumn = -1) }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(updated, cur.mainIndex), recordHistory = true)
    }

    private fun mergeConsecutive(editor: Editor, state: State) {
        val buf = KakEditorBridge.buffer(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val forward = KakSelectionList(cur.selections.map { it.copy(anchor = it.min, cursor = it.max) }, cur.mainIndex)
        KakEditorBridge.writeSelections(editor, state, forward.mergeConsecutive(buf), recordHistory = true)
    }

    private fun mergeOverlapping(editor: Editor, state: State) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val forward = KakSelectionList(cur.selections.map { it.copy(anchor = it.min, cursor = it.max) }, cur.mainIndex)
        KakEditorBridge.writeSelections(editor, state, forward.mergeOverlapping(), recordHistory = true)
    }

    private fun duplicateSelections(editor: Editor, state: State, params: NormalParams) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val count = if (params.count > 0) params.count else 2
        val result = ArrayList<KakSelection>(cur.size * count)
        var last: KakSelection? = null
        var mainIdx = 0
        for ((idx, sel) in cur.selections.withIndex()) {
            val copies = if (last != null && sel.sameRangeAndDirection(last)) 1 else count
            repeat(copies) { result.add(sel) }
            last = sel
            if (idx == cur.mainIndex) mainIdx = result.lastIndex
        }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(result, mainIdx), recordHistory = true)
    }

    private fun rotateMain(editor: Editor, state: State, dir: Direction, params: NormalParams) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val num = cur.size
        val count = params.effectiveCount()
        val nextMain = if (dir == Direction.FORWARD) {
            (cur.mainIndex + count) % num
        } else {
            (cur.mainIndex + (num - count % num)) % num
        }
        KakEditorBridge.writeSelections(editor, state, cur.copy(mainIndex = nextMain), recordHistory = true)
    }

    private fun rotateContent(editor: Editor, state: State, dir: Direction, params: NormalParams) {
        if (!editor.document.isWritable) return
        val cur = KakEditorBridge.readSelections(editor, state)
        val buf = KakEditorBridge.buffer(editor)
        val strings = cur.selections.map { buf.slice(it) }.toMutableList()
        if (strings.isEmpty()) return
        var group = params.count
        if (group <= 0 || group > strings.size) group = strings.size
        val step = 1 % group
        var main = cur.mainIndex
        var start = 0
        while (start < strings.size) {
            val end = (start + group).coerceAtMost(strings.size)
            val subLen = end - start
            val effStep = if (subLen == 0) 0 else step % subLen
            if (effStep != 0) {
                val sub = strings.subList(start, end)
                val shift = if (dir == Direction.FORWARD) effStep else subLen - effStep
                java.util.Collections.rotate(sub, shift)
                if (main in start until end) {
                    val newBeg = if (dir == Direction.FORWARD) end - effStep else start + effStep
                    main = if (main < newBeg) end - (newBeg - main) else start + (main - newBeg)
                }
            }
            start = end
        }
        val replaced = KakEditorBridge.replaceSelections(editor, state, strings, cycle = false, commandName = "Rotate content")
        KakEditorBridge.writeSelections(editor, state, replaced.copy(mainIndex = main.coerceIn(replaced.selections.indices)), recordHistory = false)
    }

    private fun promptToChar(
        editor: Editor,
        state: State,
        params: NormalParams,
        reverse: Boolean,
        inclusive: Boolean,
        extend: Boolean,
    ) {
        val title = "${if (extend) "extend" else "select"} ${if (inclusive) "onto" else "to"} ${if (reverse) "previous" else "next"} char"
        pushNextKey(editor, state, "to-char", listOf(title, "enter char to select to")) { key ->
            val ch = key.codepointChar() ?: return@pushNextKey true
            val mode = if (extend) SelectMode.EXTEND else SelectMode.REPLACE
            val count = params.count
            selectAndSetLast(editor, state, mode) { buf, sel ->
                if (reverse) KakSelectors.selectToReverse(buf, sel, ch, count, inclusive)
                else KakSelectors.selectTo(buf, sel, ch, count, inclusive)
            }
            true
        }
    }

    // ---- Editing ----

    private fun yank(editor: Editor, state: State, params: NormalParams) {
        val reg = params.effectiveReg('"')
        val ctx = KakEditorBridge.registerContext(editor, state)
        val content = ctx.selectionsContent
        registers().set(reg, content, ctx)
        setStatus(editor, state, "yanked ${content.size} selections to register $reg")
    }

    private fun erase(editor: Editor, state: State, params: NormalParams, yank: Boolean) {
        if (!editor.document.isWritable) {
            setStatus(editor, state, "buffer is read-only", isError = true)
            return
        }
        if (yank) {
            val reg = params.effectiveReg('"')
            val ctx = KakEditorBridge.registerContext(editor, state)
            registers().set(reg, ctx.selectionsContent, ctx)
        }
        KakEditorBridge.eraseSelections(editor, state, "Delete")
    }

    private fun change(editor: Editor, state: State, params: NormalParams, yank: Boolean) {
        if (!editor.document.isWritable) {
            setStatus(editor, state, "buffer is read-only", isError = true)
            return
        }
        if (yank) {
            val reg = params.effectiveReg('"')
            val ctx = KakEditorBridge.registerContext(editor, state)
            registers().set(reg, ctx.selectionsContent, ctx)
        }
        enterInsertMode(editor, state, InsertMode.REPLACE, params.count, disableHooks = params.hooksDisabled)
    }

    private fun promptReplaceWithChar(editor: Editor, state: State) {
        pushNextKey(editor, state, "replace-char", listOf("replace with char", "enter char to replace with")) { key ->
            val ch = key.codepointChar() ?: return@pushNextKey true
            if (!editor.document.isWritable) return@pushNextKey true
            val cur = KakEditorBridge.readSelections(editor, state).sortAndMergeOverlapping()
            val buf = KakEditorBridge.buffer(editor)
            if (buf.isEmpty) return@pushNextKey true
            val replacements = cur.selections.map { sel ->
                val slice = buf.slice(sel)
                val cpCount = slice.codePointCount(0, slice.length)
                ch.toString().repeat(cpCount)
            }
            KakEditorBridge.replaceSelections(editor, state, replacements, commandName = "Replace with char")
            true
        }
    }

    private fun transformCase(editor: Editor, state: State, name: String, fn: (Char) -> Char) {
        if (!editor.document.isWritable) return
        val cur = KakEditorBridge.readSelections(editor, state).sortAndMergeOverlapping()
        val buf = KakEditorBridge.buffer(editor)
        if (buf.isEmpty) return
        val replacements = cur.selections.map { sel ->
            val s = buf.slice(sel)
            buildString(s.length) { for (c in s) append(fn(c)) }
        }
        KakEditorBridge.replaceSelections(editor, state, replacements, commandName = name)
    }

    private fun paste(editor: Editor, state: State, mode: PasteMode, params: NormalParams, groupId: String? = null) {
        if (!editor.document.isWritable) return
        val reg = params.effectiveReg('"')
        val ctx = KakEditorBridge.registerContext(editor, state)
        val strings = registers().get(reg, ctx)
        if (strings.isEmpty()) return
        if (mode == PasteMode.REPLACE) {
            KakEditorBridge.replaceSelections(editor, state, strings, cycle = true, commandName = "Replace paste")
            return
        }
        if (strings.all { it.isEmpty() }) return
        val linewise = strings.all { it.isNotEmpty() && it.endsWith('\n') }
        val before = KakEditorBridge.readSelections(editor, state)
        val beforeTracked = TrackedSelectionList.capture(editor, before)
        val sorted = before.sort()
        var resultList = sorted
        KakEditorBridge.runWrite(editor, "Paste", groupId) {
            val doc = editor.document
            val updated = ArrayList<KakSelection>(sorted.size)
            var delta = 0
            var lastMax = 0
            for (i in sorted.selections.indices) {
                val sel = sorted.selections[i]
                var str = strings[i % strings.size]
                val buf = KakBuffer(doc.charsSequence, doc)
                val min = if (buf.isEmpty) 0 else (sel.min + delta).coerceIn(0, buf.backOffset)
                val max = if (buf.isEmpty) 0 else (sel.max + delta).coerceIn(min, buf.backOffset)
                val insertPos: Int
                if (mode == PasteMode.INSERT) {
                    insertPos = if (linewise) buf.lineStart(buf.lineOf(min)) else min
                } else {
                    val effMax = maxOf(max, lastMax.coerceAtMost(buf.backOffset))
                    if (buf.isEmpty) {
                        insertPos = 0
                    } else if (linewise) {
                        val line = buf.lineOf(effMax)
                        if (buf.lineHasNewline(line)) {
                            insertPos = buf.lineEndExcl(line)
                        } else {
                            insertPos = buf.lineContentEnd(line)
                            str = "\n" + str.removeSuffix("\n")
                        }
                    } else {
                        insertPos = buf.charNext(effMax).coerceAtMost(doc.textLength)
                    }
                }
                doc.insertString(insertPos, str)
                delta += str.length
                val newBuf = KakBuffer(doc.charsSequence, doc)
                val newSel = if (str.isNotEmpty()) {
                    val selStart = if (linewise && mode == PasteMode.APPEND && str.startsWith("\n") && !strings[i % strings.size].startsWith("\n")) {
                        insertPos + 1
                    } else insertPos
                    val last = newBuf.charPrev(insertPos + str.length).coerceAtLeast(selStart)
                    if (sel.isForward) KakSelection(selStart, last) else KakSelection(last, selStart)
                } else {
                    val pos = newBuf.clamp(insertPos)
                    KakSelection(pos, pos)
                }
                updated.add(newSel)
                lastMax = newSel.max
            }
            resultList = KakSelectionList(updated, sorted.mainIndex.coerceIn(updated.indices)).clamp(KakBuffer(doc.charsSequence, doc))
        }
        state.kak.selectionHistory.commitChange(editor, before, beforeTracked, resultList)
        KakEditorBridge.writeSelections(editor, state, resultList, recordHistory = false)
    }

    private fun pasteAll(editor: Editor, state: State, mode: PasteMode, params: NormalParams) {
        if (!editor.document.isWritable) return
        val reg = params.effectiveReg('"')
        val ctx = KakEditorBridge.registerContext(editor, state)
        val strings = registers().get(reg, ctx)
        val nonEmpty = strings.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) {
            setStatus(editor, state, "nothing to paste", isError = true)
            return
        }
        val linewise = strings.all { it.isNotEmpty() && it.endsWith('\n') }
        val all = nonEmpty.joinToString("")
        val before = KakEditorBridge.readSelections(editor, state)
        val beforeTracked = TrackedSelectionList.capture(editor, before)
        val sorted = before.sortAndMergeOverlapping()
        val result = ArrayList<KakSelection>()
        KakEditorBridge.runWrite(editor, "Paste all") {
            val doc = editor.document
            var delta = 0
            for (sel in sorted.selections) {
                val buf = KakBuffer(doc.charsSequence, doc)
                val min = if (buf.isEmpty) 0 else (sel.min + delta).coerceIn(0, buf.backOffset)
                val max = if (buf.isEmpty) 0 else (sel.max + delta).coerceIn(min, buf.backOffset)
                val rangeBegin: Int
                val insertedLen: Int
                var leadingNlAdded = false
                if (mode == PasteMode.REPLACE) {
                    val endExcl = if (buf.isEmpty) 0 else buf.charNext(max).coerceAtMost(doc.textLength)
                    doc.replaceString(min, endExcl, all)
                    delta += all.length - (endExcl - min)
                    rangeBegin = min
                    insertedLen = all.length
                } else if (mode == PasteMode.INSERT) {
                    val insertPos = if (linewise) buf.lineStart(buf.lineOf(min)) else min
                    doc.insertString(insertPos, all)
                    delta += all.length
                    rangeBegin = insertPos
                    insertedLen = all.length
                } else {
                    if (buf.isEmpty) {
                        doc.insertString(0, all)
                        delta += all.length
                        rangeBegin = 0
                        insertedLen = all.length
                    } else if (linewise && !buf.lineHasNewline(buf.lineOf(max))) {
                        val insertPos = buf.lineContentEnd(buf.lineOf(max))
                        val toInsert = "\n" + all.removeSuffix("\n")
                        doc.insertString(insertPos, toInsert)
                        delta += toInsert.length
                        rangeBegin = insertPos + 1
                        insertedLen = toInsert.length - 1
                        leadingNlAdded = true
                    } else {
                        val insertPos = if (linewise) buf.lineEndExcl(buf.lineOf(max)) else buf.charNext(max).coerceAtMost(doc.textLength)
                        doc.insertString(insertPos, all)
                        delta += all.length
                        rangeBegin = insertPos
                        insertedLen = all.length
                    }
                }
                val newBuf = KakBuffer(doc.charsSequence, doc)
                var pos = rangeBegin
                for ((idx, part) in nonEmpty.withIndex()) {
                    val effPart = if (leadingNlAdded && idx == nonEmpty.lastIndex) part.removeSuffix("\n") else part
                    if (effPart.isEmpty()) continue
                    val partEnd = (pos + effPart.length).coerceAtMost(rangeBegin + insertedLen)
                    val cursor = newBuf.charPrev(partEnd).coerceAtLeast(pos)
                    result.add(KakSelection(pos, cursor))
                    pos = partEnd
                }
            }
        }
        val finalList = if (result.isEmpty()) KakSelectionList.single(0) else KakSelectionList(result, result.lastIndex).sortAndMergeOverlapping()
        state.kak.selectionHistory.commitChange(editor, before, beforeTracked, finalList)
        KakEditorBridge.writeSelections(editor, state, finalList, recordHistory = false)
    }

    private fun addEmptyLines(editor: Editor, state: State, params: NormalParams, above: Boolean) {
        if (!editor.document.isWritable) return
        val count = params.effectiveCount()
        val newLines = "\n".repeat(count)
        val before = KakEditorBridge.readSelections(editor, state)
        val tracked = TrackedSelectionList.capture(editor, before)
        val sorted = before.sort()
        KakEditorBridge.runWrite(editor, if (above) "Add line above" else "Add line below") {
            val doc = editor.document
            var delta = 0
            for (sel in sorted.selections) {
                val buf = KakBuffer(doc.charsSequence, doc)
                val pos = if (above) {
                    val min = (sel.min + delta).coerceIn(0, buf.backOffset)
                    buf.lineStart(buf.lineOf(min))
                } else {
                    val max = (sel.max + delta).coerceIn(0, buf.backOffset)
                    val line = buf.lineOf(max)
                    if (buf.lineHasNewline(line)) buf.lineEndExcl(line) else buf.lineContentEnd(line)
                }
                doc.insertString(pos, newLines)
                delta += count
            }
        }
        val restored = tracked.toSelectionList() ?: before
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = true)
    }

    private fun joinLines(editor: Editor, state: State, selectSpaces: Boolean) {
        if (!editor.document.isWritable) return
        val before = KakEditorBridge.readSelections(editor, state)
        val tracked = TrackedSelectionList.capture(editor, before)
        val buf = KakEditorBridge.buffer(editor)
        val gaps = ArrayList<KakSelection>()
        for (sel in before.selections) {
            val minLine = buf.lineOf(sel.min)
            val maxLine = buf.lineOf(sel.max)
            val endLine = (maxLine + if (minLine == maxLine) 1 else 0).coerceAtMost(buf.lineCount - 1)
            for (line in minLine until endLine) {
                if (!buf.lineHasNewline(line)) continue
                val nlOff = buf.lineContentEnd(line)
                var end = nlOff + 1
                while (end < buf.length && KakUnicode.isHorizontalBlank(buf[end])) end = buf.charNext(end)
                gaps.add(KakSelection(nlOff, end - 1))
            }
        }
        if (gaps.isEmpty()) {
            tracked.dispose()
            return
        }
        val gapList = KakSelectionList(gaps, gaps.lastIndex).sort().mergeConsecutive(buf)
        KakEditorBridge.writeSelections(editor, state, gapList, recordHistory = false, scroll = false)
        val replaced = KakEditorBridge.replaceSelections(editor, state, listOf(" "), commandName = "Join lines", recordHistory = false)
        if (selectSpaces) {
            state.kak.selectionHistory.commitChange(editor, before, tracked, replaced)
        } else {
            val restored = tracked.toSelectionList() ?: before
            state.kak.selectionHistory.commitChange(editor, before, tracked, restored)
            KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false)
        }
    }

    private fun indent(editor: Editor, state: State, params: NormalParams, indentEmpty: Boolean) {
        if (!editor.document.isWritable) return
        val count = params.effectiveCount()
        val iw = KakEditorBridge.indentWidth(editor)
        val indentStr = if (iw == 0) "\t".repeat(count) else " ".repeat(iw * count)
        val before = KakEditorBridge.readSelections(editor, state)
        val tracked = TrackedSelectionList.capture(editor, before)
        val sorted = before.sort()
        val buf0 = KakEditorBridge.buffer(editor)
        val lines = ArrayList<Int>()
        var lastLine = 0
        for (sel in sorted.selections) {
            val start = maxOf(lastLine, buf0.lineOf(sel.min))
            val end = buf0.lineOf(sel.max)
            for (l in start..end) {
                if (indentEmpty || buf0.lineContentEnd(l) > buf0.lineStart(l)) {
                    lines.add(l)
                }
            }
            lastLine = end + 1
        }
        if (lines.isNotEmpty()) {
            KakEditorBridge.runWrite(editor, "Indent") {
                val doc = editor.document
                for (l in lines) {
                    doc.insertString(doc.getLineStartOffset(l), indentStr)
                }
            }
        }
        val restored = tracked.toSelectionList() ?: before
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false, scroll = false)
    }

    private fun deindent(editor: Editor, state: State, params: NormalParams, deindentIncomplete: Boolean) {
        if (!editor.document.isWritable) return
        val count = params.effectiveCount()
        val tabstop = KakEditorBridge.tabSize(editor)
        val rawIw = KakEditorBridge.indentWidth(editor)
        val targetWidth = (if (rawIw == 0) tabstop else rawIw) * count
        val before = KakEditorBridge.readSelections(editor, state)
        val tracked = TrackedSelectionList.capture(editor, before)
        val sorted = before.sort()
        KakEditorBridge.runWrite(editor, "Unindent") {
            val doc = editor.document
            var lastLine = 0
            for (sel in sorted.selections) {
                val buf = KakBuffer(doc.charsSequence, doc)
                val start = maxOf(lastLine, buf.lineOf(sel.min))
                val end = buf.lineOf(sel.max)
                for (l in start..end) {
                    val lineStart = doc.getLineStartOffset(l)
                    val lineEnd = doc.getLineEndOffset(l)
                    var width = 0
                    var col = lineStart
                    var deleted = false
                    while (col < lineEnd) {
                        when (doc.charsSequence[col]) {
                            '\t' -> width = (width / tabstop + 1) * tabstop
                            ' ' -> width++
                            else -> {
                                if (deindentIncomplete && width > 0) {
                                    doc.deleteString(lineStart, col)
                                    deleted = true
                                }
                                break
                            }
                        }
                        col++
                        if (width >= targetWidth) {
                            doc.deleteString(lineStart, col)
                            deleted = true
                            break
                        }
                    }
                    if (!deleted && col == lineEnd && width > 0 && deindentIncomplete) {
                        doc.deleteString(lineStart, lineEnd)
                    }
                }
                lastLine = end + 1
            }
        }
        val restored = tracked.toSelectionList() ?: before
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false, scroll = false)
    }

    private fun alignSelections(editor: Editor, state: State) {
        if (!editor.document.isWritable) return
        val cur = KakEditorBridge.readSelections(editor, state).sort()
        val tabstop = KakEditorBridge.tabSize(editor)
        val buf = KakEditorBridge.buffer(editor)
        val columns = ArrayList<MutableList<Int>>()
        var lastLine = -1
        var colIdx = 0
        for ((idx, sel) in cur.selections.withIndex()) {
            val line = buf.lineOf(sel.cursor)
            if (buf.lineOf(sel.anchor) != line) {
                setStatus(editor, state, "align cannot work with multi line selections", isError = true)
                return
            }
            colIdx = if (line == lastLine) colIdx + 1 else 0
            while (columns.size <= colIdx) columns.add(ArrayList())
            columns[colIdx].add(idx)
            lastLine = line
        }
        val tracked = TrackedSelectionList.capture(editor, cur)
        val doc = editor.document
        KakEditorBridge.runWrite(editor, "Align selections") {
            val useTabs = KakEditorBridge.useTabs(editor)
            for (col in columns) {
                val snap = tracked.toSelectionList() ?: break
                val b = KakBuffer(doc.charsSequence, doc)
                val maxCol = col.maxOf { b.displayColumn(snap.selections[it].cursor, tabstop) }
                for (selIdx in col) {
                    val live = tracked.toSelectionList() ?: break
                    val lb = KakBuffer(doc.charsSequence, doc)
                    val s = live.selections[selIdx]
                    val curCol = lb.displayColumn(s.cursor, tabstop)
                    val insCount = maxCol - curCol
                    if (insCount <= 0) continue
                    val insertOff = s.min
                    val pad = if (!useTabs) {
                        " ".repeat(insCount)
                    } else {
                        val insCol = lb.displayColumn(insertOff, tabstop)
                        val targetCol = insCol + insCount
                        val tabCol = insCol - (insCol % tabstop)
                        val tabs = (targetCol - tabCol) / tabstop
                        val spaces = targetCol - (if (tabs > 0) tabCol + tabs * tabstop else insCol)
                        "\t".repeat(tabs) + " ".repeat(spaces)
                    }
                    doc.insertString(insertOff, pad)
                }
            }
        }
        val restored = tracked.toSelectionList() ?: cur
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false, scroll = false)
    }

    private fun copyIndent(editor: Editor, state: State, params: NormalParams) {
        if (!editor.document.isWritable) return
        val cur = KakEditorBridge.readSelections(editor, state).sort()
        val buf = KakEditorBridge.buffer(editor)
        val selNum = if (params.count == 0) cur.mainIndex + 1 else params.count
        if (selNum !in 1..cur.size) {
            setStatus(editor, state, "invalid selection index", isError = true)
            return
        }
        val refLine = buf.lineOf(cur.selections[selNum - 1].min)
        val refStart = buf.lineStart(refLine)
        val refEnd = buf.lineContentEnd(refLine)
        var ri = refStart
        while (ri < refEnd && KakUnicode.isHorizontalBlank(buf[ri])) ri++
        val indentStr = buf.text.subSequence(refStart, ri).toString()

        val lines = LinkedHashSet<Int>()
        for (sel in cur.selections) {
            for (l in buf.lineOf(sel.min)..buf.lineOf(sel.max)) {
                if (l != refLine) lines.add(l)
            }
        }
        if (lines.isEmpty()) return
        val tracked = TrackedSelectionList.capture(editor, cur)
        KakEditorBridge.runWrite(editor, "Copy indent") {
            val doc = editor.document
            for (l in lines) {
                val ls = doc.getLineStartOffset(l)
                val le = doc.getLineEndOffset(l)
                var i = ls
                while (i < le && KakUnicode.isHorizontalBlank(doc.charsSequence[i])) i++
                doc.replaceString(ls, i, indentStr)
            }
        }
        val restored = tracked.toSelectionList() ?: cur
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false, scroll = false)
    }

    private fun tabsToSpaces(editor: Editor, state: State, params: NormalParams) {
        if (!editor.document.isWritable) return
        val optTs = KakEditorBridge.tabSize(editor)
        val ts = if (params.count == 0) optTs else params.count
        val cur = KakEditorBridge.readSelections(editor, state).sortAndMergeOverlapping()
        val buf = KakEditorBridge.buffer(editor)
        if (buf.isEmpty) return
        val edits = ArrayList<Pair<Int, String>>()
        for (sel in cur.selections) {
            var i = buf.clamp(sel.min)
            val end = buf.charNext(buf.clamp(sel.max))
            while (i < end) {
                if (buf[i] == '\t') {
                    val col = buf.displayColumn(i, optTs)
                    val endCol = (col / ts + 1) * ts
                    edits.add(i to " ".repeat(endCol - col))
                }
                i++
            }
        }
        if (edits.isEmpty()) return
        val tracked = TrackedSelectionList.capture(editor, cur)
        KakEditorBridge.runWrite(editor, "Tabs to spaces") {
            val doc = editor.document
            for ((off, spaces) in edits.asReversed()) {
                doc.replaceString(off, off + 1, spaces)
            }
        }
        val restored = tracked.toSelectionList() ?: cur
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false, scroll = false)
    }

    private fun spacesToTabs(editor: Editor, state: State, params: NormalParams) {
        if (!editor.document.isWritable) return
        val optTs = KakEditorBridge.tabSize(editor)
        val ts = if (params.count == 0) optTs else params.count
        val cur = KakEditorBridge.readSelections(editor, state).sortAndMergeOverlapping()
        val buf = KakEditorBridge.buffer(editor)
        if (buf.isEmpty) return
        val ranges = ArrayList<IntRange>()
        for (sel in cur.selections) {
            var i = buf.clamp(sel.min)
            val end = buf.charNext(buf.clamp(sel.max))
            while (i < end) {
                if (buf[i] == ' ') {
                    val beg = i
                    var sEnd = beg + 1
                    var col = buf.displayColumn(beg, optTs) + 1
                    while (sEnd < end && buf[sEnd] == ' ' && col % ts != 0) {
                        sEnd++
                        col++
                    }
                    if (col % ts == 0) {
                        ranges.add(beg until sEnd)
                    } else if (sEnd < end && buf[sEnd] == '\t') {
                        ranges.add(beg..sEnd)
                    }
                    i = sEnd
                } else {
                    i++
                }
            }
        }
        if (ranges.isEmpty()) return
        val tracked = TrackedSelectionList.capture(editor, cur)
        KakEditorBridge.runWrite(editor, "Spaces to tabs") {
            val doc = editor.document
            for (r in ranges.asReversed()) {
                doc.replaceString(r.first, r.last + 1, "\t")
            }
        }
        val restored = tracked.toSelectionList() ?: cur
        tracked.dispose()
        KakEditorBridge.writeSelections(editor, state, restored, recordHistory = false, scroll = false)
    }

    private fun trimSelections(editor: Editor, state: State) {
        val buf = KakEditorBridge.buffer(editor)
        if (buf.isEmpty) {
            setStatus(editor, state, "no selections remaining", isError = true)
            return
        }
        val cur = KakEditorBridge.readSelections(editor, state)
        val kept = ArrayList<KakSelection>()
        var mainIdx = cur.mainIndex
        for ((i, sel) in cur.selections.withIndex()) {
            var beg = buf.clamp(sel.min)
            var end = buf.clamp(sel.max)
            while (beg < end && KakUnicode.isBlank(buf[beg])) beg = buf.charNext(beg)
            while (beg < end && KakUnicode.isBlank(buf[end])) end = buf.charPrev(end)
            if (beg == end && KakUnicode.isBlank(buf[beg])) {
                if (i <= mainIdx && mainIdx != 0) mainIdx--
            } else {
                kept.add(if (sel.isForward) sel.copy(anchor = beg, cursor = end) else sel.copy(anchor = end, cursor = beg))
            }
        }
        if (kept.isEmpty()) {
            setStatus(editor, state, "no selections remaining", isError = true)
            return
        }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(kept, mainIdx.coerceIn(kept.indices)), recordHistory = true)
    }

    // ---- Multiple selections ----

    private fun splitLines(editor: Editor, state: State, params: NormalParams) {
        val count = params.effectiveCount()
        val buf = KakEditorBridge.buffer(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val res = ArrayList<KakSelection>()
        for (sel in cur.selections) {
            val min = buf.clamp(sel.min)
            val max = buf.clamp(sel.max)
            val minLine = buf.lineOf(min)
            val maxLine = buf.lineOf(max)
            if (minLine == maxLine) {
                res.add(sel)
                continue
            }
            var line = minLine
            while (line <= maxLine) {
                val lastLine = (line + count - 1).coerceAtMost(buf.lineCount - 1)
                val partMin = maxOf(min, buf.lineStart(line))
                val partMax = minOf(max, buf.lineLastOffset(lastLine))
                res.add(keepDirection(KakSelection(partMin, partMax), sel))
                line += count
            }
        }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(res, res.lastIndex).sortAndMergeOverlapping(), recordHistory = true)
    }

    private fun selectBoundaries(editor: Editor, state: State) {
        val cur = KakEditorBridge.readSelections(editor, state)
        val res = ArrayList<KakSelection>()
        for (sel in cur.selections) {
            res.add(KakSelection(sel.min, sel.min))
            if (sel.min != sel.max) res.add(KakSelection(sel.max, sel.max))
        }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(res, res.lastIndex).sortAndMergeOverlapping(), recordHistory = true)
    }

    private fun copySelectionsOnLines(editor: Editor, state: State, dir: Direction, params: NormalParams) {
        val buf = KakEditorBridge.buffer(editor)
        val tabstop = KakEditorBridge.tabSize(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val maxCopies = params.effectiveCount()
        val result = ArrayList<KakSelection>()
        var mainIdx = 0
        for ((idx, sel) in cur.selections.withIndex()) {
            val isMain = idx == cur.mainIndex
            if (isMain) mainIdx = result.size
            result.add(sel)
            val anchorLine0 = buf.lineOf(sel.anchor)
            val cursorLine0 = buf.lineOf(sel.cursor)
            val anchorCol = buf.displayColumn(sel.anchor, tabstop)
            val cursorCol = buf.displayColumn(sel.cursor, tabstop)
            val height = maxOf(anchorLine0, cursorLine0) - minOf(anchorLine0, cursorLine0) + 1
            var i = 0
            var nb = 0
            while (nb < maxCopies) {
                val offset = dir.sign * (i + 1) * height
                val aLine = anchorLine0 + offset
                val cLine = cursorLine0 + offset
                if (aLine !in 0 until buf.lineCount || cLine !in 0 until buf.lineCount) break
                val aOff = buf.offsetAtColumnOrEnd(aLine, anchorCol, tabstop)
                val cOff = buf.offsetAtColumnOrEnd(cLine, cursorCol, tabstop)
                if (aOff < buf.lineEndExcl(aLine) && cOff < buf.lineEndExcl(cLine)) {
                    if (isMain) mainIdx = result.size
                    result.add(KakSelection(aOff, cOff, sel.targetColumn))
                    nb++
                }
                i++
            }
        }
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(result, mainIdx).sortAndMergeOverlapping(), recordHistory = true)
    }

    // ---- Regex prompt & searching ----

    private fun regexPrompt(
        editor: Editor,
        state: State,
        label: String,
        reg: Char,
        apply: (Pattern, PromptEvent) -> Unit,
    ) {
        val regMgr = registers()
        val regCtx = KakEditorBridge.registerContext(editor, state)
        val defaultRegex = regMgr.getMain(reg, regCtx)
        val origSelections = KakEditorBridge.readSelections(editor, state)
        val origVScroll = editor.scrollingModel.verticalScrollOffset
        val origHScroll = editor.scrollingModel.horizontalScrollOffset
        val savedReg = regMgr.save(reg)

        fun restoreOriginal() {
            KakEditorBridge.writeSelections(editor, state, origSelections, recordHistory = false, scroll = false)
            editor.scrollingModel.scrollVertically(origVScroll)
            editor.scrollingModel.scrollHorizontally(origHScroll)
            regMgr.restore(reg, savedReg)
        }

        pushPrompt(editor, state, label, defaultRegex, reg) { str, event ->
            val promptRef = state.kak.activePrompt
            promptRef?.isError = false
            restoreOriginal()
            when (event) {
                PromptEvent.ABORT -> return@pushPrompt
                PromptEvent.CHANGE -> {
                    val effective = str.ifEmpty { defaultRegex }
                    if (effective.isEmpty()) return@pushPrompt
                    try {
                        val pattern = KakRegex.compile(effective)
                        apply(pattern, event)
                    } catch (_: KakRegexException) {
                        promptRef?.isError = true
                    } catch (_: KakNoMatchException) {
                        KakEditorBridge.writeSelections(editor, state, origSelections, recordHistory = false, scroll = false)
                    }
                }
                PromptEvent.VALIDATE -> {
                    val effective = str.ifEmpty { defaultRegex }
                    if (str.isNotEmpty()) regMgr.setSingle(reg, str, regCtx)
                    if (effective.isEmpty()) return@pushPrompt
                    state.kak.jumpList.push(editor, origSelections)
                    try {
                        val pattern = KakRegex.compile(effective)
                        apply(pattern, event)
                        val after = KakEditorBridge.readSelections(editor, state)
                        state.kak.selectionHistory.recordBeforeChange(editor, origSelections, after)
                    } catch (e: KakRegexException) {
                        KakEditorBridge.writeSelections(editor, state, origSelections, recordHistory = false, scroll = false)
                        setStatus(editor, state, e.message ?: "invalid regex", isError = true)
                    } catch (e: KakNoMatchException) {
                        KakEditorBridge.writeSelections(editor, state, origSelections, recordHistory = false, scroll = false)
                        setStatus(editor, state, e.message ?: "no matches found", isError = true)
                    }
                }
            }
        }
    }

    private class KakNoMatchException(message: String) : RuntimeException(message)

    private fun promptSelectRegex(editor: Editor, state: State, params: NormalParams) {
        val reg = KakUnicode.toLower(params.effectiveReg('/'))
        val capture = params.count
        val label = if (capture > 0) "select (capture $capture):" else "select:"
        regexPrompt(editor, state, label, reg) { pattern, _ ->
            val buf = KakEditorBridge.buffer(editor)
            val cur = KakEditorBridge.readSelections(editor, state)
            val matches = KakRegex.selectMatches(buf, cur, pattern, capture)
            if (matches.isEmpty()) throw KakNoMatchException("nothing selected")
            KakEditorBridge.writeSelections(editor, state, KakSelectionList(matches, matches.lastIndex).sort(), recordHistory = false)
        }
    }

    private fun promptSplitRegex(editor: Editor, state: State, params: NormalParams) {
        val reg = KakUnicode.toLower(params.effectiveReg('/'))
        val capture = params.count
        val label = if (capture > 0) "split (on capture $capture):" else "split:"
        regexPrompt(editor, state, label, reg) { pattern, _ ->
            val buf = KakEditorBridge.buffer(editor)
            val cur = KakEditorBridge.readSelections(editor, state)
            val parts = KakRegex.splitOnMatches(buf, cur, pattern, capture)
            if (parts.isEmpty()) throw KakNoMatchException("nothing selected")
            KakEditorBridge.writeSelections(editor, state, KakSelectionList(parts, parts.lastIndex).sort(), recordHistory = false)
        }
    }

    private fun promptKeep(editor: Editor, state: State, params: NormalParams, matching: Boolean) {
        val reg = KakUnicode.toLower(params.effectiveReg('/'))
        val label = if (matching) "keep matching:" else "keep not matching:"
        regexPrompt(editor, state, label, reg) { pattern, _ ->
            val buf = KakEditorBridge.buffer(editor)
            val cur = KakEditorBridge.readSelections(editor, state)
            val kept = cur.selections.filter { KakRegex.matchesSelection(buf, it, pattern) == matching }
            if (kept.isEmpty()) throw KakNoMatchException("no selections remaining")
            KakEditorBridge.writeSelections(editor, state, KakSelectionList(kept, kept.lastIndex), recordHistory = false)
        }
    }

    private fun promptSearch(editor: Editor, state: State, params: NormalParams, mode: SelectMode, forward: Boolean) {
        val reg = KakUnicode.toLower(params.effectiveReg('/'))
        val count = params.effectiveCount()
        val label = when {
            mode == SelectMode.EXTEND && forward -> "search (extend):"
            mode == SelectMode.EXTEND && !forward -> "reverse search (extend):"
            forward -> "search:"
            else -> "reverse search:"
        }
        regexPrompt(editor, state, label, reg) { pattern, _ ->
            val buf = KakEditorBridge.buffer(editor)
            var cur = KakEditorBridge.readSelections(editor, state)
            repeat(count) {
                if (mode == SelectMode.EXTEND) {
                    val newSels = ArrayList<KakSelection>()
                    var mainIdx = cur.mainIndex
                    for (sel in cur.selections) {
                        val res = KakRegex.findNextMatch(buf, sel, pattern, forward)
                            ?: throw KakNoMatchException("no matches found")
                        if (!res.wrapped) {
                            newSels.add(mergeSelections(sel, res.selection))
                        } else if (newSels.size <= mainIdx && mainIdx != 0) {
                            mainIdx--
                        }
                    }
                    if (newSels.isEmpty()) throw KakNoMatchException("All selections wrapped")
                    cur = KakSelectionList(newSels, mainIdx.coerceIn(newSels.indices)).sort()
                } else {
                    val updated = cur.selections.map { sel ->
                        val res = KakRegex.findNextMatch(buf, sel, pattern, forward)
                            ?: throw KakNoMatchException("no matches found")
                        keepDirection(res.selection, sel)
                    }
                    cur = KakSelectionList(updated, cur.mainIndex).sortAndMergeOverlapping()
                }
            }
            KakEditorBridge.writeSelections(editor, state, cur, recordHistory = false)
        }
    }

    private fun searchNext(editor: Editor, state: State, params: NormalParams, mode: SelectMode, forward: Boolean) {
        val reg = KakUnicode.toLower(params.effectiveReg('/'))
        val ctx = KakEditorBridge.registerContext(editor, state)
        val raw = registers().get(reg, ctx).firstOrNull().orEmpty()
        if (raw.isEmpty()) {
            setStatus(editor, state, "no search pattern", isError = true)
            return
        }
        val pattern = try {
            KakRegex.compile(raw)
        } catch (e: KakRegexException) {
            setStatus(editor, state, e.message ?: "invalid regex", isError = true)
            return
        }
        val buf = KakEditorBridge.buffer(editor)
        val before = KakEditorBridge.readSelections(editor, state)
        var cur = before
        var mainWrapped = false
        repeat(params.effectiveCount()) {
            val res = KakRegex.findNextMatch(buf, cur.main, pattern, forward)
            if (res == null) {
                setStatus(editor, state, "no matches found: '$raw'", isError = true)
                return
            }
            val found = keepDirection(res.selection, cur.main)
            cur = if (mode == SelectMode.REPLACE) {
                val list = cur.selections.toMutableList()
                list[cur.mainIndex] = found
                KakSelectionList(list, cur.mainIndex).sortAndMergeOverlapping()
            } else {
                val list = cur.selections + found
                KakSelectionList(list, list.lastIndex).sortAndMergeOverlapping()
            }
            mainWrapped = mainWrapped || res.wrapped
        }
        state.kak.selectionHistory.recordBeforeChange(editor, before, cur)
        KakEditorBridge.writeSelections(editor, state, cur, recordHistory = false)
        if (mainWrapped) {
            setStatus(editor, state, "main selection search wrapped around buffer")
        }
    }

    private fun useSelectionAsSearchPattern(editor: Editor, state: State, params: NormalParams, smart: Boolean) {
        val buf = KakEditorBridge.buffer(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val pattern = KakRegex.patternFromSelections(buf, cur, smart)
        val reg = KakUnicode.toLower(params.effectiveReg('/'))
        registers().setSingle(reg, pattern, KakEditorBridge.registerContext(editor, state))
        setStatus(editor, state, "register '$reg' set to '$pattern'")
    }

    // ---- Text objects ----

    private val surroundingPairs = listOf(
        Triple('(', ')', 'b'),
        Triple('{', '}', 'B'),
        Triple('[', ']', 'r'),
        Triple('<', '>', 'a'),
        Triple('"', '"', 'Q'),
        Triple('\'', '\'', 'q'),
        Triple('`', '`', 'g'),
    )

    private fun promptObject(editor: Editor, state: State, params: NormalParams, flags: Int, mode: SelectMode) {
        val whole = (flags and ObjectFlags.WHOLE) == ObjectFlags.WHOLE
        val nested = (flags and ObjectFlags.NESTED) != 0
        val title = buildString {
            append(if (mode == SelectMode.EXTEND) "extend " else "select ")
            if (!whole) append("to ")
            if (flags and ObjectFlags.INNER != 0) append("inner ")
            append(if (nested) "nested " else "surrounding ")
            append("object")
            if (!whole) append(if (flags and ObjectFlags.TO_BEGIN != 0) " begin" else " end")
        }
        val info = listOf(
            title,
            "b,(,): parenthesis block",
            "B,{,}: brace block",
            "r,[,]: bracket block",
            "a,<,>: angle block",
            "\",Q:   double quote string",
            "',q:   single quote string",
            "`,g:   grave quote string",
            "w:     word",
            "<a-w>: WORD",
            "s:     sentence",
            "p:     paragraph",
            "<space>: whitespaces",
            "i:     indent",
            "u:     argument",
            "n:     number",
            "c:     custom object desc",
        )
        val count = if (params.count <= 0) 0 else params.count - 1
        pushNextKey(editor, state, "text-object", info) { key ->
            fun runNested(fn: (KakBuffer, KakSelectionList) -> List<KakSelection>) {
                val exec: (Editor, State) -> Unit = { ed, st ->
                    val b = KakEditorBridge.buffer(ed)
                    val cur = KakEditorBridge.readSelections(ed, st)
                    val res = fn(b, cur)
                    if (res.isEmpty()) {
                        setStatus(ed, st, "nothing selected", isError = true)
                    } else {
                        KakEditorBridge.writeSelections(ed, st, KakSelectionList(res, res.lastIndex).sortAndMergeOverlapping(), recordHistory = true)
                    }
                }
                state.kak.lastSelect = exec
                exec(editor, state)
            }

            if (key == KakKey.alt('w')) {
                if (nested) runNested { b, l -> KakSelectors.selectNestedWords(b, l, WordType.BIG_WORD, flags) }
                else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectWordObject(b, s, WordType.BIG_WORD, flags) }
                return@pushNextKey true
            }
            val ch = key.codepointChar() ?: return@pushNextKey true
            when (ch) {
                'w' -> {
                    if (nested) runNested { b, l -> KakSelectors.selectNestedWords(b, l, WordType.WORD, flags) }
                    else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectWordObject(b, s, WordType.WORD, flags) }
                }
                's' -> {
                    if (nested) runNested { b, l -> KakSelectors.selectNestedSentences(b, l, flags) }
                    else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectSentence(b, s, count, flags) }
                }
                'p' -> {
                    if (nested) runNested { b, l -> KakSelectors.selectNestedParagraphs(b, l, flags) }
                    else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectParagraph(b, s, count, flags) }
                }
                ' ' -> {
                    if (nested) runNested { b, l -> KakSelectors.selectNestedWhitespaces(b, l, flags) }
                    else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectWhitespaces(b, s, flags) }
                }
                'i' -> {
                    if (nested) {
                        setStatus(editor, state, "nested indents are not implemented", isError = true)
                    } else {
                        selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectIndent(b, s, flags, KakEditorBridge.tabSize(editor)) }
                    }
                }
                'n' -> {
                    if (nested) runNested { b, l -> KakSelectors.selectNestedNumbers(b, l, flags) }
                    else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectNumber(b, s, flags) }
                }
                'u' -> {
                    if (nested) runNested { b, l -> KakSelectors.selectNestedArguments(b, l, flags) }
                    else selectAndSetLast(editor, state, mode) { b, s -> KakSelectors.selectArgument(b, s, count, flags) }
                }
                'c' -> {
                    pushPrompt(editor, state, "object desc:", "", '_') { cmdline, event ->
                        if (event != PromptEvent.VALIDATE) return@pushPrompt
                        val parts = splitEscapedComma(cmdline)
                        if (parts == null || parts.first.isEmpty() || parts.second.isEmpty()) {
                            setStatus(editor, state, "desc parsing failed, expected <open>,<close>", isError = true)
                            return@pushPrompt
                        }
                        try {
                            val (openRe, closeRe) = parts
                            KakRegex.compile(openRe)
                            KakRegex.compile(closeRe)
                            if (nested) {
                                runNested { b, l -> KakSelectors.regexSelectNested(b, l, openRe, closeRe, count, flags) }
                            } else {
                                selectAndSetLast(editor, state, mode) { b, s ->
                                    KakSelectors.selectSurrounding(b, s, openRe, closeRe, count, flags)
                                }
                            }
                        } catch (e: KakRegexException) {
                            setStatus(editor, state, e.message ?: "invalid regex", isError = true)
                        }
                    }
                }
                else -> {
                    val pair = surroundingPairs.firstOrNull { ch == it.first || ch == it.second || ch == it.third }
                    val openClose = when {
                        pair != null -> "\\Q${pair.first}\\E" to "\\Q${pair.second}\\E"
                        KakUnicode.isPunctuation(ch, "") -> "\\Q$ch\\E" to "\\Q$ch\\E"
                        else -> null
                    }
                    if (openClose != null) {
                        if (nested) {
                            runNested { b, l -> KakSelectors.regexSelectNested(b, l, openClose.first, openClose.second, count, flags) }
                        } else {
                            selectAndSetLast(editor, state, mode) { b, s ->
                                KakSelectors.selectSurrounding(b, s, openClose.first, openClose.second, count, flags)
                            }
                        }
                    }
                }
            }
            true
        }
    }

    private fun splitEscapedComma(input: String): Pair<String, String>? {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '\\' && i + 1 < input.length) {
                val next = input[i + 1]
                if (next == ',' || next == '\\') {
                    cur.append(next)
                    i += 2
                    continue
                }
            }
            if (c == ',') {
                parts.add(cur.toString())
                cur.setLength(0)
            } else {
                cur.append(c)
            }
            i++
        }
        parts.add(cur.toString())
        return if (parts.size == 2) parts[0] to parts[1] else null
    }

    // ---- Goto & View ----

    private fun gotoCommand(editor: Editor, state: State, mode: SelectMode, params: NormalParams) {
        if (params.count != 0) {
            val buf = KakEditorBridge.buffer(editor)
            state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
            val targetLine = buf.clampLine(params.count - 1)
            selectCoord(editor, state, mode, buf.lineStart(targetLine), ScrollType.CENTER)
            return
        }
        val title = if (mode == SelectMode.EXTEND) "goto (extend to)" else "goto"
        val info = listOf(
            title,
            "g,k: buffer top",
            "l:   line end",
            "h:   line begin",
            "u:   up display line",
            "d:   down display line",
            "i:   line non blank start",
            "j:   buffer bottom",
            "e:   buffer end",
            "t:   window top",
            "b:   window bottom",
            "c:   window center",
            "a:   last buffer",
            "f:   file",
            ".:   last buffer change",
        )
        pushNextKey(editor, state, "goto", info) { key ->
            val cp = key.codepointChar() ?: return@pushNextKey true
            val buf = KakEditorBridge.buffer(editor)
            when (KakUnicode.toLower(cp)) {
                'g', 'k' -> {
                    state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
                    selectCoord(editor, state, mode, 0)
                }
                'l' -> runSelect(editor, state, mode) { b, s -> KakSelectors.selectToLineEnd(b, s, onlyMove = true) }
                'h' -> runSelect(editor, state, mode) { b, s -> KakSelectors.selectToLineBegin(b, s, onlyMove = true) }
                'i' -> runSelect(editor, state, mode) { b, s -> KakSelectors.selectToFirstNonBlank(b, s) }
                'j' -> {
                    state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
                    selectCoord(editor, state, mode, buf.lineStart(buf.lineCount - 1))
                }
                'e' -> {
                    state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
                    selectCoord(editor, state, mode, buf.backOffset)
                }
                't', 'b', 'c' -> {
                    val area = if (EditorCoreUtil.isTrueSmoothScrollingEnabled()) {
                        editor.scrollingModel.visibleAreaOnScrollingFinished
                    } else {
                        editor.scrollingModel.visibleArea
                    }
                    val targetY = when (KakUnicode.toLower(cp)) {
                        't' -> area.y
                        'b' -> area.y + (area.height - editor.lineHeight).coerceAtLeast(0)
                        else -> area.y + area.height / 2
                    }
                    val vLine = editor.yToVisualLine(targetY).coerceAtLeast(0)
                    val lLine = editor.visualToLogicalPosition(VisualPosition(vLine, 0)).line
                    selectCoord(editor, state, mode, buf.lineStart(lLine), ScrollType.MAKE_VISIBLE)
                }
                'u', 'd' -> {
                    val delta = if (KakUnicode.toLower(cp) == 'd') 1 else -1
                    val tabstop = KakEditorBridge.tabSize(editor)
                    runSelect(editor, state, mode) { b, s ->
                        val vPos = editor.offsetToVisualPosition(b.clamp(s.cursor))
                        val newVLine = (vPos.line + delta).coerceAtLeast(0)
                        val newLPos = editor.visualToLogicalPosition(VisualPosition(newVLine, vPos.column))
                        val newOff = b.clamp(editor.logicalPositionToOffset(newLPos))
                        if (newOff == b.clamp(s.cursor) && !editor.softWrapModel.isSoftWrappingEnabled) {
                            val (off, tgt) = b.offsetLine(s.cursor, s.targetColumn, delta, tabstop)
                            KakSelection(off, off, tgt)
                        } else {
                            KakSelection(newOff, newOff)
                        }
                    }
                }
                'a' -> {
                    state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
                    executeAction(editor, IdeActions.ACTION_PREVIOUS_EDITOR_TAB, false)
                }
                'f' -> openSelectedFiles(editor, state)
                '.' -> {
                    if (state.previousTextChange < 0) {
                        setStatus(editor, state, "no last modification position", isError = true)
                    } else {
                        state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
                        selectCoord(editor, state, mode, buf.clamp(state.previousTextChange), ScrollType.CENTER)
                    }
                }
                else -> setStatus(editor, state, "key not mapped", isError = true)
            }
            true
        }
    }

    private fun openSelectedFiles(editor: Editor, state: State) {
        val project = editor.project ?: return
        val buf = KakEditorBridge.buffer(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val currentFile = FileDocumentManager.getInstance().getFile(editor.document)
        val currentDir = currentFile?.parent?.path
        val basePath = project.basePath
        val resolved = ArrayList<File>()
        for (sel in cur.selections) {
            val name = buf.slice(sel)
            if (name.isEmpty() || name.any { it == '\'' || it == '\\' || it == '\u0000' }) {
                setStatus(editor, state, "filename contains invalid characters: '$name'", isError = true)
                return
            }
            val candidate = listOfNotNull(
                File(name).takeIf { it.isAbsolute },
                currentDir?.let { File(it, name) },
                basePath?.let { File(it, name) },
            ).firstOrNull { it.isFile }
            if (candidate == null) {
                setStatus(editor, state, "unable to find file '$name'", isError = true)
                return
            }
            resolved.add(candidate)
        }
        val fem = FileEditorManager.getInstance(project)
        val lfs = LocalFileSystem.getInstance()
        state.kak.jumpList.push(editor, cur)
        for ((idx, file) in resolved.withIndex()) {
            val vf = lfs.refreshAndFindFileByIoFile(file) ?: continue
            fem.openFile(vf, idx == cur.mainIndex)
        }
    }

    private fun viewCommand(editor: Editor, state: State, locked: Boolean, params: NormalParams) {
        val count = params.effectiveCount()
        val info = listOf(
            if (locked) "view (lock)" else "view",
            "v,c: center cursor (vertically)",
            "m:   center cursor (horizontally)",
            "t:   cursor on top",
            "b:   cursor on bottom",
            "<:   cursor on left",
            ">:   cursor on right",
            "h:   scroll left",
            "j:   scroll down",
            "k:   scroll up",
            "l:   scroll right",
        )
        pushNextKey(editor, state, "view", info, locked = locked) { key ->
            val cp = key.codepointChar() ?: return@pushNextKey true
            val main = KakEditorBridge.readSelections(editor, state).main
            val pt = editor.offsetToXY(main.cursor.coerceIn(0, editor.document.textLength))
            val sm = editor.scrollingModel
            val area = if (EditorCoreUtil.isTrueSmoothScrollingEnabled()) sm.visibleAreaOnScrollingFinished else sm.visibleArea
            val lineH = editor.lineHeight.coerceAtLeast(1)
            val charW = editor.component.getFontMetrics(editor.colorsScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN)).charWidth('m').coerceAtLeast(1)
            when (cp) {
                'v', 'c' -> sm.scrollVertically((pt.y - area.height / 2 + lineH / 2).coerceAtLeast(0))
                'm' -> sm.scrollHorizontally((pt.x - area.width / 2).coerceAtLeast(0))
                't' -> sm.scrollVertically(pt.y.coerceAtLeast(0))
                'b' -> sm.scrollVertically((pt.y - area.height + lineH).coerceAtLeast(0))
                '<' -> sm.scrollHorizontally(pt.x.coerceAtLeast(0))
                '>' -> sm.scrollHorizontally((pt.x - area.width + charW).coerceAtLeast(0))
                'h' -> sm.scrollHorizontally((area.x - count * charW).coerceAtLeast(0))
                'l' -> sm.scrollHorizontally((area.x + count * charW).coerceAtLeast(0))
                'j' -> sm.scrollVertically((area.y + count * lineH).coerceAtLeast(0))
                'k' -> sm.scrollVertically((area.y - count * lineH).coerceAtLeast(0))
                else -> setStatus(editor, state, "key not mapped", isError = true)
            }
            true
        }
    }

    private fun scrollPage(editor: Editor, state: State, dir: Direction, half: Boolean, params: NormalParams) {
        val sm = editor.scrollingModel
        val area = if (EditorCoreUtil.isTrueSmoothScrollingEnabled()) sm.visibleAreaOnScrollingFinished else sm.visibleArea
        val lineH = editor.lineHeight.coerceAtLeast(1)
        val visibleLines = (area.height / lineH).coerceAtLeast(4)
        val stepLines = ((visibleLines - 2) / (if (half) 2 else 1)).coerceAtLeast(1) * params.effectiveCount()
        val delta = dir.sign * stepLines
        val newY = (area.y + delta * lineH).coerceAtLeast(0)
        sm.scrollVertically(newY)

        val buf = KakEditorBridge.buffer(editor)
        val cur = KakEditorBridge.readSelections(editor, state)
        val main = cur.main
        val curLine = buf.lineOf(main.cursor)
        val topVLine = editor.yToVisualLine(newY).coerceAtLeast(0)
        val bottomVLine = (topVLine + visibleLines - 1).coerceAtLeast(topVLine)
        val topLine = editor.visualToLogicalPosition(VisualPosition(topVLine, 0)).line
        val bottomLine = editor.visualToLogicalPosition(VisualPosition(bottomVLine, 0)).line
        val targetLine = (curLine + delta).coerceIn(topLine, bottomLine.coerceAtLeast(topLine)).coerceIn(0, buf.lineCount - 1)
        val (newCursor, newTarget) = buf.offsetLine(main.cursor, main.targetColumn, targetLine - curLine, KakEditorBridge.tabSize(editor))
        val updated = cur.selections.toMutableList()
        updated[cur.mainIndex] = KakSelection(newCursor, newCursor, newTarget)
        KakEditorBridge.writeSelections(editor, state, KakSelectionList(updated, cur.mainIndex).sortAndMergeOverlapping(), recordHistory = true, scroll = false)
    }

    // ---- Marks (z, Z, <a-z>, <a-Z>) ----

    private fun saveSelectionsMark(editor: Editor, state: State, params: NormalParams, combine: Boolean) {
        val reg = KakUnicode.toLower(params.effectiveReg('^'))
        if (!registers().isMarkRegister(reg)) {
            setStatus(editor, state, "selections can only be saved to the '^' and alphabetic registers", isError = true)
            return
        }
        val cur = KakEditorBridge.readSelections(editor, state)
        fun doSave(list: KakSelectionList) {
            val buf = KakEditorBridge.buffer(editor)
            val header = "${KakEditorBridge.bufferDisplayName(editor)}@${editor.document.modificationStamp}@${list.mainIndex}"
            val descs = ArrayList<String>(list.size + 1)
            descs.add(header)
            for (sel in list.selections) {
                val al = buf.lineOf(sel.anchor)
                val cl = buf.lineOf(sel.cursor)
                descs.add("${al + 1}.${sel.anchor - buf.lineStart(al) + 1},${cl + 1}.${sel.cursor - buf.lineStart(cl) + 1}")
            }
            registers().saveMark(reg, TrackedSelectionList.captureForMark(editor, list), descs)
            setStatus(editor, state, "${if (combine) "Combined" else "Saved"} ${list.size} selections to register '$reg'")
        }
        val existing = registers().getMark(reg)
        if (combine && existing != null) {
            if (existing.document !== editor.document) {
                setStatus(editor, state, "cannot combine selections from different buffers", isError = true)
                return
            }
            promptCombine(editor, state, existing.toSelectionList(), "combine selections to register") { combined ->
                doSave(combined)
            }
        } else {
            doSave(cur)
        }
    }

    private fun restoreSelectionsMark(editor: Editor, state: State, params: NormalParams, combine: Boolean) {
        val reg = KakUnicode.toLower(params.effectiveReg('^'))
        if (!registers().isMarkRegister(reg)) {
            setStatus(editor, state, "selections can only be saved to the '^' and alphabetic registers", isError = true)
            return
        }
        val mark = registers().getMark(reg)
        if (mark == null) {
            setStatus(editor, state, "register '$reg' does not contain a selections desc", isError = true)
            return
        }
        if (!combine) {
            val targetEditor = KakEditorBridge.openEditorByUrl(editor, mark.fileUrl, mark.document)
            if (targetEditor == null) {
                setStatus(editor, state, "unable to open buffer for mark '$reg'", isError = true)
                return
            }
            val targetState = KakEditorBridge.stateOf(targetEditor) ?: return
            val restored = mark.toSelectionList()
            KakEditorBridge.writeSelections(targetEditor, targetState, restored, recordHistory = true)
            setStatus(targetEditor, targetState, "Restored ${restored.size} selections from register '$reg'")
        } else {
            if (mark.document !== editor.document) {
                setStatus(editor, state, "cannot combine selections from different buffers", isError = true)
                return
            }
            promptCombine(editor, state, mark.toSelectionList(), "combine selections from register") { combined ->
                KakEditorBridge.writeSelections(editor, state, combined, recordHistory = true)
                setStatus(editor, state, "Combined ${combined.size} selections from register '$reg'")
            }
        }
    }

    private fun promptCombine(
        editor: Editor,
        state: State,
        saved: KakSelectionList,
        title: String,
        onDone: (KakSelectionList) -> Unit,
    ) {
        val info = listOf(
            title,
            "a: append lists",
            "u: union",
            "i: intersection",
            "<: select leftmost cursor",
            ">: select rightmost cursor",
            "+: select longest",
            "-: select shortest",
        )
        pushNextKey(editor, state, "combine-selections", info) { key ->
            val cp = key.codepointChar() ?: return@pushNextKey true
            val op = when (cp) {
                'a' -> CombineOp.APPEND
                'u' -> CombineOp.UNION
                'i' -> CombineOp.INTERSECT
                '<' -> CombineOp.LEFTMOST
                '>' -> CombineOp.RIGHTMOST
                '+' -> CombineOp.LONGEST
                '-' -> CombineOp.SHORTEST
                else -> {
                    setStatus(editor, state, "no such combine operator: '$cp'", isError = true)
                    return@pushNextKey true
                }
            }
            val cur = KakEditorBridge.readSelections(editor, state)
            if (op == CombineOp.APPEND) {
                val combined = saved.selections + cur.selections
                onDone(KakSelectionList(combined, saved.size + cur.mainIndex).sortAndMergeOverlapping())
            } else {
                if (saved.size != cur.size) {
                    setStatus(editor, state, "the two selection lists don't have the same number of elements (${saved.size} vs ${cur.size})", isError = true)
                    return@pushNextKey true
                }
                val combined = saved.selections.indices.map { i ->
                    val a = saved.selections[i]
                    val b = cur.selections[i]
                    when (op) {
                        CombineOp.UNION -> KakSelection(minOf(a.min, b.min), maxOf(a.max, b.max))
                        CombineOp.INTERSECT -> KakSelection(maxOf(a.min, b.min), minOf(a.max, b.max))
                        CombineOp.LEFTMOST -> if (a.cursor > b.cursor) b else a
                        CombineOp.RIGHTMOST -> if (a.cursor < b.cursor) b else a
                        CombineOp.LONGEST -> if ((a.max - a.min) < (b.max - b.min)) b else a
                        CombineOp.SHORTEST -> if ((a.max - a.min) > (b.max - b.min)) b else a
                        CombineOp.APPEND -> a
                    }
                }
                onDone(KakSelectionList(combined, cur.mainIndex))
            }
            true
        }
    }

    // ---- Undo / Selection history / Jump list / Repeat / Macros ----

    private fun runUndoRedo(editor: Editor, actionId: String, params: NormalParams) {
        val doc = editor.document
        repeat(params.effectiveCount()) {
            val stampBefore = doc.modificationStamp
            val caretsBefore = KakEditorBridge.snapshotCarets(editor)
            executeAction(editor, actionId, false)
            // IntelliJ's default undo/redo restores caret position first without changing text
            // when `editor.undo.transparent.caret.movement` is off (e.g. after moving away or
            // exiting Insert mode). In Kakoune, `u`/`U` always undo/redo edits directly, so step
            // past a single caret-only restore when only the caret/selection changed.
            if (!editor.isDisposed && doc.modificationStamp == stampBefore &&
                KakEditorBridge.snapshotCarets(editor) != caretsBefore
            ) {
                executeAction(editor, actionId, false)
            }
        }
        val state = KakEditorBridge.stateOf(editor) ?: return
        state.kak.invalidateSelectionCache()
        if (state.mode == State.Mode.NORMAL && !editor.isDisposed) {
            val list = KakEditorBridge.readSelections(editor, state)
            KakEditorBridge.writeSelections(editor, state, list, recordHistory = false, scroll = true)
        }
    }

    private fun undoSelection(editor: Editor, state: State, dir: Direction, params: NormalParams) {
        var cur = KakEditorBridge.readSelections(editor, state)
        repeat(params.effectiveCount()) {
            val next = if (dir == Direction.BACKWARD) {
                state.kak.selectionHistory.undo(cur)
            } else {
                state.kak.selectionHistory.redo(cur)
            }
            if (next == null) {
                setStatus(editor, state, if (dir == Direction.BACKWARD) "no selection change to undo" else "no selection change to redo", isError = true)
                return
            }
            cur = next
        }
        KakEditorBridge.writeSelections(editor, state, cur, recordHistory = false)
    }

    private fun jump(editor: Editor, state: State, dir: Direction, params: NormalParams) {
        val count = params.effectiveCount()
        val cur = KakEditorBridge.readSelections(editor, state)
        val res = if (dir == Direction.FORWARD) {
            state.kak.jumpList.forward(count)
        } else {
            state.kak.jumpList.backward(editor, cur, count)
        }
        if (res == null) {
            setStatus(editor, state, if (dir == Direction.FORWARD) "no next jump" else "no previous jump", isError = true)
            return
        }
        val targetEditor = KakEditorBridge.openEditorByUrl(editor, res.fileUrl, res.document) ?: return
        val targetState = KakEditorBridge.stateOf(targetEditor) ?: return
        KakEditorBridge.writeSelections(targetEditor, targetState, res.selections, recordHistory = true, scrollType = ScrollType.CENTER)
        setStatus(targetEditor, targetState, "jumped to #${res.index} (${res.total})")
    }

    private fun repeatLastInsert(editor: Editor, state: State, context: DataContext) {
        val ks = state.kak
        val last = ks.lastInsert ?: return
        if (ks.repeatingInsert || ks.insertSession != null) return
        val input = KakInput.getInstance() ?: return
        ks.repeatingInsert = true
        try {
            val group = nextUndoGroupId()
            KakEditorBridge.runCommand(editor, "Repeat insert", group) {
                enterInsertMode(editor, state, last.mode, last.count, recordForRepeat = false, disableHooks = last.disableHooks)
                for (stroke in last.keys) {
                    if (editor.isDisposed) break
                    CompletionServiceImpl.setCompletionPhase(CompletionPhase.NoCompletion)
                    input.handleMacroKey(editor, stroke, context)
                }
                if (state.mode == State.Mode.INSERT && !editor.isDisposed) {
                    exitInsertMode(editor, state, saveLastInsert = false)
                }
            }
        } finally {
            ks.repeatingInsert = false
        }
    }

    private fun toggleMacroRecording(editor: Editor, state: State, params: NormalParams) {
        val input = KakInput.getInstance() ?: return
        if (input.macro.isRecording) {
            val reg = input.macro.recordingRegister
            input.macro.stopRecording()
            setStatus(editor, state, "macro recorded to register '$reg'")
        } else {
            val reg = KakUnicode.toLower(params.effectiveReg('@'))
            if (!registers().isMacroRegister(reg)) {
                setStatus(editor, state, "macros can only use the '@' and alphabetic registers", isError = true)
                return
            }
            input.macro.startRecording(reg)
        }
        refreshOverlays(editor, state)
    }

    private fun replayMacro(editor: Editor, state: State, params: NormalParams, context: DataContext) {
        val input = KakInput.getInstance() ?: return
        val reg = KakUnicode.toLower(params.effectiveReg('@'))
        if (!registers().isMacroRegister(reg)) {
            setStatus(editor, state, "macros can only use the '@' and alphabetic registers", isError = true)
            return
        }
        if (input.macro.isRunningRegister(reg)) {
            setStatus(editor, state, "recursive macros call detected", isError = true)
            return
        }
        if (input.macro.getRecordedKeys(reg).isEmpty()) {
            setStatus(editor, state, "register '$reg' is empty", isError = true)
            return
        }
        input.macro.playback(editor, context, params.effectiveCount(), reg)
    }

    private fun userMode(editor: Editor, state: State) {
        pushNextKey(editor, state, "user-mapping", listOf("user mapping", "(empty)")) {
            true
        }
    }

    // ---- Shell pipes (|, <a-|>, !, <a-!>, $) ----

    private data class ShellResult(val stdout: String, val exitCode: Int)

    private fun runShell(editor: Editor, cmdline: String, stdin: String, selIndex: Int, selCount: Int, paramCount: Int): ShellResult {
        val shell = if (SystemInfo.isWindows) listOf("cmd", "/c", cmdline) else listOf("/bin/sh", "-c", cmdline)
        val pb = ProcessBuilder(shell)
        val workDir = editor.project?.basePath?.let { File(it) }?.takeIf { it.isDirectory }
            ?: FileDocumentManager.getInstance().getFile(editor.document)?.parent?.path?.let { File(it) }?.takeIf { it.isDirectory }
        if (workDir != null) pb.directory(workDir)
        val env = pb.environment()
        env["kak_selection"] = stdin
        env["kak_bufname"] = KakEditorBridge.bufferDisplayName(editor)
        FileDocumentManager.getInstance().getFile(editor.document)?.path?.let { env["kak_buffile"] = it }
        env["kak_selection_count"] = selCount.toString()
        env["kak_count"] = paramCount.toString()
        env["kak_main_selection_index"] = (selIndex + 1).toString()

        val proc = pb.start()
        proc.outputStream.use { os ->
            os.write(stdin.toByteArray(StandardCharsets.UTF_8))
        }
        val stdout = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
        val finished = proc.waitFor(10, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return ShellResult(stdout, -1)
        }
        return ShellResult(stdout, proc.exitValue())
    }

    private fun promptPipe(editor: Editor, state: State, params: NormalParams, replace: Boolean) {
        val reg = params.effectiveReg('|')
        val defaultCmd = registers().getMain(reg, KakEditorBridge.registerContext(editor, state))
        val label = if (replace) "pipe:" else "pipe-to:"
        pushPrompt(editor, state, label, defaultCmd, '|', dropBlankPrefix = true) { cmdline, event ->
            if (event != PromptEvent.VALIDATE) return@pushPrompt
            val cmd = cmdline.ifEmpty { defaultCmd }
            if (cmd.isEmpty()) return@pushPrompt
            if (replace && !editor.document.isWritable) {
                setStatus(editor, state, "buffer is read-only", isError = true)
                return@pushPrompt
            }
            val cur = KakEditorBridge.readSelections(editor, state).sortAndMergeOverlapping()
            val buf = KakEditorBridge.buffer(editor)
            try {
                if (replace) {
                    val outputs = cur.selections.mapIndexed { idx, sel ->
                        val input = buf.slice(sel)
                        var out = runShell(editor, cmd, input, idx, cur.size, params.count).stdout
                        if (!input.endsWith('\n') && out.endsWith('\n')) out = out.dropLast(1)
                        out
                    }
                    KakEditorBridge.replaceSelections(editor, state, outputs, commandName = "Pipe")
                } else {
                    for ((idx, sel) in cur.selections.withIndex()) {
                        runShell(editor, cmd, buf.slice(sel), idx, cur.size, params.count)
                    }
                }
            } catch (e: Exception) {
                setStatus(editor, state, "shell error: ${e.message}", isError = true)
            }
        }
    }

    private fun promptInsertOutput(editor: Editor, state: State, params: NormalParams, mode: PasteMode) {
        val reg = params.effectiveReg('|')
        val defaultCmd = registers().getMain(reg, KakEditorBridge.registerContext(editor, state))
        val label = if (mode == PasteMode.INSERT) "insert-output:" else "append-output:"
        pushPrompt(editor, state, label, defaultCmd, '|', dropBlankPrefix = true) { cmdline, event ->
            if (event != PromptEvent.VALIDATE) return@pushPrompt
            val cmd = cmdline.ifEmpty { defaultCmd }
            if (cmd.isEmpty() || !editor.document.isWritable) return@pushPrompt
            val before = KakEditorBridge.readSelections(editor, state)
            val beforeTracked = TrackedSelectionList.capture(editor, before)
            val sorted = before.sort()
            try {
                val buf0 = KakEditorBridge.buffer(editor)
                val outputs = sorted.selections.mapIndexed { idx, sel ->
                    runShell(editor, cmd, buf0.slice(sel), idx, sorted.size, params.count).stdout
                }
                val updated = ArrayList<KakSelection>(sorted.size)
                KakEditorBridge.runWrite(editor, "Insert command output") {
                    val doc = editor.document
                    var delta = 0
                    for ((idx, sel) in sorted.selections.withIndex()) {
                        val out = outputs[idx]
                        val buf = KakBuffer(doc.charsSequence, doc)
                        val min = if (buf.isEmpty) 0 else (sel.min + delta).coerceIn(0, buf.backOffset)
                        val max = if (buf.isEmpty) 0 else (sel.max + delta).coerceIn(min, buf.backOffset)
                        val pos = if (mode == PasteMode.INSERT) min else if (buf.isEmpty) 0 else buf.charNext(max).coerceAtMost(doc.textLength)
                        doc.insertString(pos, out)
                        delta += out.length
                        val newBuf = KakBuffer(doc.charsSequence, doc)
                        updated.add(
                            if (out.isNotEmpty()) KakSelection(pos, newBuf.charPrev(pos + out.length).coerceAtLeast(pos))
                            else KakSelection(newBuf.clamp(pos), newBuf.clamp(pos))
                        )
                    }
                }
                val next = KakSelectionList(updated, sorted.mainIndex.coerceIn(updated.indices))
                state.kak.selectionHistory.commitChange(editor, before, beforeTracked, next)
                KakEditorBridge.writeSelections(editor, state, next, recordHistory = false)
            } catch (e: Exception) {
                beforeTracked.dispose()
                setStatus(editor, state, "shell error: ${e.message}", isError = true)
            }
        }
    }

    private fun promptKeepPipe(editor: Editor, state: State, params: NormalParams) {
        val reg = params.effectiveReg('|')
        val defaultCmd = registers().getMain(reg, KakEditorBridge.registerContext(editor, state))
        pushPrompt(editor, state, "keep pipe:", defaultCmd, '|', dropBlankPrefix = true) { cmdline, event ->
            if (event != PromptEvent.VALIDATE) return@pushPrompt
            val cmd = cmdline.ifEmpty { defaultCmd }
            if (cmd.isEmpty()) return@pushPrompt
            val cur = KakEditorBridge.readSelections(editor, state)
            val buf = KakEditorBridge.buffer(editor)
            try {
                val kept = ArrayList<KakSelection>()
                var newMain = -1
                for ((idx, sel) in cur.selections.withIndex()) {
                    if (runShell(editor, cmd, buf.slice(sel), idx, cur.size, params.count).exitCode == 0) {
                        kept.add(sel)
                        if (idx >= cur.mainIndex && newMain == -1) newMain = kept.lastIndex
                    }
                }
                if (kept.isEmpty()) {
                    setStatus(editor, state, "no selections remaining", isError = true)
                } else {
                    if (newMain == -1) newMain = kept.lastIndex
                    KakEditorBridge.writeSelections(editor, state, KakSelectionList(kept, newMain), recordHistory = true)
                }
            } catch (e: Exception) {
                setStatus(editor, state, "shell error: ${e.message}", isError = true)
            }
        }
    }

    // ---- Command prompt (:) ----

    private fun promptCommand(editor: Editor, state: State, params: NormalParams) {
        val reg = params.effectiveReg(':')
        val defaultCmd = registers().getMain(reg, KakEditorBridge.registerContext(editor, state))
        pushPrompt(editor, state, ":", defaultCmd, ':', dropBlankPrefix = true) { cmdline, event ->
            if (event != PromptEvent.VALIDATE) return@pushPrompt
            val trimmed = cmdline.ifEmpty { defaultCmd }.trim()
            if (trimmed.isEmpty()) return@pushPrompt
            executeExCommand(editor, state, trimmed)
        }
    }

    private fun executeExCommand(editor: Editor, state: State, cmdline: String) {
        val spaceIdx = cmdline.indexOfFirst { KakUnicode.isHorizontalBlank(it) }
        val name = if (spaceIdx < 0) cmdline else cmdline.substring(0, spaceIdx)
        val arg = if (spaceIdx < 0) "" else cmdline.substring(spaceIdx + 1).trim()
        val fdm = FileDocumentManager.getInstance()
        val project = editor.project
        val fem = project?.let { FileEditorManager.getInstance(it) }
        when (name) {
            "w", "write" -> {
                fdm.saveDocument(editor.document)
                setStatus(editor, state, "written ${KakEditorBridge.bufferDisplayName(editor)}")
            }
            "wa", "write-all" -> {
                fdm.saveAllDocuments()
                setStatus(editor, state, "written all buffers")
            }
            "q", "quit", "db", "delete-buffer", "q!", "quit!", "db!", "delete-buffer!" -> {
                val vf = fdm.getFile(editor.document)
                if (vf != null && fem != null) fem.closeFile(vf)
            }
            "wq", "write-quit" -> {
                fdm.saveDocument(editor.document)
                val vf = fdm.getFile(editor.document)
                if (vf != null && fem != null) fem.closeFile(vf)
            }
            "bn", "buffer-next" -> executeAction(editor, IdeActions.ACTION_NEXT_EDITOR_TAB, false)
            "bp", "buffer-previous" -> executeAction(editor, IdeActions.ACTION_PREVIOUS_EDITOR_TAB, false)
            "e", "edit" -> {
                if (arg.isEmpty() || fem == null) return
                val currentDir = fdm.getFile(editor.document)?.parent?.path
                val file = File(arg).takeIf { it.isAbsolute }
                    ?: currentDir?.let { File(it, arg) }
                    ?: project.basePath?.let { File(it, arg) }
                    ?: return
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
                if (vf != null) {
                    state.kak.jumpList.push(editor, KakEditorBridge.readSelections(editor, state))
                    fem.openFile(vf, true)
                } else {
                    setStatus(editor, state, "unable to find file '$arg'", isError = true)
                }
            }
            "echo" -> setStatus(editor, state, arg)
            "reg", "set-register" -> {
                val sp = arg.indexOfFirst { KakUnicode.isHorizontalBlank(it) }
                if (sp < 0) {
                    val regChar = registers().resolveName(arg)
                    if (regChar == null || !registers().isValid(regChar)) {
                        setStatus(editor, state, "no such register: '$arg'", isError = true)
                    } else {
                        val vals = registers().get(regChar, KakEditorBridge.registerContext(editor, state))
                        setStatus(editor, state, "$regChar: ${vals.joinToString(", ")}")
                    }
                } else {
                    val regName = arg.substring(0, sp)
                    val value = arg.substring(sp + 1)
                    val regChar = registers().resolveName(regName)
                    if (regChar == null || !registers().isValid(regChar)) {
                        setStatus(editor, state, "no such register: '$regName'", isError = true)
                    } else {
                        registers().setSingle(regChar, value, KakEditorBridge.registerContext(editor, state))
                    }
                }
            }
            else -> setStatus(editor, state, "no such command: '$name'", isError = true)
        }
    }
}
