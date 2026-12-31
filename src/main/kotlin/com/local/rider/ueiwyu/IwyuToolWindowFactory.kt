package com.local.rider.ueiwyu

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

class IwyuToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = IwyuResultsPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "结果", false)
        toolWindow.contentManager.addContent(content)
    }
}

class IwyuResultsPanel(private val project: Project) : JPanel(BorderLayout()) {

    private sealed class NodeData {
        data class Group(val kind: IwyuIssueKind, val count: Int) : NodeData()
        data class FileNode(val filePath: String, val issues: List<IwyuIssue>) : NodeData()
        data class IssueNode(val issue: IwyuIssue) : NodeData()
    }

    private fun kindStyle(kind: IwyuIssueKind) = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, when (kind) {
        IwyuIssueKind.COMPILE_ERROR -> JBColor.RED
        IwyuIssueKind.UNUSED_INCLUDE -> JBColor.ORANGE.darker()
        IwyuIssueKind.MISSING_INCLUDE -> JBColor.BLUE
        IwyuIssueKind.OTHER -> JBColor.GRAY
    })

    private val rootNode = DefaultMutableTreeNode("UE5(IWYU)")
    private val treeModel = DefaultTreeModel(rootNode)
    private val tree = Tree(treeModel)
    private val rawLogArea = JBTextArea().apply {
        isEditable = false
        lineWrap = false
    }
    private val summaryLabel = JBLabel("尚未运行 clang-tidy 分析。请选择 Tools -> IWYU(UE5) -> 检查当前文件，或右键文件/目录选择「检查当前文件」。")
    private val filterCombo = JComboBox((listOf("全部") + IwyuIssueKind.entries.map { it.displayName }).toTypedArray())

    private var currentReport: IwyuRunReport? = null

    init {
        setupTree()
        setupLayout()

        val service = IwyuHighlighterService.getInstance(project)
        service.addReportListener { report ->
            updateReport(report)
        }
        service.getLatestReport()?.let { updateReport(it) }
    }

    private fun setupTree() {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION

        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree,
                value: Any?,
                selected: Boolean,
                expanded: Boolean,
                leaf: Boolean,
                row: Int,
                hasFocus: Boolean
            ) {
                val node = value as? DefaultMutableTreeNode ?: return
                when (val data = node.userObject) {
                    is NodeData.Group -> append("${data.kind.displayName} (${data.count})", kindStyle(data.kind))
                    is NodeData.FileNode -> {
                        val file = File(data.filePath)
                        val pendingCount = data.issues.count { !it.applied }

                        append(file.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append("  ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        append("(${file.parent ?: ""})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        append("  [待处理 $pendingCount]", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    }
                    is NodeData.IssueNode -> {
                        val issue = data.issue

                        if (issue.applied) {
                            append("[已应用] ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor.GREEN.darker()))
                        }
                        append("[${issue.kind.displayName}] ", kindStyle(issue.kind))
                        append("L${issue.line}:${issue.column}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        append(
                            issue.message,
                            if (issue.applied) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES
                        )
                        append("  (${issue.checkName})", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        if (issue.hasFix && !issue.applied) {
                            append("  [可修复]", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor.GREEN.darker()))
                        }
                    }
                    else -> append(data?.toString() ?: "")
                }
            }
        }

        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) {
                    navigateToSelected()
                }
            }
        })

        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    navigateToSelected()
                }
            }
        })
    }

    private fun setupLayout() {
        val topBar = JPanel(BorderLayout())

        val actionsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        actionsPanel.add(JBLabel("筛选:"))
        actionsPanel.add(filterCombo)

        val previewBtn = JButton("预览修改").apply {
            toolTipText = "打开 Diff 窗口预览选中文件或条目的自动修复结果"
            addActionListener { previewSelected() }
        }
        val applySelectedBtn = JButton("应用选中修复").apply {
            toolTipText = "应用当前选中条目（或文件）的 clang-tidy 修复建议"
            addActionListener { applySelected() }
        }
        val cleanUnusedBtn = JButton("一键清理多余头文件").apply {
            toolTipText = "批量应用全部「多余头文件」的自动修复建议"
            addActionListener { applyUnusedOnly() }
        }
        val addIncludesBtn = JButton("补充直接包含").apply {
            toolTipText = "单独应用所有可修复的「建议直接包含」条目"
            addActionListener { addDirectIncludes() }
        }
        val clearHighlightsBtn = JButton("清除高亮").apply {
            toolTipText = "移除编辑器中的 IWYU 波浪线高亮"
            addActionListener { IwyuHighlighterService.getInstance(project).clearHighlights() }
        }

        actionsPanel.add(previewBtn)
        actionsPanel.add(applySelectedBtn)
        actionsPanel.add(cleanUnusedBtn)
        actionsPanel.add(addIncludesBtn)
        actionsPanel.add(clearHighlightsBtn)

        filterCombo.addActionListener { rebuildTree() }

        val summaryPanel = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2))
        summaryPanel.add(summaryLabel)

        topBar.add(actionsPanel, BorderLayout.NORTH)
        topBar.add(summaryPanel, BorderLayout.SOUTH)

        val tabs = JBTabbedPane()
        tabs.addTab("问题列表", JBScrollPane(tree))
        tabs.addTab("原始日志", JBScrollPane(rawLogArea))

        add(topBar, BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)
    }

    private fun updateReport(report: IwyuRunReport?) {
        currentReport = report
        rawLogArea.text = report?.rawLog ?: ""
        rawLogArea.caretPosition = 0
        rebuildTree()
    }

    private fun rebuildTree() {
        rootNode.removeAllChildren()
        val report = currentReport
        if (report == null) {
            summaryLabel.text = "尚未运行 clang-tidy 分析。"
            treeModel.reload()
            return
        }

        val allIssues = report.issues
        val fixablePending = allIssues.count { it.hasFix && !it.applied }
        val appliedCount = allIssues.count { it.applied }

        summaryLabel.text = buildString {
            append("已分析 ${report.analyzedFileCount} 个文件")
            if (report.failedFileCount > 0) append("（异常 ${report.failedFileCount}）")
            append(" | ${report.countsText}")
            append(" | 可修复待应用 $fixablePending，已应用 $appliedCount")
        }

        val filter = IwyuIssueKind.entries.getOrNull(filterCombo.selectedIndex - 1)
        val expand = mutableListOf<TreePath>()
        for (kind in IwyuIssueKind.entries) {
            if (filter != null && kind != filter) continue
            val group = report.byKind[kind] ?: continue
            val groupNode = DefaultMutableTreeNode(NodeData.Group(kind, group.size))
            rootNode.add(groupNode)
            for ((filePath, issues) in group.groupBy { it.filePath }) {
                val sortedIssues = issues.sortedWith(compareBy({ it.line }, { it.column }))
                val fileNode = DefaultMutableTreeNode(NodeData.FileNode(filePath, sortedIssues))
                groupNode.add(fileNode)
                for (issue in sortedIssues) {
                    fileNode.add(DefaultMutableTreeNode(NodeData.IssueNode(issue)))
                }
                if (filter != null || kind == IwyuIssueKind.COMPILE_ERROR || kind == IwyuIssueKind.UNUSED_INCLUDE) {
                    expand.add(TreePath(fileNode.path))
                }
            }
        }

        treeModel.reload()
        expand.forEach { tree.expandPath(it) }
    }

    private fun navigateToSelected() {
        val node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
        when (val data = node.userObject) {
            is NodeData.IssueNode -> openFileAt(data.issue.filePath, data.issue.line, data.issue.column)
            is NodeData.FileNode -> openFileAt(data.filePath, 1, 1)
        }
    }

    private fun openFileAt(filePath: String, line: Int, column: Int) {
        WriteIntentReadAction.run {
            val vFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(filePath))
            if (vFile == null) {
                UeProjectResolver.notify(project, "无法打开文件：$filePath", NotificationType.WARNING)
                return@run
            }
            val descriptor = OpenFileDescriptor(project, vFile, (line - 1).coerceAtLeast(0), (column - 1).coerceAtLeast(0))
            descriptor.navigate(true)
        }
    }

    private fun collectSelectedIssues(): List<IwyuIssue> {
        val paths = tree.selectionPaths ?: return emptyList()
        val result = LinkedHashSet<IwyuIssue>()
        for (path in paths) {
            val node = path.lastPathComponent as? DefaultMutableTreeNode ?: continue
            when (val data = node.userObject) {
                is NodeData.IssueNode -> result.add(data.issue)
                is NodeData.FileNode -> result.addAll(data.issues)
            }
        }
        return result.toList()
    }

    private fun previewSelected() {
        val selected = collectSelectedIssues()
        if (selected.isEmpty()) {
            UeProjectResolver.notify(project, "请先在列表中选中一个文件或问题条目。", NotificationType.INFORMATION)
            return
        }
        val targetFile = selected.first().filePath
        val sameFileIssues = selected.filter { it.filePath.equals(targetFile, ignoreCase = true) }
        IwyuFixApplier.previewDiff(project, targetFile, sameFileIssues)
    }

    private fun applySelected() {
        val selected = collectSelectedIssues().filter { it.hasFix && !it.applied }
        if (selected.isEmpty()) {
            UeProjectResolver.notify(project, "选中项中没有待应用的自动修复建议。", NotificationType.INFORMATION)
            return
        }
        runApply(selected, "UE5(IWYU): Apply selected fixes")
    }

    private fun applyUnusedOnly() {
        val issues = currentReport?.issues?.filter {
            it.kind == IwyuIssueKind.UNUSED_INCLUDE && it.hasFix && !it.applied
        }.orEmpty()
        if (issues.isEmpty()) {
            UeProjectResolver.notify(project, "当前没有待清理的多余头文件修复建议。", NotificationType.INFORMATION)
            return
        }
        val fileCount = issues.map { it.filePath.lowercase() }.distinct().size
        val confirm = Messages.showYesNoDialog(
            project,
            "将清理 $fileCount 个文件中的 ${issues.size} 条多余 #include（可在编辑器中 Ctrl+Z 撤销）。是否继续？",
            "UE5(IWYU) 一键清理多余头文件",
            Messages.getQuestionIcon()
        )
        if (confirm != Messages.YES) return
        runApply(issues, "UE5(IWYU): Clean unused includes")
    }

    private fun addDirectIncludes() {
        val issues = currentReport?.byKind?.get(IwyuIssueKind.MISSING_INCLUDE).orEmpty().filter { it.hasFix && !it.applied }
        if (issues.isEmpty()) {
            UeProjectResolver.notify(project, "当前没有可自动补充的直接包含建议。", NotificationType.INFORMATION)
            return
        }
        val fileCount = issues.map { it.filePath.lowercase() }.distinct().size
        val confirm = Messages.showYesNoDialog(
            project,
            "将为 $fileCount 个文件应用 ${issues.size} 条直接包含建议。这些文件可能已通过间接包含获得所需定义。是否继续？",
            "UE5(IWYU) 补充直接包含",
            Messages.getQuestionIcon()
        )
        if (confirm != Messages.YES) return
        runApply(issues, "UE5(IWYU): Add direct includes")
    }

    private fun runApply(issues: List<IwyuIssue>, commandName: String) {
        val summary = IwyuFixApplier.applyFixes(project, issues, commandName)
        rebuildTree()
        val msg = "已修改 ${summary.modifiedFileCount} 个文件，应用 ${summary.appliedIssueCount} 条修复建议。"
        UeProjectResolver.notify(project, msg, NotificationType.INFORMATION)
    }
}
