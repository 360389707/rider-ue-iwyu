package com.local.rider.ueiwyu

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.XmlSerializerUtil

@Service(Service.Level.PROJECT)
@State(
    name = "UECompileCommandsSettings",
    storages = [Storage("ueCompileCommands.xml")]
)
class CompileCommandsSettings : PersistentStateComponent<CompileCommandsSettings.State> {

    data class State(
        var engineRoot: String = "",
        var uprojectPath: String = "",
        var followRiderConfiguration: Boolean = true,
        var targetName: String = "",
        var platform: String = "Win64",
        var configuration: String = "Development",
        var outputDir: String = "",
        var outputFilename: String = "compile_commands.json",
        var includeRules: String = "",
        var excludeRules: String = "",
        var compiler: String = "Clang",
        var noExecCodeGenActions: Boolean = false,
        var extraArguments: String = "",
        var clangTidyPath: String = "",
        var clangTidyChecks: String = "-*,misc-include-cleaner",
        var clangTidyExtraArguments: String = "",
        var whitelistAggregateHeaders: String = "CoreMinimal.h"
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        XmlSerializerUtil.copyBean(state, myState)
    }

    companion object {
        fun getInstance(project: Project): CompileCommandsSettings =
            project.getService(CompileCommandsSettings::class.java)
    }
}
