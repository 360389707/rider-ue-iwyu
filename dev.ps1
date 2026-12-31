param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs = @("buildPlugin")
)

$ErrorActionPreference = "Stop"

if (-not $env:JAVA_HOME) {
    $riderJbr = "C:\Program Files\JetBrains\JetBrains Rider 2026.1.4\jbr"
    if (Test-Path (Join-Path $riderJbr "bin\java.exe")) {
        $env:JAVA_HOME = $riderJbr
        $env:PATH = "$(Join-Path $riderJbr 'bin');$env:PATH"
    } else {
        Write-Error "未检测到 JAVA_HOME，且未找到 Rider 内置 JBR：$riderJbr"
    }
}

& (Join-Path $PSScriptRoot "gradlew.bat") @GradleArgs
exit $LASTEXITCODE
