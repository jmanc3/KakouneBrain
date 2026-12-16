package com.jmanc3.kakounebrain.input.macro

import com.intellij.codeInsight.completion.CompletionPhase
import com.intellij.codeInsight.completion.impl.CompletionServiceImpl
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.PotemkinProgress
import com.jmanc3.kakounebrain.input.KakInput
import javax.swing.KeyStroke

/**
 * Records and plays back pure KeyStroke macros across Kakoune's '@' and 'a'..'z' registers.
 * Supports nested macro playback, repeat counts, and per-register recursion detection.
 */
class KakMacro {
    private val keyStack = KakKeyStack()
    private val registerMacros = HashMap<Char, List<KeyStroke>>()
    private val runningRegisters = HashSet<Char>()
    private var recordingBuffer: MutableList<KeyStroke>? = null
    var recordingRegister: Char = '@'
        private set
    private var lastRegister: Char = '@'
    private var macroDepth = 0
    private var potemkinProgress: PotemkinProgress? = null

    val isRecording: Boolean
        get() = recordingBuffer != null

    val isExecutingMacro: Boolean
        get() = macroDepth > 0

    val recordedKeys: List<KeyStroke>
        get() = registerMacros[lastRegister].orEmpty()

    fun getRecordedKeys(reg: Char = '@'): List<KeyStroke> =
        registerMacros[reg.lowercaseChar()].orEmpty()

    fun isRunningRegister(reg: Char): Boolean =
        reg.lowercaseChar() in runningRegisters

    @JvmOverloads
    fun startRecording(reg: Char = '@') {
        recordingRegister = reg.lowercaseChar()
        recordingBuffer = ArrayList()
    }

    fun stopRecording() {
        val buffer = recordingBuffer ?: return
        if (buffer.isNotEmpty()) {
            registerMacros[recordingRegister] = buffer.toList()
            lastRegister = recordingRegister
        }
        recordingBuffer = null
    }

    fun recordKeyStroke(key: KeyStroke) {
        recordingBuffer?.add(key)
    }

    fun recordKeys(keys: List<KeyStroke>) {
        recordingBuffer?.addAll(keys)
    }

    fun clear() {
        recordingBuffer = null
        recordingRegister = '@'
        lastRegister = '@'
        registerMacros.clear()
        runningRegisters.clear()
        keyStack.clear()
    }

    @JvmOverloads
    fun playback(editor: Editor, context: DataContext, count: Int = 1, reg: Char = '@'): Boolean {
        val normReg = reg.lowercaseChar()
        val keys = registerMacros[normReg].orEmpty()
        if (isRecording || keys.isEmpty() || count <= 0) return false
        if (macroDepth >= MAX_MACRO_DEPTH || normReg in runningRegisters) return false

        val project = editor.project ?: return false
        val kakInput = KakInput.getInstance() ?: return false

        ++macroDepth
        runningRegisters.add(normReg)
        keyStack.addKeys(keys)
        val isInternalMacro = potemkinProgress != null
        val progress = potemkinProgress ?: PotemkinProgress(
            "Playing macro",
            project,
            null,
            "Stop",
        )
        if (potemkinProgress == null) potemkinProgress = progress
        progress.isIndeterminate = false
        progress.fraction = 0.0

        try {
            val fileEditorManager = FileEditorManager.getInstance(project)
            val initialSelectedEditor = fileEditorManager.selectedTextEditor
            val runnable = runnable@{
                try {
                    for (i in 0 until count) {
                        try {
                            progress.fraction = (i + 1).toDouble() / count
                            while (keyStack.hasStroke()) {
                                val key = keyStack.feedStroke()
                                progress.checkCanceled()
                                val nowSelected = fileEditorManager.selectedTextEditor
                                val currentEditor = if (nowSelected != null && nowSelected != initialSelectedEditor) {
                                    nowSelected
                                } else {
                                    editor
                                }
                                if (currentEditor.isDisposed) return@runnable
                                ProgressManager.getInstance().executeNonCancelableSection {
                                    // Prevent IDE autocompletion from popping up and hijacking keys during playback.
                                    CompletionServiceImpl.setCompletionPhase(CompletionPhase.NoCompletion)
                                    kakInput.handleMacroKey(currentEditor, key, context)
                                }
                            }
                        } finally {
                            keyStack.resetFirst()
                        }
                    }
                } finally {
                    keyStack.removeFirst()
                }
            }

            if (isInternalMacro) {
                runnable()
            } else {
                progress.runInSwingThread(runnable)
            }
        } finally {
            runningRegisters.remove(normReg)
            if (!isInternalMacro) {
                potemkinProgress = null
            }
            --macroDepth
        }
        return true
    }

    companion object {
        private const val MAX_MACRO_DEPTH = 100
    }
}
