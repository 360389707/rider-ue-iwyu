package com.local.rider.ueiwyu

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class RunClangTidyAction : AnAction() {

    companion object {
        private val LOG = Logger.getInstance(RunClangTidyAction::class.java)
        private val isRunning = AtomicBoolean(false)
        private val DIR_SCAN_EXTENSIONS = setOf("cpp", "cc", "cxx", "c")
        private val HEADER_EXTENSIONS = setOf("h", "hpp", "inl")
        private val SINGLE_FILE_EXTENSIONS = DIR_SCAN_EXTENSIONS + HEADER_EXTENSIONS
        private val IGNORED_DIRS = setOf("Intermediate", "Binaries", "Saved", ".git", ".vs", ".idea")
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val targets = getSelectedVirtualFiles(e)
        val hasValidTarget = targets.any { vf ->
            vf.isDirectory || vf.extension?.lowercase() in SINGLE_FILE_EXTENSIONS
        }
        e.presentation.isEnabled = project != null && hasValidTarget && !isRunning.get()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (!isRunning.compareAndSet(false, true)) {
            UeProjectResolver.notify(project, "clang-tidy 正在运行中，请稍候。", NotificationType.INFORMATION)
            return
        }

        val state = CompileCommandsSettings.getInstance(project).state

        val targetFiles = collectTargetFiles(getSelectedVirtualFiles(e))
        if (targetFiles.isEmpty()) {
            isRunning.set(false)
            UeProjectResolver.notify(project, "未选中可分析的 C/C++ 文件。", NotificationType.WARNING)
            return
        }

        val checks = state.clangTidyChecks.trim()
        val extraArgs = state.clangTidyExtraArguments.trim()
            .takeIf { it.isNotEmpty() }?.split(Regex("\\s+")) ?: emptyList()
        val hasCustomExportFixes = extraArgs.any { it.startsWith("--export-fixes") || it == "-export-fixes" }
        if (extraArgs.any { it.trimStart('-').substringBefore('=').startsWith("fix") }) {
            isRunning.set(false)
            UeProjectResolver.notify(project, "请移除 clang-tidy 的 --fix 类参数，避免绕过删除验证。", NotificationType.ERROR)
            return
        }
        val whitelistHeaders = WhitelistHeaderExpander.parseWhitelistSetting(state.whitelistAggregateHeaders)

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "UE5(IWYU): Running clang-tidy",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                var succeeded = 0
                var failed = 0
                var totalWhitelistFiltered = 0
                val allIssues = mutableListOf<IwyuIssue>()
                val rawLog = StringBuilder()
                val tempDir = Files.createTempDirectory("ue5-iwyu-fixes-").toFile()

                try {
                    rawLog.appendLine("检查前正在调用 UBT 重新生成编译数据库...")
                    val result = GenerateCompileCommandsAction.generateSynchronously(project, indicator) {
                        rawLog.appendLine(it)
                    }
                    val database = when (result) {
                        is GenerateCompileCommandsAction.GenerateResult.Success -> result
                        is GenerateCompileCommandsAction.GenerateResult.Error -> {
                            UeProjectResolver.notify(project, "生成编译数据库失败：${result.message}", NotificationType.ERROR)
                            return
                        }
                    }
                    val compileDbFile = database.outputFile
                    val compileDbDir = database.outputDir
                    rawLog.appendLine("编译数据库生成完成：${compileDbFile.absolutePath}")
                    rawLog.appendLine()
                    val clangTidyExe = when (val res = UeProjectResolver.resolveClangTidyExecutable(state, compileDbFile)) {
                        is UeProjectResolver.ResolveResult.Success -> res.value
                        is UeProjectResolver.ResolveResult.Error -> {
                            UeProjectResolver.notify(project, res.message, NotificationType.ERROR)
                            return
                        }
                    }

                    rawLog.appendLine("clang-tidy: ${clangTidyExe.absolutePath}")
                    rawLog.appendLine("compile_commands dir: ${compileDbDir.absolutePath}")
                    if (checks.isNotEmpty()) {
                        rawLog.appendLine("checks: $checks")
                    }
                    rawLog.appendLine()

                    for ((index, file) in targetFiles.withIndex()) {
                        if (indicator.isCanceled) {
                            throw ProcessCanceledException()
                        }

                        indicator.isIndeterminate = false
                        indicator.fraction = index.toDouble() / targetFiles.size
                        indicator.text = "Running clang-tidy (${index + 1}/${targetFiles.size})"
                        indicator.text2 = file.name

                        val fixesFile = File(tempDir, "fixes_$index.yaml")
                        val args = mutableListOf(
                            clangTidyExe.absolutePath,
                            "-p", compileDbDir.absolutePath
                        )
                        if (checks.isNotEmpty()) {
                            args.add("-checks=$checks")
                        }
                        if (!hasCustomExportFixes) {
                            args.add("--export-fixes=${fixesFile.absolutePath}")
                        }
                        // clang-tidy treats a directly inspected header as the main file.
                        val fileArgs = if (file.extension.lowercase() in HEADER_EXTENSIONS) {
                            extraArgs + "--extra-arg=-Wno-pragma-once-outside-header"
                        } else extraArgs
                        args.addAll(fileArgs)
                        args.add(file.absolutePath)

                        val cmd = GeneralCommandLine(args)
                            .withWorkDirectory(compileDbDir)
                            .withCharset(StandardCharsets.UTF_8)

                        LOG.info("Running clang-tidy: ${cmd.commandLineString}")
                        rawLog.appendLine(">>> [${index + 1}/${targetFiles.size}] ${file.absolutePath}")

                        val stdoutBuffer = StringBuilder()
                        val handler = OSProcessHandler(cmd)
                        handler.addProcessListener(object : ProcessListener {
                            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                                rawLog.append(event.text)
                                stdoutBuffer.append(event.text)
                            }
                        })

                        handler.startNotify()
                        while (!handler.isProcessTerminated) {
                            if (indicator.isCanceled) {
                                handler.destroyProcess()
                                UeProjectResolver.notify(project, "已取消 clang-tidy 分析。", NotificationType.WARNING)
                                throw ProcessCanceledException()
                            }
                            handler.waitFor(200)
                        }

                        val exitCode = handler.exitCode ?: -1
                        if (exitCode == 0) {
                            succeeded++
                        } else {
                            failed++
                            rawLog.appendLine("[exit code: $exitCode]")
                        }

                        val stdoutText = stdoutBuffer.toString()
                        val hasCompileErrors = exitCode != 0 || stdoutText.contains("[clang-diagnostic-error]") ||
                            stdoutText.contains("too many errors emitted")

                        val parsedFromYaml = if (!hasCustomExportFixes && fixesFile.isFile && fixesFile.length() > 0L) {
                            ClangTidyOutputParser.parseExportFixesYaml(fixesFile, compileDbDir)
                        } else {
                            emptyList()
                        }

                        val rawFileIssues = if (parsedFromYaml.isNotEmpty()) {
                            parsedFromYaml
                        } else {
                            ClangTidyOutputParser.parseStdoutFallback(stdoutText.lines())
                        }

                        val fileIssues = if (hasCompileErrors || rawFileIssues.any { it.kind == IwyuIssueKind.COMPILE_ERROR }) {
                            val droppedUnused = rawFileIssues.count { it.kind == IwyuIssueKind.UNUSED_INCLUDE }
                            if (droppedUnused > 0) {
                                rawLog.appendLine(
                                    "[Safety] 检测到 clang-tidy 编译错误（AST 不完整），已自动拦截 $droppedUnused 条「多余头文件」删除建议以防误删。请检查 Raw Log 中的错误详情。"
                                )
                            }
                            rawFileIssues.filter { it.kind != IwyuIssueKind.UNUSED_INCLUDE }
                        } else {
                            validateRemovals(file, rawFileIssues, clangTidyExe, compileDbDir, fileArgs, tempDir, indicator, rawLog)
                        }

                        val filtered = WhitelistHeaderExpander.filterMissingIncludes(
                            targetFile = file,
                            issues = fileIssues,
                            compileDbFile = compileDbFile,
                            whitelistHeaders = whitelistHeaders,
                            indicator = indicator,
                            onLog = { rawLog.appendLine(it) }
                        )
                        totalWhitelistFiltered += filtered.filteredCount
                        allIssues.addAll(filtered.keptIssues)
                    }

                    indicator.fraction = 1.0
                    val dedupedIssues = ClangTidyOutputParser.deduplicate(allIssues)
                    val report = IwyuRunReport(
                        issues = dedupedIssues,
                        analyzedFileCount = targetFiles.size,
                        failedFileCount = failed,
                        rawLog = rawLog.toString()
                    )

                    IwyuHighlighterService.getInstance(project).updateReport(report)

                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            ToolWindowManager.getInstance(project).getToolWindow("UE5(IWYU)")?.show()
                        }
                    }

                    val fixableCount = dedupedIssues.count { it.hasFix }
                    val filteredNote = if (totalWhitelistFiltered > 0) "，已过滤 $totalWhitelistFiltered" else ""
                    val failureNote = if (failed > 0) "；$failed 个文件分析异常，详见原始日志" else ""
                    val summary = "分析完成（${targetFiles.size} 个文件）：${report.countsText}，可自动修复 $fixableCount$filteredNote$failureNote。"
                    UeProjectResolver.notify(
                        project,
                        summary,
                        when {
                            IwyuIssueKind.COMPILE_ERROR in report.byKind -> NotificationType.ERROR
                            failed > 0 -> NotificationType.WARNING
                            else -> NotificationType.INFORMATION
                        }
                    )
                } catch (pce: ProcessCanceledException) {
                    throw pce
                } catch (ex: Exception) {
                    LOG.error("Failed to run clang-tidy", ex)
                    UeProjectResolver.notify(project, "启动 clang-tidy 失败：${ex.message}", NotificationType.ERROR)
                } finally {
                    tempDir.deleteRecursively()
                    isRunning.set(false)
                }
            }
        })
    }

    // Reparse with the original path and compile flags so quoted includes still resolve.
    private fun validateRemovals(
        file: File, issues: List<IwyuIssue>, tidy: File, db: File, extraArgs: List<String>,
        temp: File, indicator: ProgressIndicator, log: StringBuilder
    ): List<IwyuIssue> {
        val removals = issues.filter { it.kind == IwyuIssueKind.UNUSED_INCLUDE && it.hasFix }
        if (removals.isEmpty()) return issues
        val edits = removals.flatMap { it.replacements }
        indicator.text2 = "验证删除头文件：${file.name}"
        try {
            require(edits.all { File(it.filePath).canonicalFile == file.canonicalFile && it.length > 0 && it.replacementText.isEmpty() })
            val patched = checkNotNull(IwyuFixApplier.computePatchedContent(file.path, edits))
            val copy = File(temp, "candidate.cpp")
            copy.writeText(patched.second)
            val overlay = File(temp, "candidate.json")
            overlay.writeText("""{"version":0,"use-external-names":false,"roots":[{"type":"file","name":"${file.absoluteFile.invariantSeparatorsPath}","external-contents":"${copy.invariantSeparatorsPath}"}]}""")
            val cmd = GeneralCommandLine(tidy.path, "-p", db.path, "-checks=-*,misc-include-cleaner",
                "--vfsoverlay=${overlay.path}").withParameters(extraArgs).withParameters(file.absolutePath)
                .withWorkDirectory(db).withCharset(StandardCharsets.UTF_8)
            val output = CapturingProcessHandler(cmd).runProcessWithProgressIndicator(indicator)
            indicator.checkCanceled()
            if (output.exitCode == 0 && !output.isCancelled && !output.isTimeout) {
                log.appendLine("[Safety] ${file.name}：${removals.size} 条删除建议合并验证通过。")
                return issues
            }
            log.appendLine("[Safety] 删除验证失败：${output.stderr}")
            output.stdout.lineSequence().filter { ": error:" in it || ": note:" in it }.take(6).forEach { log.appendLine(it) }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            log.appendLine("[Safety] 无法验证删除：${e.message}")
        }
        log.appendLine("[Safety] 已拦截 ${file.name} 的 ${removals.size} 条删除建议。")
        return issues - removals.toSet()
    }

    private fun getSelectedVirtualFiles(e: AnActionEvent): List<VirtualFile> {
        val multi = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        if (!multi.isNullOrEmpty()) return multi.toList()
        val single = e.getData(CommonDataKeys.VIRTUAL_FILE)
        return if (single != null) listOf(single) else emptyList()
    }

    private fun collectTargetFiles(selected: List<VirtualFile>): List<File> {
        val result = LinkedHashSet<File>()
        for (vf in selected) {
            val ioFile = File(vf.path)
            if (ioFile.isFile) {
                if (ioFile.extension.lowercase() in SINGLE_FILE_EXTENSIONS) {
                    result.add(ioFile)
                }
            } else if (ioFile.isDirectory) {
                scanDir(ioFile, result)
            }
        }
        return result.toList()
    }

    private fun scanDir(dir: File, out: MutableSet<File>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                if (child.name !in IGNORED_DIRS && !child.name.startsWith(".")) {
                    scanDir(child, out)
                }
            } else if (child.isFile && child.extension.lowercase() in DIR_SCAN_EXTENSIONS) {
                out.add(child)
            }
        }
    }
}
