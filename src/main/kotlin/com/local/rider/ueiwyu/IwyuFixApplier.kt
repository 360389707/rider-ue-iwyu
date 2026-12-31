package com.local.rider.ueiwyu

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

object IwyuFixApplier {

    data class ApplySummary(
        val modifiedFileCount: Int,
        val appliedIssueCount: Int,
        val skippedIssueCount: Int,
        val modifiedFiles: Set<String>
    )

    /**
     * Computes the new file content after applying replacements to the raw file bytes.
     * Returns Pair(beforeNormalizedText, afterNormalizedText) or null if file cannot be read.
     */
    fun computePatchedContent(filePath: String, replacements: List<TextReplacement>): Pair<String, String>? {
        val ioFile = File(filePath)
        if (!ioFile.isFile) return null

        val rawBytes = ioFile.readBytes()
        val validReps = deduplicateAndFilterReplacements(replacements, rawBytes.size)
        if (validReps.isEmpty()) return null

        val sortedAsc = validReps.sortedBy { it.offset }
        val out = ByteArrayOutputStream(rawBytes.size + 256)
        var cursor = 0
        for (rep in sortedAsc) {
            if (rep.offset < cursor) continue // skip overlapping
            out.write(rawBytes, cursor, rep.offset - cursor)
            if (rep.replacementText.isNotEmpty()) {
                out.write(rep.replacementText.toByteArray(StandardCharsets.UTF_8))
            }
            cursor = (rep.offset + rep.length).coerceAtMost(rawBytes.size)
        }
        if (cursor < rawBytes.size) {
            out.write(rawBytes, cursor, rawBytes.size - cursor)
        }

        val beforeText = String(rawBytes, StandardCharsets.UTF_8).replace("\r\n", "\n")
        val afterText = String(out.toByteArray(), StandardCharsets.UTF_8).replace("\r\n", "\n")
        return beforeText to afterText
    }

    fun previewDiff(project: Project, filePath: String, issues: List<IwyuIssue>) {
        val targetIssues = issues.filter { !it.applied && it.hasFix }
        val reps = targetIssues.flatMap { it.replacements }.filter { it.filePath.equals(filePath, ignoreCase = true) }
        if (reps.isEmpty()) {
            UeProjectResolver.notify(project, "当前选中项没有可预览的自动修复建议。", NotificationType.INFORMATION)
            return
        }

        val patched = computePatchedContent(filePath, reps)
        if (patched == null) {
            UeProjectResolver.notify(project, "无法读取文件：$filePath", NotificationType.ERROR)
            return
        }

        val (beforeText, afterText) = patched
        WriteIntentReadAction.run {
            val vFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(filePath))
            val factory = DiffContentFactory.getInstance()
            val left = if (vFile != null) factory.create(project, beforeText, vFile.fileType) else factory.create(project, beforeText)
            val right = if (vFile != null) factory.create(project, afterText, vFile.fileType) else factory.create(project, afterText)

            val title = "UE5(IWYU) 修改预览 - ${File(filePath).name}"
            val request = SimpleDiffRequest(title, left, right, "修改前", "应用修复后")
            DiffManager.getInstance().showDiff(project, request)
        }
    }

    fun applyFixes(project: Project, issues: List<IwyuIssue>, commandName: String = "UE5(IWYU): Apply clang-tidy fixes"): ApplySummary {
        val pending = issues.filter { !it.applied && it.hasFix }
        if (pending.isEmpty()) {
            return ApplySummary(0, 0, issues.size, emptySet())
        }

        // Group replacements by target file path
        val repsByFile = LinkedHashMap<String, MutableList<TextReplacement>>()
        val issuesByFile = LinkedHashMap<String, MutableSet<IwyuIssue>>()

        for (issue in pending) {
            for (rep in issue.replacements) {
                val key = rep.filePath
                repsByFile.getOrPut(key) { mutableListOf() }.add(rep)
                issuesByFile.getOrPut(key) { LinkedHashSet() }.add(issue)
            }
        }

        val modifiedFiles = LinkedHashSet<String>()
        val appliedIssues = LinkedHashSet<IwyuIssue>()

        WriteIntentReadAction.run {
            // Save any unsaved editor changes before reading raw bytes for byte-offset patching
            FileDocumentManager.getInstance().saveAllDocuments()

            WriteCommandAction.runWriteCommandAction(project, commandName, null, Runnable {
                for ((filePath, reps) in repsByFile) {
                    val patched = computePatchedContent(filePath, reps) ?: continue
                    val (beforeText, afterText) = patched
                    if (beforeText == afterText) continue

                    val ioFile = File(filePath)
                    val vFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(ioFile)
                    if (vFile != null) {
                        val document = FileDocumentManager.getInstance().getDocument(vFile)
                        if (document != null && document.isWritable) {
                            document.setText(afterText)
                            FileDocumentManager.getInstance().saveDocument(document)
                            modifiedFiles.add(filePath)
                            issuesByFile[filePath]?.forEach { issue ->
                                issue.applied = true
                                appliedIssues.add(issue)
                            }
                        }
                    }
                }
            })
        }

        // Refresh highlights for modified files
        val highlighter = IwyuHighlighterService.getInstance(project)
        for (filePath in modifiedFiles) {
            highlighter.refreshHighlightsForFile(filePath)
        }

        return ApplySummary(
            modifiedFileCount = modifiedFiles.size,
            appliedIssueCount = appliedIssues.size,
            skippedIssueCount = pending.size - appliedIssues.size,
            modifiedFiles = modifiedFiles
        )
    }

    private fun deduplicateAndFilterReplacements(reps: List<TextReplacement>, fileSize: Int): List<TextReplacement> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<TextReplacement>()
        for (rep in reps) {
            if (rep.offset < 0 || rep.offset > fileSize || rep.length < 0) continue
            val key = "${rep.offset}|${rep.length}|${rep.replacementText}"
            if (seen.add(key)) {
                result.add(rep)
            }
        }
        return result
    }
}
