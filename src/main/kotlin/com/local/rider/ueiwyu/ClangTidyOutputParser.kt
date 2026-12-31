package com.local.rider.ueiwyu

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

object ClangTidyOutputParser {

    private val STDOUT_DIAG_REGEX = Regex(
        """^(.+?):(\d+):(\d+):\s+(warning|error|fatal error):\s+(.+?)(?:\s+\[([^\]]+)])?$"""
    )

    fun parseExportFixesYaml(yamlFile: File, fallbackBuildDir: File? = null): List<IwyuIssue> {
        if (!yamlFile.isFile || yamlFile.length() == 0L) return emptyList()
        val lines = yamlFile.readLines(StandardCharsets.UTF_8)
        if (lines.isEmpty()) return emptyList()

        val issues = mutableListOf<IwyuIssue>()
        val fileBytesCache = mutableMapOf<String, ByteArray?>()

        var i = 0
        var inDiagnostics = false

        while (i < lines.size) {
            val line = lines[i]
            if (line.trim() == "Diagnostics:") {
                inDiagnostics = true
                i++
                continue
            }
            if (!inDiagnostics) {
                i++
                continue
            }
            if (line.startsWith("...")) break

            if (line.startsWith("  - ")) {
                val diagLines = mutableListOf<String>()
                diagLines.add(line)
                i++
                while (i < lines.size && !lines[i].startsWith("  - ") && !lines[i].startsWith("...")) {
                    diagLines.add(lines[i])
                    i++
                }
                parseDiagnosticBlock(diagLines, fallbackBuildDir, fileBytesCache)?.let { issues.add(it) }
            } else {
                i++
            }
        }

        return issues
    }

    fun parseStdoutFallback(stdoutLines: List<String>): List<IwyuIssue> {
        val issues = mutableListOf<IwyuIssue>()
        for (raw in stdoutLines) {
            val match = STDOUT_DIAG_REGEX.matchEntire(raw.trim()) ?: continue
            val rawPath = match.groupValues[1]
            val line = match.groupValues[2].toIntOrNull() ?: 1
            val col = match.groupValues[3].toIntOrNull() ?: 1
            val level = match.groupValues[4].replaceFirstChar { it.uppercase() }
            val message = match.groupValues[5].trim()
            val checkName = match.groupValues[6].ifBlank { "clang-tidy" }

            val normalizedPath = normalizePath(rawPath, null)
            issues.add(
                IwyuIssue(
                    id = UUID.randomUUID().toString(),
                    filePath = normalizedPath,
                    line = line,
                    column = col,
                    offset = -1,
                    level = level,
                    checkName = checkName,
                    message = message,
                    kind = classifyKind(level, checkName, message, emptyList()),
                    replacements = emptyList()
                )
            )
        }
        return issues
    }

    fun deduplicate(issues: List<IwyuIssue>): List<IwyuIssue> {
        val seen = LinkedHashMap<String, IwyuIssue>()
        for (issue in issues) {
            val key = "${issue.filePath.lowercase()}|${issue.line}|${issue.column}|${issue.checkName}|${issue.message}"
            val existing = seen[key]
            if (existing == null || (existing.kind != IwyuIssueKind.COMPILE_ERROR &&
                    (issue.kind == IwyuIssueKind.COMPILE_ERROR || (!existing.hasFix && issue.hasFix)))) {
                seen[key] = issue
            }
        }
        return seen.values.toList()
    }

    private fun parseDiagnosticBlock(
        block: List<String>,
        fallbackBuildDir: File?,
        fileBytesCache: MutableMap<String, ByteArray?>
    ): IwyuIssue? {
        var diagName = "clang-tidy"
        var level = "Warning"
        var buildDir: String? = null

        var msgText = ""
        var msgFilePath = ""
        var msgFileOffset = 0
        val replacements = mutableListOf<TextReplacement>()

        var section = "root"
        val notes = linkedSetOf<String>()
        var idx = 0

        while (idx < block.size) {
            val rawLine = block[idx]
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                idx++
                continue
            }

            val indent = rawLine.indexOfFirst { it != ' ' }.let { if (it < 0) 0 else it }

            if (indent <= 4) {
                val content = if (rawLine.startsWith("  - ")) rawLine.substring(4) else trimmed
                when {
                    content.startsWith("DiagnosticName:") -> {
                        section = "root"
                        diagName = readYamlValue(block, idx, content.substringAfter("DiagnosticName:")).also { idx = it.second }.first
                        continue
                    }
                    content.startsWith("Level:") -> {
                        section = "root"
                        level = readYamlValue(block, idx, content.substringAfter("Level:")).also { idx = it.second }.first
                        continue
                    }
                    content.startsWith("BuildDirectory:") -> {
                        section = "root"
                        buildDir = readYamlValue(block, idx, content.substringAfter("BuildDirectory:")).also { idx = it.second }.first
                        continue
                    }
                    content.startsWith("DiagnosticMessage:") -> {
                        section = "message"
                        idx++
                        continue
                    }
                    content.startsWith("Notes:") -> {
                        section = "notes"
                        idx++
                        continue
                    }
                }
            }

            if (section == "notes" && indent == 6 && trimmed.startsWith("- Message:")) {
                val (note, next) = readYamlValue(block, idx, trimmed.substringAfter("- Message:"))
                notes.add(note)
                idx = next
                continue
            }
            if (section == "message") {
                if (indent == 6) {
                    when {
                        trimmed.startsWith("Message:") -> {
                            msgText = readYamlValue(block, idx, trimmed.substringAfter("Message:")).also { idx = it.second }.first
                            continue
                        }
                        trimmed.startsWith("FilePath:") -> {
                            msgFilePath = readYamlValue(block, idx, trimmed.substringAfter("FilePath:")).also { idx = it.second }.first
                            continue
                        }
                        trimmed.startsWith("FileOffset:") -> {
                            val rawVal = readYamlValue(block, idx, trimmed.substringAfter("FileOffset:")).also { idx = it.second }.first
                            msgFileOffset = rawVal.toIntOrNull() ?: 0
                            continue
                        }
                        trimmed.startsWith("Replacements:") -> {
                            val rest = trimmed.substringAfter("Replacements:").trim()
                            section = if (rest == "[]") "message" else "replacements"
                            idx++
                            continue
                        }
                    }
                }
            } else if (section == "replacements") {
                if (indent <= 6 && !trimmed.startsWith("-")) {
                    section = "message"
                    continue
                }
                if (trimmed.startsWith("- ")) {
                    val repLines = mutableListOf<String>()
                    repLines.add(rawLine)
                    idx++
                    while (idx < block.size) {
                        val next = block[idx]
                        val nextIndent = next.indexOfFirst { it != ' ' }.let { if (it < 0) 0 else it }
                        val nextTrim = next.trim()
                        if (nextTrim.isEmpty()) {
                            idx++
                            continue
                        }
                        if (nextIndent <= 6 || (nextIndent == 8 && nextTrim.startsWith("- "))) {
                            break
                        }
                        repLines.add(next)
                        idx++
                    }
                    parseReplacementBlock(repLines, buildDir, fallbackBuildDir)?.let { replacements.add(it) }
                    continue
                }
            }

            idx++
        }

        if (msgFilePath.isBlank() || msgText.isBlank()) return null

        val baseDir = buildDir?.takeIf { it.isNotBlank() }?.let { File(it) } ?: fallbackBuildDir
        val normalizedPath = normalizePath(msgFilePath, baseDir)
        val (lineNum, colNum) = offsetToLineColumn(normalizedPath, msgFileOffset, fileBytesCache)
        val kind = classifyKind(level, diagName, msgText, replacements)
        if (kind == IwyuIssueKind.COMPILE_ERROR && notes.isNotEmpty()) {
            msgText += notes.joinToString("; ", prefix = " — ")
        }

        return IwyuIssue(
            id = UUID.randomUUID().toString(),
            filePath = normalizedPath,
            line = lineNum,
            column = colNum,
            offset = msgFileOffset,
            level = level.ifBlank { "Warning" },
            checkName = diagName.ifBlank { "clang-tidy" },
            message = msgText,
            kind = kind,
            replacements = replacements
        )
    }

    private fun parseReplacementBlock(
        repLines: List<String>,
        buildDir: String?,
        fallbackBuildDir: File?
    ): TextReplacement? {
        var filePath = ""
        var offset = -1
        var length = -1
        var text = ""

        var idx = 0
        while (idx < repLines.size) {
            val raw = repLines[idx]
            val trimmed = raw.trim().removePrefix("- ").trim()
            when {
                trimmed.startsWith("FilePath:") -> {
                    filePath = readYamlValue(repLines, idx, trimmed.substringAfter("FilePath:")).also { idx = it.second }.first
                    continue
                }
                trimmed.startsWith("Offset:") -> {
                    val v = readYamlValue(repLines, idx, trimmed.substringAfter("Offset:")).also { idx = it.second }.first
                    offset = v.toIntOrNull() ?: -1
                    continue
                }
                trimmed.startsWith("Length:") -> {
                    val v = readYamlValue(repLines, idx, trimmed.substringAfter("Length:")).also { idx = it.second }.first
                    length = v.toIntOrNull() ?: -1
                    continue
                }
                trimmed.startsWith("ReplacementText:") -> {
                    text = readYamlValue(repLines, idx, trimmed.substringAfter("ReplacementText:")).also { idx = it.second }.first
                    continue
                }
            }
            idx++
        }

        if (filePath.isBlank() || offset < 0 || length < 0) return null
        val baseDir = buildDir?.takeIf { it.isNotBlank() }?.let { File(it) } ?: fallbackBuildDir
        return TextReplacement(
            filePath = normalizePath(filePath, baseDir),
            offset = offset,
            length = length,
            replacementText = text
        )
    }

    /**
     * Reads a YAML scalar starting on lines[startIdx] after the key colon.
     * Supports single-quoted, double-quoted (including wrapped multi-line), and plain scalars.
     * Returns Pair(parsedValue, nextIndex).
     */
    private fun readYamlValue(lines: List<String>, startIdx: Int, afterColon: String): Pair<String, Int> {
        val trimmed = afterColon.trim()
        if (trimmed.isEmpty()) {
            return "" to (startIdx + 1)
        }

        val keyIndent = lines[startIdx].indexOfFirst { it != ' ' }.let { if (it < 0) 0 else it }

        if (trimmed.startsWith("'")) {
            val sb = StringBuilder(trimmed)
            var idx = startIdx + 1
            while (!isCompleteSingleQuoted(sb.toString()) && idx < lines.size) {
                val cont = lines[idx].trim()
                sb.append(' ').append(cont)
                idx++
            }
            return unquoteSingle(sb.toString()) to idx
        }

        if (trimmed.startsWith("\"")) {
            val sb = StringBuilder(trimmed)
            var idx = startIdx + 1
            while (!isCompleteDoubleQuoted(sb.toString()) && idx < lines.size) {
                val cont = lines[idx].trim()
                sb.append(' ').append(cont)
                idx++
            }
            return unquoteDouble(sb.toString()) to idx
        }

        // Plain scalar (possibly wrapped onto more-indented continuation lines)
        val sb = StringBuilder(trimmed)
        var idx = startIdx + 1
        while (idx < lines.size) {
            val next = lines[idx]
            val nextTrim = next.trim()
            if (nextTrim.isEmpty()) break
            val nextIndent = next.indexOfFirst { it != ' ' }.let { if (it < 0) 0 else it }
            if (nextIndent > keyIndent + 2 && !nextTrim.startsWith("-") && !nextTrim.contains(": ") && !nextTrim.endsWith(":")) {
                sb.append(' ').append(nextTrim)
                idx++
            } else {
                break
            }
        }
        return sb.toString() to idx
    }

    private fun isCompleteSingleQuoted(s: String): Boolean {
        if (s.length < 2 || !s.startsWith("'") || !s.endsWith("'")) return false
        var trailingQuotes = 0
        var p = s.length - 1
        while (p >= 1 && s[p] == '\'') {
            trailingQuotes++
            p--
        }
        return trailingQuotes % 2 == 1
    }

    private fun isCompleteDoubleQuoted(s: String): Boolean {
        if (s.length < 2 || !s.startsWith("\"") || !s.endsWith("\"")) return false
        var backslashes = 0
        var p = s.length - 2
        while (p >= 1 && s[p] == '\\') {
            backslashes++
            p--
        }
        return backslashes % 2 == 0
    }

    private fun unquoteSingle(s: String): String {
        val inner = if (s.length >= 2 && s.startsWith("'") && s.endsWith("'")) {
            s.substring(1, s.length - 1)
        } else s
        return inner.replace("''", "'")
    }

    private fun unquoteDouble(s: String): String {
        val inner = if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s.substring(1, s.length - 1)
        } else s
        val out = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                when (val next = inner[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '\\' -> out.append('\\')
                    '"' -> out.append('"')
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun classifyKind(level: String, check: String, message: String, replacements: List<TextReplacement>): IwyuIssueKind {
        // An error may itself suggest inserting an include. Never whitelist it as advice.
        if (check == "clang-diagnostic-error" || level.equals("Error", true) ||
            level.equals("Fatal error", true) || level.equals("Fatal", true)) {
            return IwyuIssueKind.COMPILE_ERROR
        }
        val lower = message.lowercase()
        if (lower.contains("not used directly") ||
            lower.contains("is not used") ||
            lower.contains("unused include")
        ) {
            return IwyuIssueKind.UNUSED_INCLUDE
        }
        if (lower.contains("no header providing") ||
            lower.contains("not directly included") ||
            replacements.any { it.length == 0 && it.replacementText.contains("#include") }
        ) {
            return IwyuIssueKind.MISSING_INCLUDE
        }
        if (replacements.isNotEmpty() && replacements.all { it.length > 0 && it.replacementText.isEmpty() }) {
            return IwyuIssueKind.UNUSED_INCLUDE
        }
        return IwyuIssueKind.OTHER
    }

    private fun normalizePath(rawPath: String, baseDir: File?): String {
        val f = File(rawPath)
        val resolved = if (f.isAbsolute || baseDir == null) f else File(baseDir, rawPath)
        return try {
            resolved.canonicalPath
        } catch (_: Exception) {
            resolved.absolutePath
        }
    }

    private fun offsetToLineColumn(
        filePath: String,
        byteOffset: Int,
        cache: MutableMap<String, ByteArray?>
    ): Pair<Int, Int> {
        if (byteOffset <= 0) return 1 to 1
        val bytes = cache.getOrPut(filePath) {
            val f = File(filePath)
            if (f.isFile) f.readBytes() else null
        } ?: return 1 to 1

        val limit = byteOffset.coerceAtMost(bytes.size)
        var line = 1
        var lineStart = 0
        for (i in 0 until limit) {
            if (bytes[i] == '\n'.code.toByte()) {
                line++
                lineStart = i + 1
            }
        }
        val colText = String(bytes, lineStart, limit - lineStart, StandardCharsets.UTF_8)
        return line to (colText.length + 1)
    }
}
