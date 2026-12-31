package com.local.rider.ueiwyu

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.Key
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

object WhitelistHeaderExpander {

    private val LOG = Logger.getInstance(WhitelistHeaderExpander::class.java)
    private val INCLUDE_DIRECTIVE_REGEX = Regex("""^\s*#\s*include\s+["<]([^">]+)[">]""")
    private val CLANG_H_LINE_REGEX = Regex("""^\.+\s+(.+)$""")
    private val DEFINE_MACRO_REGEX = Regex("""^#define\s+([A-Za-z_][A-Za-z0-9_]*)""")
    private val MISSING_SYMBOL_REGEX = Regex("""no header providing "([^"]+)" is directly included""")
    private val TYPEDEF_REGEX = Regex("""\btypedef\b[^;{}]*?\b([A-Za-z_][A-Za-z0-9_]*)\s*(?:\[[^\]]*])?\s*;""")
    private val USING_ALIAS_REGEX = Regex("""\busing\s+([A-Za-z_][A-Za-z0-9_]*)\s*=""")
    private val TYPE_OR_NS_REGEX = Regex("""\b(?:class|struct|union|namespace|enum(?:\s+(?:class|struct))?)\s+(?:[A-Z0-9_]+_API\s+)?([A-Za-z_][A-Za-z0-9_]*)\b""")
    private val FUNC_DECL_REGEX = Regex("""\b(?:FORCEINLINE|FORCENOINLINE|inline|constexpr|extern)\b[^;{}()]*?\b([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
    private val EXTERN_VAR_REGEX = Regex("""\bextern\b[^;{}()]*?\b([A-Za-z_][A-Za-z0-9_]*)\s*(?:\[[^\]]*])?\s*;""")
    private val GENERIC_NAMESPACES = setOf("std", "UE", "detail", "internal", "Private")
    private val SOURCE_EXTENSIONS = setOf("cpp", "cc", "cxx", "c")
    private val HEADER_EXTENSIONS = setOf("h", "hpp", "hh", "hxx", "inl")
    private val TWO_TOKEN_FLAGS = setOf(
        "-xclang", "-xpreprocessor", "-mllvm", "-x",
        "-include", "/fi", "-i", "/i", "-isystem", "-imsvc", "-d", "-u", "--target"
    )

    private data class CompileEntry(
        val file: String,
        val directory: String,
        val command: String
    )

    private data class CacheKey(
        val compileDbPath: String,
        val compileDbLastModified: Long,
        val compilerExe: String,
        val workDir: String,
        val flagsFingerprint: String,
        val whitelistHeader: String
    )

    private data class ExpandedWhitelist(
        val headers: Set<String>,
        val macros: Set<String>,
        val declaredSymbols: Set<String>,
        val scopedOwners: Map<String, List<File>>
    )

    data class FilterResult(
        val keptIssues: List<IwyuIssue>,
        val filteredCount: Int,
        val matchedWhitelists: List<String>
    )

    private val expandedHeaderCache = ConcurrentHashMap<CacheKey, ExpandedWhitelist>()

    fun parseWhitelistSetting(raw: String): List<String> {
        return raw.split(';', ',', '\n', '\r')
            .map { it.trim().trim('"', '<', '>').replace('\\', '/') }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
    }

    fun filterMissingIncludes(
        targetFile: File,
        issues: List<IwyuIssue>,
        compileDbFile: File,
        whitelistHeaders: List<String>,
        indicator: ProgressIndicator,
        onLog: (String) -> Unit
    ): FilterResult {
        if (issues.none { it.kind == IwyuIssueKind.MISSING_INCLUDE }) {
            return FilterResult(issues, 0, emptyList())
        }

        val entry = findCompileEntry(compileDbFile, targetFile)
        val compileCtx = if (entry != null) {
            extractCompileContext(entry)
        } else {
            CompileContext(emptySet(), emptyList())
        }
        val forceIncludedSet = compileCtx.forceIncluded

        val includesInfo = collectDirectIncludesWithCompanionHeader(targetFile)
        val companionDirectHeaders = HashSet<String>()
        val companionDirectFiles = LinkedHashSet<File>()
        if (includesInfo.companionDirectIncludes.isNotEmpty()) {
            val localDirs = listOfNotNull(includesInfo.companionHeader?.parentFile, targetFile.parentFile)
            for (inc in includesInfo.companionDirectIncludes) {
                companionDirectHeaders.add(inc)
                val resolved = resolveHeaderFile(inc, localDirs, compileCtx.includeDirs)
                if (resolved != null && resolved.isFile) {
                    companionDirectHeaders.add(normalizeFsPath(resolved.absolutePath))
                    if (!resolved.name.endsWith(".generated.h", ignoreCase = true)) {
                        companionDirectFiles.add(resolved.canonicalFile)
                    }
                }
            }
        }
        val (companionSymbols, companionOwners) = if (companionDirectFiles.isNotEmpty()) {
            indexDeclaredSymbols(companionDirectFiles)
        } else {
            emptySet<String>() to emptyMap()
        }

        val matchedWhitelists = if (whitelistHeaders.isNotEmpty()) {
            val directIncludes = includesInfo.allIncludes
            val directMatched = whitelistHeaders.filter { wl ->
                directIncludes.any { inc -> headerMatches(inc, wl) }
            }
            val remaining = whitelistHeaders.filter { it !in directMatched }
            if (remaining.isNotEmpty() && compileCtx.includeDirs.isNotEmpty()) {
                val transitiveMatched = findTransitiveWhitelistMatches(
                    targetFile,
                    directIncludes,
                    remaining,
                    compileCtx.includeDirs
                )
                directMatched + transitiveMatched
            } else {
                directMatched
            }
        } else {
            emptyList()
        }

        val expandedHeaders = HashSet<String>()
        val expandedMacros = HashSet<String>()
        val expandedDeclaredSymbols = HashSet<String>()
        val expandedScopedOwners = HashMap<String, MutableList<File>>()
        if (matchedWhitelists.isNotEmpty()) {
            if (entry == null) {
                onLog("[Whitelist] 未在 ${compileDbFile.name} 中找到 ${targetFile.name} 的编译命令，跳过白名单展开。")
            } else {
                for (wl in matchedWhitelists) {
                    if (indicator.isCanceled) throw ProcessCanceledException()
                    val expanded = expandWhitelistHeader(compileDbFile, entry, wl, indicator, onLog)
                    expandedHeaders.addAll(expanded.headers)
                    expandedMacros.addAll(expanded.macros)
                    expandedDeclaredSymbols.addAll(expanded.declaredSymbols)
                    for ((owner, files) in expanded.scopedOwners) {
                        expandedScopedOwners.computeIfAbsent(owner) { mutableListOf() }.addAll(files)
                    }
                }
            }
        }

        val kept = mutableListOf<IwyuIssue>()
        var forceIncludeFiltered = 0
        var companionHeaderFiltered = 0
        var whitelistFiltered = 0
        for (issue in issues) {
            if (issue.kind == IwyuIssueKind.MISSING_INCLUDE) {
                val suggestedHeaders = extractSuggestedHeaders(issue)
                if (suggestedHeaders.isNotEmpty()) {
                    if (suggestedHeaders.all { isForceIncludedHeader(it, forceIncludedSet) }) {
                        forceIncludeFiltered++
                        continue
                    }
                    if (companionDirectHeaders.isNotEmpty() && suggestedHeaders.all { isCoveredByExpanded(it, companionDirectHeaders) }) {
                        companionHeaderFiltered++
                        continue
                    }
                    if (expandedHeaders.isNotEmpty() && suggestedHeaders.all { isCoveredByExpanded(it, expandedHeaders) }) {
                        whitelistFiltered++
                        continue
                    }
                }
                val missingSymbol = MISSING_SYMBOL_REGEX.find(issue.message)?.groupValues?.getOrNull(1)
                if (missingSymbol != null) {
                    if (companionSymbols.isNotEmpty() && isSymbolCoveredByWhitelist(
                            missingSymbol,
                            emptySet(),
                            companionSymbols,
                            companionOwners
                        )
                    ) {
                        companionHeaderFiltered++
                        continue
                    }
                    if ((expandedMacros.isNotEmpty() || expandedDeclaredSymbols.isNotEmpty()) && isSymbolCoveredByWhitelist(
                            missingSymbol,
                            expandedMacros,
                            expandedDeclaredSymbols,
                            expandedScopedOwners
                        )
                    ) {
                        whitelistFiltered++
                        continue
                    }
                }
            }
            kept.add(issue)
        }

        if (forceIncludeFiltered > 0) {
            onLog("[ForceInclude] 已过滤 $forceIncludeFiltered 条针对编译器强制包含头文件（如 Definitions.h）的直接包含建议。")
        }
        if (companionHeaderFiltered > 0) {
            onLog("[CompanionHeader] 已过滤 $companionHeaderFiltered 条同名头文件已覆盖的直接包含建议。")
        }
        if (whitelistFiltered > 0) {
            onLog("[Whitelist] 已按白名单 (${matchedWhitelists.joinToString(", ")}) 过滤 $whitelistFiltered 条直接包含建议。")
        }
        return FilterResult(kept, forceIncludeFiltered + companionHeaderFiltered + whitelistFiltered, matchedWhitelists)
    }

    private data class DirectIncludesInfo(
        val allIncludes: Set<String>,
        val companionHeader: File?,
        val companionDirectIncludes: Set<String>
    )

    private fun collectDirectIncludesWithCompanionHeader(targetFile: File): DirectIncludesInfo {
        val includes = LinkedHashSet<String>()
        val ownIncludes = readDirectIncludes(targetFile)
        includes.addAll(ownIncludes)

        var companionHeader: File? = null
        val companionDirect = LinkedHashSet<String>()
        val ext = targetFile.extension.lowercase()
        if (ext in SOURCE_EXTENSIONS) {
            val found = findCompanionHeader(targetFile, ownIncludes)
            if (found != null && found.isFile) {
                companionHeader = found
                val cIncs = readDirectIncludes(found)
                companionDirect.addAll(cIncs)
                includes.addAll(cIncs)
            }
        }
        return DirectIncludesInfo(includes, companionHeader, companionDirect)
    }

    private fun readDirectIncludes(file: File): List<String> {
        if (!file.isFile) return emptyList()
        val result = mutableListOf<String>()
        try {
            file.forEachLine(StandardCharsets.UTF_8) { line ->
                val match = INCLUDE_DIRECTIVE_REGEX.find(line)
                if (match != null) {
                    result.add(normalizeHeaderPath(match.groupValues[1]))
                }
            }
        } catch (ex: Exception) {
            LOG.warn("Failed to read includes from ${file.absolutePath}", ex)
        }
        return result
    }

    private fun findCompanionHeader(sourceFile: File, ownIncludes: List<String>): File? {
        val stem = sourceFile.nameWithoutExtension
        val parentDir = sourceFile.parentFile ?: return null

        // 1. Same directory sibling header
        for (hExt in HEADER_EXTENSIONS) {
            val sibling = File(parentDir, "$stem.$hExt")
            if (sibling.isFile) return sibling
        }

        // 2. Private -> Public mirror (common in UE5 modules)
        val normParent = normalizeFsPath(parentDir.absolutePath)
        val privateIdx = normParent.indexOf("/private", ignoreCase = true)
        if (privateIdx >= 0) {
            val publicParent = normParent.substring(0, privateIdx) + "/Public" + normParent.substring(privateIdx + "/private".length)
            for (hExt in HEADER_EXTENSIONS) {
                val mirror = File(publicParent, "$stem.$hExt")
                if (mirror.isFile) return mirror
            }
        }

        // 3. Match include path ending with /<stem>.h (e.g. "NeonSystems/NeonFontPrewarm/NeonFontPrewarmSettings.h")
        val matchedInc = ownIncludes.firstOrNull { inc ->
            val fileName = inc.substringAfterLast('/')
            HEADER_EXTENSIONS.any { hExt -> fileName.equals("$stem.$hExt", ignoreCase = true) }
        }
        if (matchedInc != null) {
            var cur: File? = parentDir
            repeat(8) {
                val dir = cur ?: return@repeat
                val candidate = File(dir, matchedInc)
                if (candidate.isFile) return candidate
                val publicCandidate = File(File(dir, "Public"), matchedInc)
                if (publicCandidate.isFile) return publicCandidate
                cur = dir.parentFile
            }
        }
        return null
    }

    private fun expandWhitelistHeader(
        compileDbFile: File,
        entry: CompileEntry,
        whitelistHeader: String,
        indicator: ProgressIndicator,
        onLog: (String) -> Unit
    ): ExpandedWhitelist {
        val empty = ExpandedWhitelist(emptySet(), emptySet(), emptySet(), emptyMap())
        val tokens = tokenizeCommand(entry.command)
        if (tokens.isEmpty()) return empty

        val compilerExe = tokens[0]
        val workDir = File(entry.directory)
        val cleanedFlags = buildCleanedFlags(tokens.drop(1), entry.file, workDir)
        val flagsFingerprint = cleanedFlags.joinToString("\n")

        val cacheKey = CacheKey(
            compileDbPath = normalizeFsPath(compileDbFile.absolutePath),
            compileDbLastModified = compileDbFile.lastModified(),
            compilerExe = normalizeFsPath(compilerExe),
            workDir = normalizeFsPath(workDir.absolutePath),
            flagsFingerprint = flagsFingerprint,
            whitelistHeader = whitelistHeader.lowercase()
        )

        expandedHeaderCache[cacheKey]?.let { cached ->
            onLog("[Whitelist] 命中缓存：$whitelistHeader（${cached.headers.size} 个头文件，${cached.macros.size} 个宏，0 ms）")
            return cached
        }

        val isClangCl = File(compilerExe).name.contains("clang-cl", ignoreCase = true)
        val tempDir = Files.createTempDirectory("ue5-iwyu-wl-").toFile()
        val startNs = System.nanoTime()
        try {
            val stubFile = File(tempDir, "whitelist_probe.cpp")
            stubFile.writeText("#include \"$whitelistHeader\"\n", StandardCharsets.UTF_8)

            val rspFile = File(tempDir, "whitelist_probe.rsp")
            rspFile.writeText(cleanedFlags.joinToString("\n") + "\n", StandardCharsets.UTF_8)

            val args = mutableListOf(compilerExe, "@${rspFile.absolutePath}")
            if (isClangCl) {
                args.add(stubFile.absolutePath)
                args.addAll(listOf("/E", "/clang:-H", "/clang:-dM"))
            } else {
                args.addAll(listOf("-E", "-H", "-dM", stubFile.absolutePath))
            }

            val cmd = GeneralCommandLine(args)
                .withWorkDirectory(workDir)
                .withCharset(StandardCharsets.UTF_8)

            indicator.text2 = "正在展开白名单头文件：$whitelistHeader"
            val outputBuffer = StringBuilder()
            val handler = OSProcessHandler(cmd)
            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    synchronized(outputBuffer) {
                        outputBuffer.append(event.text)
                    }
                }
            })
            handler.startNotify()
            while (!handler.isProcessTerminated) {
                if (indicator.isCanceled) {
                    handler.destroyProcess()
                    throw ProcessCanceledException()
                }
                handler.waitFor(100)
            }

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val exitCode = handler.exitCode ?: -1
            val outputLines = synchronized(outputBuffer) { outputBuffer.toString().lineSequence().toList() }
            val headers = HashSet<String>()
            val macros = HashSet<String>()
            val resolvedFiles = LinkedHashSet<File>()
            headers.add(normalizeHeaderPath(whitelistHeader))

            for (line in outputLines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val hMatch = CLANG_H_LINE_REGEX.matchEntire(trimmed)
                if (hMatch != null) {
                    val rawPath = hMatch.groupValues[1].trim()
                    if (rawPath.isNotEmpty()) {
                        headers.add(normalizeHeaderPath(rawPath))
                        val resolved = File(rawPath).let { if (it.isAbsolute) it else File(workDir, rawPath) }
                        headers.add(normalizeFsPath(resolved.absolutePath))
                        if (resolved.isFile) {
                            resolvedFiles.add(resolved.canonicalFile)
                        }
                    }
                    continue
                }
                val mMatch = DEFINE_MACRO_REGEX.find(trimmed)
                if (mMatch != null) {
                    macros.add(mMatch.groupValues[1])
                }
            }

            if (exitCode != 0 && headers.size <= 1) {
                val tail = outputLines.filter { it.isNotBlank() }.takeLast(5).joinToString(" | ")
                onLog("[Whitelist] 展开 $whitelistHeader 失败（exit=$exitCode，耗时 ${elapsedMs} ms）：$tail")
                return empty
            }

            val (declaredSymbols, scopedOwners) = indexDeclaredSymbols(resolvedFiles)
            val totalElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val result = ExpandedWhitelist(headers, macros, declaredSymbols, scopedOwners)
            expandedHeaderCache[cacheKey] = result
            onLog("[Whitelist] 展开 $whitelistHeader 完成：${headers.size} 个路径条目，${macros.size} 个宏，${declaredSymbols.size} 个符号，耗时 $totalElapsedMs ms（已缓存）")
            return result
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (ex: Exception) {
            LOG.warn("Failed to expand whitelist header $whitelistHeader", ex)
            onLog("[Whitelist] 展开 $whitelistHeader 异常：${ex.message}")
            return empty
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun indexDeclaredSymbols(files: Collection<File>): Pair<Set<String>, Map<String, List<File>>> {
        val symbols = HashSet<String>()
        val owners = HashMap<String, MutableList<File>>()
        for (file in files) {
            try {
                file.forEachLine(StandardCharsets.UTF_8) { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith("//") || line.startsWith("*") || line.startsWith("#")) {
                        return@forEachLine
                    }
                    TYPEDEF_REGEX.find(line)?.let { symbols.add(it.groupValues[1]) }
                    USING_ALIAS_REGEX.find(line)?.let { symbols.add(it.groupValues[1]) }
                    TYPE_OR_NS_REGEX.findAll(line).forEach { m ->
                        val name = m.groupValues[1]
                        symbols.add(name)
                        if (name !in GENERIC_NAMESPACES) {
                            val list = owners.computeIfAbsent(name) { mutableListOf() }
                            if (list.lastOrNull() != file) list.add(file)
                        }
                    }
                    FUNC_DECL_REGEX.find(line)?.let { symbols.add(it.groupValues[1]) }
                    EXTERN_VAR_REGEX.find(line)?.let { symbols.add(it.groupValues[1]) }
                }
            } catch (_: Exception) {
                // Ignore unreadable headers
            }
        }
        return symbols to owners
    }

    private fun isSymbolCoveredByWhitelist(
        symbol: String,
        expandedMacros: Set<String>,
        expandedDeclaredSymbols: Set<String>,
        expandedScopedOwners: Map<String, List<File>>
    ): Boolean {
        if (symbol in expandedMacros) return true
        if ("::" !in symbol) {
            return symbol in expandedDeclaredSymbols
        }
        val parts = symbol.split("::").filter { it.isNotEmpty() }
        if (parts.size < 2) return false
        val member = parts.last()
        val owner = parts[parts.size - 2]
        if (owner in GENERIC_NAMESPACES) return false
        val ownerFiles = expandedScopedOwners[owner] ?: return false
        val memberRegex = Regex("\\b${Regex.escape(member)}\\b")
        return ownerFiles.any { file ->
            try {
                file.isFile && memberRegex.containsMatchIn(file.readText(StandardCharsets.UTF_8))
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun buildCleanedFlags(rawArgs: List<String>, sourceFile: String, workDir: File): List<String> {
        val expandedArgs = mutableListOf<String>()
        for (arg in rawArgs) {
            if (arg.startsWith("@") && arg.length > 1) {
                val rspPath = arg.substring(1).trim('"')
                val rspFile = File(rspPath).let { if (it.isAbsolute) it else File(workDir, rspPath) }
                if (rspFile.isFile) {
                    // Only inline the per-file .rsp; keep nested @Shared.rsp intact for fast caching
                    val lines = rspFile.readLines(StandardCharsets.UTF_8)
                    for (line in lines) {
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            expandedArgs.addAll(tokenizeCommand(trimmed))
                        }
                    }
                    continue
                }
            }
            expandedArgs.add(arg)
        }

        val normSource = normalizeFsPath(sourceFile)
        val result = mutableListOf<String>()
        var i = 0
        while (i < expandedArgs.size) {
            val arg = expandedArgs[i]
            val lower = arg.lowercase()

            // Skip flags that take a separate value argument
            if (lower == "-o" || lower == "/clang:-o" || lower == "-mf" || lower == "/clang:-mf") {
                i += 2
                continue
            }

            // Skip single-token output / depfile / compile-only flags
            if (lower == "-c" || lower == "/c" ||
                lower == "-md" || lower == "-mmd" || lower == "/clang:-md" || lower == "/clang:-mmd" ||
                lower == "/showincludes" ||
                lower.startsWith("/fo") || lower.startsWith("-o") ||
                lower.startsWith("/clang:-mf") || lower.startsWith("-mf")
            ) {
                i++
                continue
            }

            // Keep two-token flags together on the same line (clang-cl rejects `-Xclang` split across lines)
            if (lower in TWO_TOKEN_FLAGS) {
                if (i + 1 < expandedArgs.size) {
                    result.add("${formatRspArg(arg)} ${formatRspArg(expandedArgs[i + 1])}")
                    i += 2
                } else {
                    i++
                }
                continue
            }

            // Skip the original source file itself
            val unquoted = arg.trim('"')
            if (!arg.startsWith("-") && !arg.startsWith("/") && !arg.startsWith("@")) {
                val normArg = normalizeFsPath(unquoted)
                val ext = File(unquoted).extension.lowercase()
                if (normArg == normSource || ext in SOURCE_EXTENSIONS) {
                    i++
                    continue
                }
            }

            result.add(formatRspArg(arg))
            i++
        }
        return result
    }

    private fun formatRspArg(arg: String): String {
        if (arg.startsWith("@")) {
            val inner = arg.substring(1).trim('"')
            return if (inner.contains(' ')) "@\"$inner\"" else "@$inner"
        }
        if (arg.startsWith("/FI", ignoreCase = true) && arg.length > 3) {
            val inner = arg.substring(3).trim('"')
            return "/FI\"$inner\""
        }
        return if (arg.contains(' ') && !(arg.startsWith("\"") && arg.endsWith("\""))) {
            "\"$arg\""
        } else {
            arg
        }
    }

    private fun extractSuggestedHeaders(issue: IwyuIssue): List<String> {
        val headers = mutableListOf<String>()
        for (rep in issue.replacements) {
            for (line in rep.replacementText.lineSequence()) {
                val m = INCLUDE_DIRECTIVE_REGEX.find(line)
                if (m != null) {
                    headers.add(normalizeHeaderPath(m.groupValues[1]))
                }
            }
        }
        return headers
    }

    private data class CompileContext(
        val forceIncluded: Set<String>,
        val includeDirs: List<File>
    )

    private fun extractCompileContext(entry: CompileEntry): CompileContext {
        val workDir = File(entry.directory)
        val tokens = tokenizeCommand(entry.command).drop(1)
        val allArgs = mutableListOf<String>()
        expandRspRecursive(tokens, workDir, allArgs, HashSet(), depth = 0)

        val forceIncluded = HashSet<String>()
        val includeDirs = LinkedHashSet<File>()
        var i = 0
        while (i < allArgs.size) {
            val arg = allArgs[i]
            val fiPath: String? = when {
                arg.equals("/FI", ignoreCase = true) || arg == "-include" -> {
                    i++
                    allArgs.getOrNull(i)
                }
                arg.startsWith("/FI", ignoreCase = true) && arg.length > 3 -> arg.substring(3)
                arg.startsWith("-include=") -> arg.substring("-include=".length)
                else -> null
            }
            if (!fiPath.isNullOrBlank()) {
                val cleaned = fiPath.trim('"')
                forceIncluded.add(normalizeHeaderPath(cleaned))
                val resolved = File(cleaned).let { if (it.isAbsolute) it else File(workDir, cleaned) }
                forceIncluded.add(normalizeFsPath(resolved.absolutePath))
                i++
                continue
            }

            val incPath: String? = when {
                arg == "-I" || arg.equals("/I", ignoreCase = true) || arg == "-isystem" || arg == "-imsvc" || arg.equals("/imsvc", ignoreCase = true) -> {
                    i++
                    allArgs.getOrNull(i)
                }
                (arg.startsWith("-I") || arg.startsWith("/I", ignoreCase = true)) && arg.length > 2 -> arg.substring(2)
                arg.startsWith("-isystem") && arg.length > 8 -> arg.substring(8)
                arg.startsWith("-imsvc") && arg.length > 6 -> arg.substring(6)
                arg.startsWith("/imsvc", ignoreCase = true) && arg.length > 6 -> arg.substring(6)
                else -> null
            }
            if (!incPath.isNullOrBlank()) {
                val cleaned = incPath.trim('"')
                val resolved = File(cleaned).let { if (it.isAbsolute) it else File(workDir, cleaned) }
                if (resolved.isDirectory) {
                    includeDirs.add(resolved)
                }
            }
            i++
        }
        return CompileContext(forceIncluded, includeDirs.toList())
    }

    private fun findTransitiveWhitelistMatches(
        targetFile: File,
        initialIncludes: Set<String>,
        candidateWhitelists: List<String>,
        includeDirs: List<File>,
        maxDepth: Int = 4,
        maxVisitedFiles: Int = 120
    ): List<String> {
        val remaining = candidateWhitelists.toMutableList()
        val matched = mutableListOf<String>()
        val visited = HashSet<String>()
        val queue = ArrayDeque<Pair<File, Int>>()

        val startDirs = listOfNotNull(targetFile.parentFile)
        for (inc in initialIncludes) {
            val resolved = resolveHeaderFile(inc, startDirs, includeDirs) ?: continue
            val key = normalizeFsPath(resolved.absolutePath)
            if (visited.add(key)) {
                queue.addLast(resolved to 1)
            }
        }

        while (queue.isNotEmpty() && remaining.isNotEmpty() && visited.size <= maxVisitedFiles) {
            val (file, depth) = queue.removeFirst()
            val includes = readDirectIncludes(file)
            for (inc in includes) {
                val hit = remaining.filter { wl -> headerMatches(inc, wl) }
                if (hit.isNotEmpty()) {
                    matched.addAll(hit)
                    remaining.removeAll(hit.toSet())
                    if (remaining.isEmpty()) break
                }
                if (depth < maxDepth && visited.size < maxVisitedFiles) {
                    val nextFile = resolveHeaderFile(inc, listOfNotNull(file.parentFile), includeDirs) ?: continue
                    val key = normalizeFsPath(nextFile.absolutePath)
                    if (visited.add(key)) {
                        queue.addLast(nextFile to (depth + 1))
                    }
                }
            }
        }
        return matched
    }

    private fun resolveHeaderFile(includePath: String, localDirs: List<File>, includeDirs: List<File>): File? {
        for (dir in localDirs) {
            val candidate = File(dir, includePath)
            if (candidate.isFile) return candidate
        }
        for (dir in includeDirs) {
            val candidate = File(dir, includePath)
            if (candidate.isFile) return candidate
        }
        return null
    }

    private fun expandRspRecursive(
        args: List<String>,
        workDir: File,
        out: MutableList<String>,
        visited: MutableSet<String>,
        depth: Int
    ) {
        if (depth > 4) return
        for (arg in args) {
            if (arg.startsWith("@") && arg.length > 1) {
                val rspPath = arg.substring(1).trim('"')
                val rspFile = File(rspPath).let { if (it.isAbsolute) it else File(workDir, rspPath) }
                val normRsp = normalizeFsPath(rspFile.absolutePath)
                if (rspFile.isFile && visited.add(normRsp)) {
                    val nested = mutableListOf<String>()
                    try {
                        rspFile.forEachLine(StandardCharsets.UTF_8) { line ->
                            val trimmed = line.trim()
                            if (trimmed.isNotEmpty()) {
                                nested.addAll(tokenizeCommand(trimmed))
                            }
                        }
                    } catch (_: Exception) {
                    }
                    expandRspRecursive(nested, workDir, out, visited, depth + 1)
                    continue
                }
            }
            out.add(arg)
        }
    }

    private fun isForceIncludedHeader(suggestedHeader: String, forceIncludedSet: Set<String>): Boolean {
        val norm = normalizeHeaderPath(suggestedHeader)
        if (norm in forceIncludedSet) return true
        if (forceIncludedSet.any { it.endsWith("/$norm") || norm.endsWith("/$it") }) return true
        // UBT generated Definitions.h / SharedDefinitions.*.h under Intermediate/Build should never be #included manually
        if (norm.contains("/intermediate/build/")) {
            val fileName = norm.substringAfterLast('/')
            if (fileName == "definitions.h" ||
                fileName.startsWith("definitions.") && fileName.endsWith(".h") ||
                fileName.startsWith("shareddefinitions.") && fileName.endsWith(".h")
            ) {
                return true
            }
        }
        return false
    }

    private fun isCoveredByExpanded(suggestedHeader: String, expandedSet: Set<String>): Boolean {
        val norm = normalizeHeaderPath(suggestedHeader)
        if (norm in expandedSet) return true
        val suffix = "/$norm"
        return expandedSet.any { it.endsWith(suffix) }
    }

    private fun headerMatches(includePath: String, whitelistPattern: String): Boolean {
        val normInc = normalizeHeaderPath(includePath)
        val normWl = normalizeHeaderPath(whitelistPattern)
        return normInc == normWl || normInc.endsWith("/$normWl")
    }

    private fun findCompileEntry(compileDbFile: File, targetFile: File): CompileEntry? {
        if (!compileDbFile.isFile) return null
        val targetNorm = normalizeFsPath(targetFile.absolutePath)
        val targetDirNorm = normalizeFsPath(targetFile.parentFile?.absolutePath ?: "")
        val targetStemLower = targetFile.nameWithoutExtension.lowercase()

        var sameStemCandidate: CompileEntry? = null
        var sameDirCandidate: CompileEntry? = null
        var firstCandidate: CompileEntry? = null

        var curFile: String? = null
        var curDir: String? = null
        var curCmd: String? = null

        compileDbFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line!!.trim()
                if (trimmed.startsWith("{")) {
                    curFile = null
                    curDir = null
                    curCmd = null
                    continue
                }
                when {
                    trimmed.startsWith("\"file\"") -> curFile = extractJsonStringValue(trimmed)
                    trimmed.startsWith("\"directory\"") -> curDir = extractJsonStringValue(trimmed)
                    trimmed.startsWith("\"command\"") -> curCmd = extractJsonStringValue(trimmed)
                }
                if (trimmed.startsWith("}")) {
                    val f = curFile
                    val d = curDir
                    val c = curCmd
                    if (!f.isNullOrEmpty() && !d.isNullOrEmpty() && !c.isNullOrEmpty()) {
                        val entry = CompileEntry(f, d, c)
                        val entryNorm = normalizeFsPath(f)
                        if (entryNorm == targetNorm) {
                            return entry
                        }
                        if (sameStemCandidate == null) {
                            val entryFile = File(f)
                            if (entryFile.nameWithoutExtension.lowercase() == targetStemLower) {
                                sameStemCandidate = entry
                            }
                        }
                        if (sameDirCandidate == null && targetDirNorm.isNotEmpty()) {
                            val entryDir = normalizeFsPath(File(f).parentFile?.absolutePath ?: "")
                            if (entryDir == targetDirNorm) {
                                sameDirCandidate = entry
                            }
                        }
                        if (firstCandidate == null) {
                            firstCandidate = entry
                        }
                    }
                }
            }
        }
        return sameStemCandidate ?: sameDirCandidate ?: firstCandidate
    }

    private fun extractJsonStringValue(line: String): String? {
        val colonIdx = line.indexOf(':')
        if (colonIdx < 0) return null
        val firstQuote = line.indexOf('"', colonIdx + 1)
        if (firstQuote < 0) return null
        val sb = StringBuilder()
        var i = firstQuote + 1
        while (i < line.length) {
            val c = line[i]
            if (c == '\\' && i + 1 < line.length) {
                when (val next = line[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(next)
                }
                i += 2
            } else if (c == '"') {
                return sb.toString()
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun tokenizeCommand(command: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                c == '"' -> inQuotes = !inQuotes
                c.isWhitespace() && !inQuotes -> {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.setLength(0)
                    }
                }
                else -> current.append(c)
            }
            i++
        }
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
        }
        return tokens
    }

    private fun normalizeHeaderPath(path: String): String {
        return path.trim().replace('\\', '/').replace(Regex("/+"), "/").lowercase()
    }

    private fun normalizeFsPath(path: String): String {
        val cleaned = try {
            File(path).canonicalPath
        } catch (_: Exception) {
            path
        }
        return cleaned.replace('\\', '/').replace(Regex("/+"), "/").lowercase()
    }
}
