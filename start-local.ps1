$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME/bin/java.exe")) {
    $jdk = Get-ChildItem "$env:USERPROFILE/.gradle/jdks" -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path "$($_.FullName)/bin/java.exe" } | Select-Object -First 1
    if (-not $jdk) { throw 'Please install JDK 21 and configure JAVA_HOME.' }
    $env:JAVA_HOME = $jdk.FullName
}
$env:Path = "$env:JAVA_HOME/bin;$env:Path"
$env:SERVER_ADDRESS = '127.0.0.1'
if ($env:JAVA_TOOL_OPTIONS -notmatch 'jdk.net.unixdomain.tmpdir') {
    $env:JAVA_TOOL_OPTIONS = "$env:JAVA_TOOL_OPTIONS -Djdk.net.unixdomain.tmpdir=$env:SystemRoot\Temp".Trim()
}
# 旧版本的库叫 getjobs.db，程序启动时会自动复制成 offerpilot.db，
# 所以两个文件有一个就放行，否则老用户会被这条检查拦死。
if (-not (Test-Path 'db/offerpilot.db')) {
    if (Test-Path 'db/getjobs.db') {
        Write-Host 'Found legacy db/getjobs.db, it will be migrated to offerpilot.db on startup.'
    } else {
        throw 'Missing db/offerpilot.db. Download offerpilot.db.template from Releases and rename it; see README.'
    }
}
& ./gradlew.bat bootRun @args
exit $LASTEXITCODE
