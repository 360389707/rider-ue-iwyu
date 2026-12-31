package com.local.rider.ueiwyu

enum class IwyuIssueKind(val displayName: String) {
    COMPILE_ERROR("编译错误"),
    UNUSED_INCLUDE("多余头文件"),
    MISSING_INCLUDE("建议直接包含"),
    OTHER("其他诊断")
}

data class TextReplacement(
    val filePath: String,
    val offset: Int,
    val length: Int,
    val replacementText: String
)

data class IwyuIssue(
    val id: String,
    val filePath: String,
    val line: Int,
    val column: Int,
    val offset: Int,
    val level: String,
    val checkName: String,
    val message: String,
    val kind: IwyuIssueKind,
    val replacements: List<TextReplacement>,
    var applied: Boolean = false
) {
    val hasFix: Boolean
        get() = kind != IwyuIssueKind.COMPILE_ERROR && replacements.isNotEmpty()
}

data class IwyuRunReport(
    val issues: List<IwyuIssue>,
    val analyzedFileCount: Int,
    val failedFileCount: Int,
    val rawLog: String
) {
    val byKind = issues.groupBy { it.kind }
    val countsText = IwyuIssueKind.entries.joinToString("，") { "${it.displayName} ${byKind[it].orEmpty().size}" }
}
