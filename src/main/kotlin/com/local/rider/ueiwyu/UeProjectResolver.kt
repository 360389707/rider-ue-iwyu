package com.local.rider.ueiwyu

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.jetbrains.rider.projectView.SolutionConfigurationManager
import java.io.File

object UeProjectResolver {
    const val UBT_REL_PATH = "Engine/Binaries/DotNET/UnrealBuildTool/UnrealBuildTool.exe"

    sealed class ResolveResult<out T> {
        data class Success<T>(val value: T) : ResolveResult<T>()
        data class Error(val message: String) : ResolveResult<Nothing>()
    }

    fun findUProject(startDir: File): File? {
        startDir.listFiles { f -> f.isFile && f.extension.equals("uproject", ignoreCase = true) }
            ?.firstOrNull()?.let { return it }

        startDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") && f.name != "Engine" }
            ?.forEach { sub ->
                sub.listFiles { f -> f.isFile && f.extension.equals("uproject", ignoreCase = true) }
                    ?.firstOrNull()?.let { return it }
            }

        var cur: File? = startDir.parentFile
        repeat(3) {
            cur?.listFiles { f -> f.isFile && f.extension.equals("uproject", ignoreCase = true) }
                ?.firstOrNull()?.let { return it }
            cur = cur?.parentFile
        }
        return null
    }

    fun findEngineRoot(startDir: File): File? {
        var cur: File? = startDir
        repeat(5) {
            if (cur != null && File(cur, UBT_REL_PATH).isFile) {
                return cur
            }
            cur = cur?.parentFile
        }
        return null
    }

    data class RiderActiveBuildConfig(
        val rawConfiguration: String,
        val rawPlatform: String,
        val configuration: String,
        val targetType: String,
        val platform: String
    )

    fun getActiveRiderBuildConfig(project: Project): RiderActiveBuildConfig? {
        val active = try {
            SolutionConfigurationManager.tryGetInstance(project)?.activeConfigurationAndPlatform
        } catch (_: Throwable) {
            null
        } ?: return null

        val rawConfig = active.configuration.trim()
        val rawPlatform = active.platform.trim()
        if (rawConfig.isEmpty()) return null

        val tokens = rawConfig.split(Regex("[\\s_]+")).filter { it.isNotEmpty() }
        val knownTargetTypes = setOf("Editor", "Game", "Client", "Server", "Program")
        val targetType = if (tokens.size >= 2) {
            knownTargetTypes.firstOrNull { it.equals(tokens.last(), ignoreCase = true) } ?: ""
        } else {
            ""
        }
        val configuration = if (targetType.isNotEmpty()) {
            tokens.dropLast(1).joinToString(" ")
        } else {
            rawConfig
        }
        val platform = rawPlatform.ifEmpty { "Win64" }
        return RiderActiveBuildConfig(
            rawConfiguration = rawConfig,
            rawPlatform = rawPlatform,
            configuration = configuration,
            targetType = targetType,
            platform = platform
        )
    }

    fun findTargetForType(uprojectFile: File, targetType: String): String? {
        val sourceDir = File(uprojectFile.parentFile, "Source")
        if (!sourceDir.isDirectory) return null
        val targets = sourceDir.listFiles { f -> f.isFile && f.name.endsWith(".Target.cs", ignoreCase = true) }
            ?.map { it.name.removeSuffix(".Target.cs") }
            ?: return null
        if (targets.isEmpty()) return null

        val normalized = targetType.trim()
        if (normalized.isEmpty() || normalized.equals("Game", ignoreCase = true)) {
            val projectName = uprojectFile.nameWithoutExtension
            return targets.firstOrNull { it.equals("${projectName}Game", ignoreCase = true) }
                ?: targets.firstOrNull { it.endsWith("Game", ignoreCase = true) }
                ?: targets.firstOrNull { it.equals(projectName, ignoreCase = true) }
                ?: targets.firstOrNull { t ->
                    !t.endsWith("Editor", ignoreCase = true) &&
                        !t.endsWith("Client", ignoreCase = true) &&
                        !t.endsWith("Server", ignoreCase = true)
                }
                ?: targets.firstOrNull()
        }

        return targets.firstOrNull { it.endsWith(normalized, ignoreCase = true) }
            ?: targets.firstOrNull { it.contains(normalized, ignoreCase = true) }
    }

    fun findDefaultEditorTarget(uprojectDir: File): String? {
        val sourceDir = File(uprojectDir, "Source")
        if (!sourceDir.isDirectory) return null
        val targets = sourceDir.listFiles { f -> f.isFile && f.name.endsWith(".Target.cs", ignoreCase = true) }
            ?.map { it.name.removeSuffix(".Target.cs") }
            ?: return null
        return targets.firstOrNull { it.endsWith("Editor", ignoreCase = true) } ?: targets.firstOrNull()
    }

    fun findEngineDotnet(engineRoot: File, ubtExe: File): File? {
        val dotnetBase = File(engineRoot, "Engine/Binaries/ThirdParty/DotNet")
        if (!dotnetBase.isDirectory) return null

        val osName = System.getProperty("os.name", "").lowercase()
        val osArch = System.getProperty("os.arch", "").lowercase()
        val isWindows = osName.contains("win")
        val isMac = osName.contains("mac")
        val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")
        val exeName = if (isWindows) "dotnet.exe" else "dotnet"

        val candidates = mutableListOf<File>()
        fun scan(dir: File, depth: Int) {
            val exe = File(dir, exeName)
            if (exe.isFile) {
                candidates.add(exe)
                return
            }
            if (depth <= 0) return
            dir.listFiles { f -> f.isDirectory }?.forEach { sub ->
                scan(sub, depth - 1)
            }
        }
        scan(dotnetBase, 3)
        if (candidates.isEmpty()) return null

        val requiredVersion = parseRequiredNetCoreVersion(ubtExe)

        data class ScoredCandidate(
            val exe: File,
            val matchesRequired: Boolean,
            val platformScore: Int,
            val bestVersion: List<Int>
        )

        val scored = candidates.mapNotNull { exe ->
            val relPath = exe.parentFile.relativeTo(dotnetBase).path.replace('\\', '/').lowercase()
            val platformScore = when {
                isWindows -> when {
                    relPath.contains("linux") || relPath.contains("mac") -> return@mapNotNull null
                    isArm64 && relPath.contains("win-arm64") -> 3
                    !isArm64 && relPath.contains("win-x64") -> 3
                    relPath.contains("windows") -> 2
                    else -> 1
                }
                isMac -> when {
                    relPath.contains("linux") || relPath.contains("win") -> return@mapNotNull null
                    isArm64 && relPath.contains("mac-arm64") -> 3
                    !isArm64 && relPath.contains("mac-x64") -> 3
                    relPath.contains("mac") -> 2
                    else -> 1
                }
                else -> when {
                    relPath.contains("win") || relPath.contains("mac") -> return@mapNotNull null
                    isArm64 && relPath.contains("linux-arm64") -> 3
                    !isArm64 && relPath.contains("linux-x64") -> 3
                    relPath.contains("linux") -> 2
                    else -> 1
                }
            }

            val installedVersions = listInstalledNetCoreVersions(exe.parentFile)
            val fallbackDirVersion = exe.parentFile.relativeTo(dotnetBase).path
                .split('/', '\\')
                .mapNotNull { parseVersion(it) }
                .maxWithOrNull(::compareVersions)
            val versions = if (installedVersions.isNotEmpty()) installedVersions else listOfNotNull(fallbackDirVersion)
            val bestVersion = versions.maxWithOrNull(::compareVersions) ?: emptyList()

            val matchesRequired = requiredVersion != null && versions.any { ver ->
                ver.firstOrNull() == requiredVersion.firstOrNull() && compareVersions(ver, requiredVersion) >= 0
            }

            ScoredCandidate(exe, matchesRequired, platformScore, bestVersion)
        }

        return scored.sortedWith(
            compareByDescending<ScoredCandidate> { it.matchesRequired }
                .thenByDescending { it.platformScore }
                .thenComparator { a, b -> compareVersions(b.bestVersion, a.bestVersion) }
        ).firstOrNull()?.exe
    }

    private fun parseRequiredNetCoreVersion(ubtExe: File): List<Int>? {
        val configFile = File(ubtExe.parentFile, "UnrealBuildTool.runtimeconfig.json")
        if (!configFile.isFile) return null
        return try {
            val text = configFile.readText(Charsets.UTF_8)
            val forward = Regex(""""name"\s*:\s*"Microsoft\.NETCore\.App"[^{}]*?"version"\s*:\s*"([^"]+)"""", RegexOption.DOT_MATCHES_ALL)
                .find(text)?.groupValues?.get(1)
            val backward = Regex(""""version"\s*:\s*"([^"]+)"[^{}]*?"name"\s*:\s*"Microsoft\.NETCore\.App"""", RegexOption.DOT_MATCHES_ALL)
                .find(text)?.groupValues?.get(1)
            (forward ?: backward)?.let { parseVersion(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun listInstalledNetCoreVersions(dotnetRoot: File): List<List<Int>> {
        val sharedDir = File(dotnetRoot, "shared/Microsoft.NETCore.App")
        if (!sharedDir.isDirectory) return emptyList()
        return sharedDir.listFiles { f -> f.isDirectory }
            ?.mapNotNull { parseVersion(it.name) }
            ?: emptyList()
    }

    private fun parseVersion(raw: String): List<Int>? {
        val core = raw.trim().substringBefore('-').substringBefore('+')
        val parts = core.split('.')
        if (parts.size < 2) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        return nums
    }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun resolveClangTidyExecutable(
        state: CompileCommandsSettings.State,
        compileDbFile: File? = null
    ): ResolveResult<File> {
        val configured = state.clangTidyPath.trim()
        if (configured.isNotEmpty()) {
            val customFile = File(configured)
            return if (customFile.isFile) {
                ResolveResult.Success(customFile)
            } else {
                ResolveResult.Error(
                    "配置的 clang-tidy 路径不存在：${customFile.absolutePath}。请检查 Settings -> Tools -> UE5(IWYU) 中的设置。"
                )
            }
        }

        // Prefer clang-tidy from the same LLVM toolchain as compile_commands.json
        // to avoid resource-dir / intrinsic version mismatches (e.g. Rider LLVM 22 vs VS LLVM 19).
        if (compileDbFile != null && compileDbFile.isFile) {
            findToolchainClangTidy(compileDbFile)?.let { return ResolveResult.Success(it) }
        }

        val riderHome = File(PathManager.getHomePath())
        val candidates = listOf(
            File(riderHome, "lib/ReSharperHost/windows-x64/clang-tidy.exe"),
            File(riderHome, "lib/ReSharperHost/windows-x86/clang-tidy.exe"),
            File(riderHome, "lib/ReSharperHost/macos-arm64/clang-tidy"),
            File(riderHome, "lib/ReSharperHost/macos-x64/clang-tidy"),
            File(riderHome, "lib/ReSharperHost/linux-x64/clang-tidy")
        )
        val found = candidates.firstOrNull { it.isFile }
        return if (found != null) {
            ResolveResult.Success(found)
        } else {
            ResolveResult.Error(
                "未找到可用的 clang-tidy（编译工具链与 Rider 安装目录 ${riderHome.absolutePath} 均未找到），请在 Settings -> Tools -> UE5(IWYU) 中手动指定 clang-tidy 路径。"
            )
        }
    }

    private fun findToolchainClangTidy(compileDbFile: File): File? {
        val isWindows = System.getProperty("os.name", "").lowercase().contains("win")
        val tidyName = if (isWindows) "clang-tidy.exe" else "clang-tidy"
        val commandRegex = Regex(""""command"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        return try {
            compileDbFile.bufferedReader(Charsets.UTF_8).use { reader ->
                var linesRead = 0
                while (linesRead < 200) {
                    val line = reader.readLine() ?: break
                    linesRead++
                    val match = commandRegex.find(line) ?: continue
                    val rawCommand = match.groupValues[1]
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                        .trim()
                    val compilerPath = extractLeadingExecutable(rawCommand) ?: continue
                    val compilerFile = File(compilerPath)
                    val parentDir = compilerFile.parentFile ?: continue
                    val siblingTidy = File(parentDir, tidyName)
                    if (siblingTidy.isFile) {
                        return siblingTidy
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractLeadingExecutable(command: String): String? {
        if (command.isEmpty()) return null
        return if (command.startsWith('"')) {
            val end = command.indexOf('"', 1)
            if (end > 1) command.substring(1, end) else null
        } else {
            command.substringBefore(' ').takeIf { it.isNotEmpty() }
        }
    }

    fun resolveCompileCommandsDir(project: Project, state: CompileCommandsSettings.State): ResolveResult<File> {
        val filename = state.outputFilename.trim().ifEmpty { "compile_commands.json" }
        val baseDir = project.basePath?.let { File(it) }

        val candidates = mutableListOf<File>()
        state.outputDir.trim().takeIf { it.isNotEmpty() }?.let { candidates.add(File(it)) }

        val uprojectFile = state.uprojectPath.trim().takeIf { it.isNotEmpty() }?.let { File(it) }
            ?: baseDir?.let { findUProject(it) }
        uprojectFile?.parentFile?.let { candidates.add(it) }

        val engineRoot = state.engineRoot.trim().takeIf { it.isNotEmpty() }?.let { File(it) }
            ?: uprojectFile?.parentFile?.let { findEngineRoot(it) }
        engineRoot?.let { candidates.add(it) }
        baseDir?.let { candidates.add(it) }

        val existingDir = candidates.distinct().firstOrNull { File(it, filename).isFile }
        return if (existingDir != null) {
            ResolveResult.Success(existingDir)
        } else {
            val expected = candidates.firstOrNull()?.let { File(it, filename).absolutePath } ?: filename
            ResolveResult.Error(
                "未找到编译数据库（$expected）。请先执行 Tools -> IWYU(UE5) -> 生成 compile_commands.json，或在设置中检查输出目录。"
            )
        }
    }

    fun notify(project: Project, content: String, type: NotificationType) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("UECompileCommands")
            .createNotification("UE5(IWYU)", content, type)
            .notify(project)
    }
}
