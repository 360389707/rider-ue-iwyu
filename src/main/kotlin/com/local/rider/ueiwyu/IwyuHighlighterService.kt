package com.local.rider.ueiwyu

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import java.awt.Color
import java.io.File

@Service(Service.Level.PROJECT)
class IwyuHighlighterService(private val project: Project) : Disposable {

    private var latestReport: IwyuRunReport? = null
    private val issuesByPath = LinkedHashMap<String, List<IwyuIssue>>()
    private val activeHighlighters = mutableMapOf<Editor, MutableList<RangeHighlighter>>()
    private val listeners = mutableListOf<(IwyuRunReport?) -> Unit>()

    init {
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            applyHighlightsForVirtualFile(file)
                        }
                    }
                }
            }
        )
    }

    fun getLatestReport(): IwyuRunReport? = latestReport

    fun addReportListener(listener: (IwyuRunReport?) -> Unit) {
        listeners.add(listener)
    }

    fun updateReport(report: IwyuRunReport) {
        latestReport = report
        issuesByPath.clear()
        for (issue in report.issues) {
            val key = canonicalKey(issue.filePath)
            issuesByPath[key] = (issuesByPath[key] ?: emptyList()) + issue
        }

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            WriteIntentReadAction.run {
                refreshAllOpenEditors()
                listeners.forEach { it(report) }
            }
        }
    }

    fun clearHighlights() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            removeAllHighlighters()
        }
    }

    fun refreshHighlightsForFile(filePath: String) {
        val targetKey = canonicalKey(filePath)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            WriteIntentReadAction.run {
                val fem = FileEditorManager.getInstance(project)
                for (fe in fem.allEditors) {
                    val editor = (fe as? TextEditor)?.editor ?: continue
                    val vFile = FileDocumentManager.getInstance().getFile(editor.document) ?: continue
                    if (canonicalKey(vFile.path) == targetKey) {
                        applyHighlightsToEditor(editor, targetKey)
                    }
                }
            }
        }
    }

    private fun refreshAllOpenEditors() {
        removeAllHighlighters()
        val fem = FileEditorManager.getInstance(project)
        for (fe in fem.allEditors) {
            val editor = (fe as? TextEditor)?.editor ?: continue
            val vFile = FileDocumentManager.getInstance().getFile(editor.document) ?: continue
            applyHighlightsToEditor(editor, canonicalKey(vFile.path))
        }
    }

    private fun applyHighlightsForVirtualFile(vFile: VirtualFile) {
        val key = canonicalKey(vFile.path)
        val fem = FileEditorManager.getInstance(project)
        for (fe in fem.getEditors(vFile)) {
            val editor = (fe as? TextEditor)?.editor ?: continue
            applyHighlightsToEditor(editor, key)
        }
    }

    private fun applyHighlightsToEditor(editor: Editor, fileKey: String) {
        if (editor.isDisposed) return
        activeHighlighters.remove(editor)?.forEach { h ->
            if (h.isValid) editor.markupModel.removeHighlighter(h)
        }

        val issues = issuesByPath[fileKey]?.filter { !it.applied } ?: return
        if (issues.isEmpty()) return

        val document = editor.document
        val list = mutableListOf<RangeHighlighter>()

        for (issue in issues) {
            val lineIdx = (issue.line - 1).coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
            if (document.lineCount == 0) continue
            val lineStart = document.getLineStartOffset(lineIdx)
            val lineEnd = document.getLineEndOffset(lineIdx)
            if (lineStart >= lineEnd) continue

            val startOffset = (lineStart + (issue.column - 1).coerceAtLeast(0)).coerceIn(lineStart, lineEnd)
            val endOffset = lineEnd
            if (startOffset >= endOffset) continue

            val waveColor = when (issue.kind) {
                IwyuIssueKind.UNUSED_INCLUDE -> JBColor(Color(0xD9, 0x77, 0x06), Color(0xF5, 0x9E, 0x0B))
                IwyuIssueKind.COMPILE_ERROR -> JBColor(Color(0xDC, 0x26, 0x26), Color(0xF8, 0x71, 0x71))
                IwyuIssueKind.MISSING_INCLUDE -> JBColor(Color(0x25, 0x63, 0xEB), Color(0x60, 0xA5, 0xFA))
                IwyuIssueKind.OTHER -> JBColor.GRAY
            }

            val attrs = TextAttributes().apply {
                effectType = EffectType.WAVE_UNDERSCORE
                effectColor = waveColor
            }

            val highlighter = editor.markupModel.addRangeHighlighter(
                startOffset,
                endOffset,
                if (issue.kind == IwyuIssueKind.COMPILE_ERROR) HighlighterLayer.ERROR else HighlighterLayer.WARNING,
                attrs,
                HighlighterTargetArea.EXACT_RANGE
            )
            highlighter.setErrorStripeMarkColor(waveColor)
            highlighter.errorStripeTooltip = "[${issue.kind.displayName}] ${issue.message} (${issue.checkName})"
            list.add(highlighter)
        }

        if (list.isNotEmpty()) {
            activeHighlighters[editor] = list
        }
    }

    private fun removeAllHighlighters() {
        for ((editor, list) in activeHighlighters) {
            if (!editor.isDisposed) {
                list.forEach { h -> if (h.isValid) editor.markupModel.removeHighlighter(h) }
            }
        }
        activeHighlighters.clear()
    }

    private fun canonicalKey(path: String): String {
        return try {
            File(path).canonicalPath.lowercase()
        } catch (_: Exception) {
            File(path).absolutePath.lowercase()
        }
    }

    override fun dispose() {
        removeAllHighlighters()
        listeners.clear()
    }

    companion object {
        fun getInstance(project: Project): IwyuHighlighterService =
            project.getService(IwyuHighlighterService::class.java)
    }
}
