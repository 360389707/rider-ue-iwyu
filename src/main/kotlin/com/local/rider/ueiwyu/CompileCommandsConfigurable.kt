package com.local.rider.ueiwyu

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.not
import com.intellij.ui.layout.selected
import java.io.File

class CompileCommandsConfigurable(private val project: Project) : BoundConfigurable("UE5(IWYU)") {

    override fun createPanel(): DialogPanel {
        val state = CompileCommandsSettings.getInstance(project).state

        return panel {
            group("路径设置（留空则自动从当前工程推导）") {
                row("Engine 根目录:") {
                    textField()
                        .bindText(state::engineRoot)
                        .align(AlignX.FILL)
                        .comment("包含 Engine/Binaries/DotNET/UnrealBuildTool/UnrealBuildTool.exe 的目录，例如 D:/trunk")
                }
                row(".uproject 路径:") {
                    textField()
                        .bindText(state::uprojectPath)
                        .align(AlignX.FILL)
                        .comment("例如 D:/trunk/NeonGame/Neon.uproject")
                }
                row("输出目录 (-OutputDir):") {
                    textField()
                        .bindText(state::outputDir)
                        .align(AlignX.FILL)
                        .comment("留空则默认输出到 .uproject 所在目录")
                }
                row("输出文件名 (-OutputFilename):") {
                    textField()
                        .bindText(state::outputFilename)
                        .align(AlignX.FILL)
                }
            }

            group("构建目标与过滤规则") {
                val activeRider = UeProjectResolver.getActiveRiderBuildConfig(project)
                val baseDir = project.basePath?.let { File(it) }
                val uprojectFile = state.uprojectPath.trim().takeIf { it.isNotEmpty() }?.let { File(it) }
                    ?: baseDir?.let { UeProjectResolver.findUProject(it) }
                val activePreview = if (activeRider != null) {
                    val resolvedTarget = uprojectFile?.let {
                        UeProjectResolver.findTargetForType(it, activeRider.targetType)
                    } ?: activeRider.targetType.ifEmpty { "Game" }
                    "当前 Rider 工具栏：${activeRider.rawConfiguration} | ${activeRider.rawPlatform} → $resolvedTarget / ${activeRider.platform} / ${activeRider.configuration}"
                } else {
                    "未检测到 Rider 解决方案配置时，将回退使用下方手动填写的值"
                }
                lateinit var followCheckBox: com.intellij.ui.components.JBCheckBox
                row {
                    followCheckBox = checkBox("自动跟随 Rider 顶部工具栏的构建目标和配置")
                        .bindSelected(state::followRiderConfiguration)
                        .comment(activePreview)
                        .component
                }
                row("Target 名称:") {
                    textField()
                        .bindText(state::targetName)
                        .align(AlignX.FILL)
                        .enabledIf(followCheckBox.selected.not())
                        .comment("手动覆盖模式使用；留空则自动查找 Source/*Editor.Target.cs，例如 NeonEditor")
                }
                row("Platform:") {
                    textField()
                        .bindText(state::platform)
                        .enabledIf(followCheckBox.selected.not())
                }
                row("Configuration:") {
                    textField()
                        .bindText(state::configuration)
                        .enabledIf(followCheckBox.selected.not())
                }
                row("Compiler (-Compiler=):") {
                    textField()
                        .bindText(state::compiler)
                }
                row("Include 规则 (-Include=):") {
                    textField()
                        .bindText(state::includeRules)
                        .align(AlignX.FILL)
                        .comment("P4 通配符，多个规则用分号隔开，例如 .../NeonGame/Source/...（留空表示全量）")
                }
                row("Exclude 规则 (-Exclude=):") {
                    textField()
                        .bindText(state::excludeRules)
                        .align(AlignX.FILL)
                        .comment("例如 .../Tests/...")
                }
                row {
                    checkBox("跳过代码生成 (-NoExecCodeGenActions)")
                        .bindSelected(state::noExecCodeGenActions)
                        .comment("已生成过 .generated.h 时勾选可加快速度")
                }
                row("额外参数:") {
                    textField()
                        .bindText(state::extraArguments)
                        .align(AlignX.FILL)
                        .comment("附加到 UBT 命令末尾的额外参数，空格分隔")
                }
            }

            group("clang-tidy (IWYU) 设置") {
                row("clang-tidy 路径:") {
                    textField()
                        .bindText(state::clangTidyPath)
                        .align(AlignX.FILL)
                        .comment("留空默认优先使用与 compile_commands.json 编译器同目录的 clang-tidy（避免 LLVM 版本不匹配导致误删头文件），找不到时回退到 Rider 自带路径")
                }
                row("Checks (-checks=):") {
                    textField()
                        .bindText(state::clangTidyChecks)
                        .align(AlignX.FILL)
                        .comment("默认 -*,misc-include-cleaner，可按需增删检查项")
                }
                row("额外参数:") {
                    textField()
                        .bindText(state::clangTidyExtraArguments)
                        .align(AlignX.FILL)
                        .comment("例如 --header-filter=...，空格分隔。请在结果面板应用修复，禁用 --fix 类参数。")
                }
                row("白名单聚合头:") {
                    textField()
                        .bindText(state::whitelistAggregateHeaders)
                        .align(AlignX.FILL)
                        .comment("分号分隔，默认 CoreMinimal.h。文件或同名 .h 包含这些头时，调用 clang 预处理器展开其传递包含树并缓存，过滤内部子头文件的「建议直接包含」提示（留空禁用）")
                }
            }
        }
    }
}
