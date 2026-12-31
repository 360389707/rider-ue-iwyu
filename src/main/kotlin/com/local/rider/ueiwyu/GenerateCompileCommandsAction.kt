package com.local.rider.ueiwyu

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class GenerateCompileCommandsAction : AnAction() {

    sealed class GenerateResult {
        data class Success(val outputDir: File, val outputFile: File) : GenerateResult()
        data class Error(val message: String) : GenerateResult()
    }

    companion object {
        private val LOG = Logger.getInstance(GenerateCompileCommandsAction::class.java)
        private val isRunning = AtomicBoolean(false)

        fun generateSynchronously(
            project: Project,
            indicator: ProgressIndicator,
            onOutputLine: ((String) -> Unit)? = null
        ): GenerateResult {
            if (!isRunning.compareAndSet(false, true)) {
                return GenerateResult.Error("compile_commands.json 正在生成中，请稍候。")
            }
            return try {
                when (val resolved = resolveConfig(project)) {
                    is UeProjectResolver.ResolveResult.Error -> GenerateResult.Error(resolved.message)
                    is UeProjectResolver.ResolveResult.Success -> executeUbt(project, resolved.value, indicator, onOutputLine)
                }
            } finally {
                isRunning.set(false)
            }
        }

        private fun resolveConfig(project: Project): UeProjectResolver.ResolveResult<ResolvedConfig> {
            val state = CompileCommandsSettings.getInstance(project).state
            val baseDir = project.basePath?.let { File(it) }

            val uprojectFile = state.uprojectPath.trim().takeIf { it.isNotEmpty() }?.let { File(it) }
                ?: baseDir?.let { UeProjectResolver.findUProject(it) }

            if (uprojectFile == null || !uprojectFile.isFile) {
                return UeProjectResolver.ResolveResult.Error(
                    "未找到 .uproject 文件，请在 Settings -> Tools -> UE5(IWYU) 中手动指定。"
                )
            }

            val engineRoot = state.engineRoot.trim().takeIf { it.isNotEmpty() }?.let { File(it) }
                ?: UeProjectResolver.findEngineRoot(uprojectFile.parentFile)

            val ubtExe = engineRoot?.let { File(it, UeProjectResolver.UBT_REL_PATH) }
            if (engineRoot == null || ubtExe == null || !ubtExe.isFile) {
                return UeProjectResolver.ResolveResult.Error(
                    "未找到 UnrealBuildTool.exe，请在 Settings -> Tools -> UE5(IWYU) 中指定 Engine 根目录。"
                )
            }

            val riderBuildConfig = if (state.followRiderConfiguration) {
                UeProjectResolver.getActiveRiderBuildConfig(project)
            } else {
                null
            }

            val targetName = when {
                riderBuildConfig != null -> {
                    UeProjectResolver.findTargetForType(uprojectFile, riderBuildConfig.targetType)
                        ?: state.targetName.trim().ifEmpty {
                            UeProjectResolver.findDefaultEditorTarget(uprojectFile.parentFile) ?: ""
                        }
                }
                else -> {
                    state.targetName.trim().ifEmpty {
                        UeProjectResolver.findDefaultEditorTarget(uprojectFile.parentFile) ?: ""
                    }
                }
            }
            if (targetName.isEmpty()) {
                return UeProjectResolver.ResolveResult.Error(
                    "未自动识别到 Target 名称，请在 Settings -> Tools -> UE5(IWYU) 中填写（例如 NeonEditor）。"
                )
            }

            val platform = riderBuildConfig?.platform?.takeIf { it.isNotBlank() }
                ?: state.platform.trim().ifEmpty { "Win64" }
            val configuration = riderBuildConfig?.configuration?.takeIf { it.isNotBlank() }
                ?: state.configuration.trim().ifEmpty { "Development" }

            val outputDir = state.outputDir.trim().takeIf { it.isNotEmpty() }?.let { File(it) }
                ?: uprojectFile.parentFile
            val dotnetExe = UeProjectResolver.findEngineDotnet(engineRoot, ubtExe)

            return UeProjectResolver.ResolveResult.Success(
                ResolvedConfig(
                    engineRoot = engineRoot,
                    ubtExe = ubtExe,
                    dotnetExe = dotnetExe,
                    uprojectFile = uprojectFile,
                    outputDir = outputDir,
                    outputFilename = state.outputFilename.trim().ifEmpty { "compile_commands.json" },
                    targetName = targetName,
                    platform = platform,
                    configuration = configuration,
                    compiler = state.compiler.trim(),
                    includeRules = state.includeRules.trim(),
                    excludeRules = state.excludeRules.trim(),
                    noExecCodeGenActions = state.noExecCodeGenActions,
                    extraArguments = state.extraArguments
                )
            )
        }

        private fun executeUbt(
            project: Project,
            resolved: ResolvedConfig,
            indicator: ProgressIndicator,
            onOutputLine: ((String) -> Unit)? = null
        ): GenerateResult {
            indicator.isIndeterminate = true
            indicator.text = "正在调用 UBT 生成 ${resolved.outputFilename} (${resolved.targetName} ${resolved.platform} ${resolved.configuration})..."
            onOutputLine?.invoke("Target: ${resolved.targetName} | Platform: ${resolved.platform} | Configuration: ${resolved.configuration}")

            val ubtDll = File(resolved.ubtExe.parentFile, "UnrealBuildTool.dll")
            val args = mutableListOf<String>()
            if (resolved.dotnetExe != null && ubtDll.isFile) {
                args.add(resolved.dotnetExe.absolutePath)
                args.add(ubtDll.absolutePath)
                onOutputLine?.invoke("Using engine dotnet: ${resolved.dotnetExe.absolutePath}")
            } else {
                args.add(resolved.ubtExe.absolutePath)
            }
            args.addAll(
                listOf(
                    "-Mode=GenerateClangDatabase",
                    "-Project=${resolved.uprojectFile.absolutePath}",
                    "-OutputDir=${resolved.outputDir.absolutePath}",
                    "-OutputFilename=${resolved.outputFilename}"
                )
            )

            if (resolved.compiler.isNotBlank()) {
                args.add("-Compiler=${resolved.compiler}")
            }
            if (resolved.includeRules.isNotBlank()) {
                args.add("-Include=${resolved.includeRules}")
            }
            if (resolved.excludeRules.isNotBlank()) {
                args.add("-Exclude=${resolved.excludeRules}")
            }
            if (resolved.noExecCodeGenActions) {
                args.add("-NoExecCodeGenActions")
            }

            args.add(resolved.targetName)
            args.add(resolved.platform)
            args.add(resolved.configuration)

            if (resolved.extraArguments.isNotBlank()) {
                args.addAll(resolved.extraArguments.trim().split(Regex("\\s+")))
            }

            val cmd = GeneralCommandLine(args)
                .withWorkDirectory(resolved.engineRoot)
                .withCharset(StandardCharsets.UTF_8)
            if (resolved.dotnetExe != null) {
                val dotnetRoot = resolved.dotnetExe.parentFile.absolutePath
                cmd.withEnvironment("DOTNET_ROOT", dotnetRoot)
                cmd.withEnvironment("DOTNET_MULTILEVEL_LOOKUP", "0")
                cmd.withEnvironment("DOTNET_CLI_TELEMETRY_OPTOUT", "1")
            }

            LOG.info("Running UBT: ${cmd.commandLineString}")

            val lastLines = ArrayDeque<String>(20)
            val handler = OSProcessHandler(cmd)
            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    val line = event.text.trim()
                    if (line.isNotEmpty()) {
                        indicator.text2 = line
                        if (lastLines.size >= 20) lastLines.removeFirst()
                        lastLines.addLast(line)
                        onOutputLine?.invoke(line)
                    }
                }
            })

            return try {
                handler.startNotify()
                while (!handler.isProcessTerminated) {
                    if (indicator.isCanceled) {
                        handler.destroyProcess()
                        UeProjectResolver.notify(project, "已取消生成 ${resolved.outputFilename}。", NotificationType.WARNING)
                        throw ProcessCanceledException()
                    }
                    handler.waitFor(200)
                }

                val exitCode = handler.exitCode ?: -1
                if (exitCode == 0) {
                    val outFile = File(resolved.outputDir, resolved.outputFilename)
                    if (outFile.isFile) {
                        GenerateResult.Success(resolved.outputDir, outFile)
                    } else {
                        GenerateResult.Error("UBT 执行完成，但未找到生成的编译数据库：${outFile.absolutePath}")
                    }
                } else {
                    val tail = lastLines.takeLast(5).joinToString("\n")
                    LOG.warn("UBT failed (exit=$exitCode):\n$tail")
                    GenerateResult.Error("UBT 执行失败（退出码 $exitCode）：\n$tail")
                }
            } catch (pce: ProcessCanceledException) {
                throw pce
            } catch (ex: Exception) {
                LOG.error("Failed to run UBT", ex)
                GenerateResult.Error("启动 UBT 失败：${ex.message}")
            }
        }
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && !isRunning.get()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (!isRunning.compareAndSet(false, true)) {
            notify(project, "compile_commands.json 正在生成中，请稍候。", NotificationType.INFORMATION)
            return
        }

        val resolved = when (val res = resolveConfig(project)) {
            is UeProjectResolver.ResolveResult.Success -> res.value
            is UeProjectResolver.ResolveResult.Error -> {
                isRunning.set(false)
                notify(project, res.message, NotificationType.ERROR)
                return
            }
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "Generating ${resolved.outputFilename}",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    when (val res = executeUbt(project, resolved, indicator)) {
                        is GenerateResult.Success -> {
                            notify(project, "生成完成：${res.outputFile.absolutePath}", NotificationType.INFORMATION)
                        }
                        is GenerateResult.Error -> {
                            notify(project, res.message, NotificationType.ERROR)
                        }
                    }
                } finally {
                    isRunning.set(false)
                }
            }
        })
    }

    private data class ResolvedConfig(
        val engineRoot: File,
        val ubtExe: File,
        val dotnetExe: File?,
        val uprojectFile: File,
        val outputDir: File,
        val outputFilename: String,
        val targetName: String,
        val platform: String,
        val configuration: String,
        val compiler: String,
        val includeRules: String,
        val excludeRules: String,
        val noExecCodeGenActions: Boolean,
        val extraArguments: String
    )

    private fun notify(project: Project, content: String, type: NotificationType) {
        UeProjectResolver.notify(project, content, type)
    }
}
