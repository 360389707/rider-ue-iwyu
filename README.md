# rider-ue-iwyu

在 Rider 后台调用 UnrealBuildTool (`-Mode=GenerateClangDatabase`) 生成 `compile_commands.json` 的轻量纯前端插件。

## 功能
- 菜单入口：
  - `Tools -> IWYU(UE5) -> 检查当前文件` 以及编辑器/项目视图右键菜单 `检查当前文件`：每次检查前调用 UBT 重新生成一次编译数据库，再对所选文件或目录运行 `clang-tidy`。生成失败时停止本次检查。
  - `Tools -> IWYU(UE5) -> 生成 compile_commands.json`：后台调用 UBT 生成编译数据库
- 结果解析与高亮：
  - 自动附加 `--export-fixes` 解析 `clang-tidy` 诊断结果，按「编译错误 / 多余头文件 / 建议直接包含 / 其他诊断」分组，默认展开前两组。每组可单独筛选。「建议直接包含」表示依赖可能来自间接包含，代码仍可能编译通过。
  - 支持双击问题条目直接跳转到对应文件行号，并在编辑器中用彩色波浪线高亮标记
- 预览与一键修复：
  - 支持在 Diff 窗口中预览选中文件或条目的修改效果
  - 支持「应用选中修复」、「一键清理多余头文件」、「补充直接包含」（通过 Rider 写命令执行，支持 `Ctrl+Z` 撤销）。编译错误仅供定位和手动处理。
- `clang-tidy` 路径解析：留空默认使用当前 Rider 安装目录下自带的 `clang-tidy.exe`；若在设置中手动指定路径且文件不存在，会直接报错
- 后台运行 + 右下角实时日志进度 + 支持随时点击取消
- 自动从当前工程目录推导 `.uproject`、`UnrealBuildTool.exe` 和 `*Editor` Target
- 设置页：`Settings -> Tools -> UE5(IWYU)`，支持自定义 `-Include`、`-Exclude`、Target、输出目录、`clang-tidy` 路径与 checks 等参数

## 构建与调试（VS Code 终端）

项目已配置自动复用本机 Rider 2026.1.4 及其自带的 JBR (JDK 25)，无需额外安装 JDK 或下载 Rider SDK。

```powershell
# 打包插件 zip（输出在 build/distributions/rider-ue-iwyu-0.1.0.zip）
.\dev.ps1 buildPlugin

# 启动沙盒 Rider 进行调试
.\dev.ps1 runIde
```

## 安装到 Rider
1. 运行 `.\dev.ps1 buildPlugin` 生成 `build/distributions/rider-ue-iwyu-0.1.0.zip`
2. 在 Rider 中打开 `Settings -> Plugins -> 右上角齿轮 -> Install Plugin from Disk...`
3. 选择上述 `.zip` 文件并重启 Rider
