# 本地构建说明

`gradle.properties` 随仓库提交，其中的 `riderLocalPath` 指向本机 Rider 安装目录。在其他机器上构建前，请确认该路径与实际安装位置一致。如果路径不同，可通过 Gradle 参数 `-PriderLocalPath="D:/Tools/Rider"` 临时覆盖，避免将个人安装路径提交到仓库。
