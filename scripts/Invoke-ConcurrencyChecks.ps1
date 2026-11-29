[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^nebula_es_[0-9_]+$')][string]$Database,
    [ValidateSet('All','Account','Articles','Search','AI')][string]$Group = 'All',
    [ValidateRange(13,15)][int]$RedisDatabase = 15,
    [string]$MavenSettings,
    [string]$RuntimeClasspath,
    [switch]$Prepare,
    [switch]$PreflightOnly
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$runs = Join-Path $repo 'nebula-start/target/local-checks'
$runId = '{0}-{1}' -f (Get-Date -Format 'yyyyMMdd-HHmmss'), [Guid]::NewGuid().ToString('N').Substring(0,8)
$output = Join-Path $runs $runId
New-Item -ItemType Directory -Path $output -Force | Out-Null
$lock = [IO.File]::Open((Join-Path $runs "$Database.lock"), 'OpenOrCreate', 'ReadWrite', 'None')
$suites = [ordered]@{
    Account = @('AdminManagementConcurrencyIntegrationTest', 'AdminManagementIntegrityIntegrationTest', 'AccountCancellationIntegrationTest', 'UserFollowConcurrencyIntegrationTest')
    Articles = @('ArticleLikeIntegrityIntegrationTest', 'WritingWorkspaceIntegrationTest')
    Search = @('PublicationAndSearchIntegrationTest')
    AI = @('RequestProtectionSecurityTest,DeepSeekGenerationModelTest,ArticleKnowledgeServiceTest,KnowledgeSearchServiceTest')
}
$summary = [ordered]@{ database = $Database; group = $Group; redisDatabase = $RedisDatabase; revision = $null;
    environment = 'MySQL、Redis（本机），搜索走 MySQL，外部 AI 关闭'; preflight = $false; cleanup = $null;
    suites = @(); errors = @() }
$redisPort = 16380
$environment = @{}
$exitCode = 0

function Invoke-LocalJava([string]$Source, [string[]]$Arguments, [string]$Log) {
    java -Xmx108m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -cp $RuntimeClasspath $Source @Arguments *> $Log
    if ($LASTEXITCODE -ne 0) { throw "本地环境检查失败，见 $Log" }
}

function Read-SuiteResult([string]$Selection, [datetime]$Started, [int]$ExitCode, [string]$Log) {
    $expected = $Selection.Split(',')
    $result = [ordered]@{ selection = $Selection; log = $Log; exitCode = $ExitCode; tests = 0;
        failures = 0; errors = 0; skipped = 0; reports = @(); passed = $false }
    $reportFolder = Join-Path $output ('reports/' + $expected[0])
    foreach ($module in Get-ChildItem -LiteralPath $repo -Directory -Filter 'nebula-*') {
        $reports = Join-Path $module.FullName 'target/surefire-reports'
        if (!(Test-Path -LiteralPath $reports)) { continue }
        foreach ($file in Get-ChildItem -LiteralPath $reports -Filter 'TEST-*.xml' -File) {
            if ($file.LastWriteTimeUtc -lt $Started) { continue }
            $shortName = $file.BaseName.Split('.')[-1]
            if ($shortName -notin $expected) { continue }
            $data = ([xml](Get-Content -Raw -LiteralPath $file.FullName)).testsuite
            $result.tests += [int]$data.tests
            $result.failures += [int]$data.failures
            $result.errors += [int]$data.errors
            $result.skipped += [int]$data.skipped
            New-Item -ItemType Directory -Path $reportFolder -Force | Out-Null
            $saved = Join-Path $reportFolder $file.Name
            Copy-Item -LiteralPath $file.FullName -Destination $saved
            $result.reports += [ordered]@{ suite = $shortName; file = $saved; executed = [int]$data.tests - [int]$data.skipped }
        }
    }
    $reported = @($result.reports | Where-Object executed -gt 0 | ForEach-Object suite)
    $missing = @($expected | Where-Object { $_ -notin $reported })
    $result.passed = $ExitCode -eq 0 -and !$missing -and !$result.failures -and !$result.errors -and !$result.skipped
    return $result
}

Push-Location $repo
try {
    $summary.revision = (git rev-parse HEAD).Trim()
    if ($MavenSettings) { $MavenSettings = (Resolve-Path -LiteralPath $MavenSettings).Path }
    if (!$RuntimeClasspath) {
        $archive = Join-Path $repo 'nebula-start/target/nebula-start-1.0.0.jar'
        if (!(Test-Path -LiteralPath $archive)) { throw '请先打包后端，或指定 -RuntimeClasspath' }
        $runtime = Join-Path $output 'runtime'
        New-Item -ItemType Directory -Path $runtime | Out-Null
        Push-Location $runtime
        try {
            jar xf $archive BOOT-INF/lib
            if ($LASTEXITCODE) { throw '提取后端依赖失败' }
        } finally { Pop-Location }
        $RuntimeClasspath = Join-Path $runtime 'BOOT-INF/lib/*'
    }

    $portFile = Join-Path $repo 'nebula-start/.secrets/NEBULA_REDIS_PORT'
    if (Test-Path -LiteralPath $portFile) { $redisPort = [int](Get-Content -LiteralPath $portFile -Raw).Trim() }
    $javaArgs = @($Database, [string]$redisPort, [string]$RedisDatabase)
    if ($Prepare) {
        Invoke-LocalJava 'scripts/PrepareSearchTestDatabase.java' @($Database) (Join-Path $output 'database.log')
        Invoke-LocalJava 'scripts/ApplySearchMigration.java' @($Database) (Join-Path $output 'migration.log')
    }
    Invoke-LocalJava 'scripts/CheckLocalTestEnvironment.java' (@('preflight') + $javaArgs) (Join-Path $output 'preflight.log')
    $summary.preflight = $true

    if (!$PreflightOnly) {
        if ($env:SPRING_DATA_REDIS_URL) { throw '当前进程设置了 Redis URL，测试需要独立的本机 Redis 分库配置' }
        $secrets = Join-Path $repo 'nebula-start/.secrets'
        $properties = @{
            SPRING_DATASOURCE_URL = "jdbc:mysql://127.0.0.1:3306/$($Database)?serverTimezone=Asia/Shanghai"
            SPRING_DATASOURCE_USERNAME = (Get-Content -LiteralPath (Join-Path $secrets 'NEBULA_DB_USERNAME') -Raw).Trim()
            SPRING_DATASOURCE_PASSWORD = (Get-Content -LiteralPath (Join-Path $secrets 'NEBULA_DB_PASSWORD') -Raw).Trim()
            SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE = '0'; SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE = '6'
            SPRING_DATA_REDIS_HOST = '127.0.0.1'; SPRING_DATA_REDIS_PORT = [string]$redisPort
            SPRING_DATA_REDIS_PASSWORD = (Get-Content -LiteralPath (Join-Path $secrets 'NEBULA_REDIS_PASSWORD') -Raw).Trim()
            SPRING_DATA_REDIS_DATABASE = [string]$RedisDatabase; NEBULA_RESOURCES_KEY_PREFIX = "nebula:checks:$runId`:"
            NEBULA_SEARCH_BACKEND = 'mysql'; NEBULA_SEARCH_SYNCHRONIZATION_ENABLED = 'false'
            NEBULA_KNOWLEDGE_ENABLED = 'false'; NEBULA_PYTHON_AI_ENABLED = 'false'; NEBULA_PUBLICATION_ENABLED = 'false'
            NEBULA_GENERATION_PROVIDER = 'mock'; FILE_UPLOAD_ROOT = (Join-Path $output 'uploads')
            MAIL_USERNAME = 'local-checks@example.invalid'; MAIL_PASSWORD = 'local-checks-only'
            MAVEN_OPTS = '-Xmx276m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -Dfile.encoding=UTF-8'
        }
        foreach ($key in $properties.Keys) {
            $environment[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
            [Environment]::SetEnvironmentVariable($key, $properties[$key], 'Process')
        }

        $selected = if ($Group -eq 'All') { @($suites.Keys) } else { @($Group) }
        foreach ($name in $selected) {
            foreach ($suite in $suites[$name]) {
                $log = Join-Path $output ($suite.Split(',')[0] + '.log')
                $mavenArgs = @('-o', '-pl', 'nebula-start', '-am', "-Dtest=$suite", '-Dsurefire.failIfNoSpecifiedTests=false', '-DforkCount=0', 'test')
                if ($MavenSettings) { $mavenArgs = @('-s', $MavenSettings) + $mavenArgs }
                $started = [DateTime]::UtcNow
                mvn @mavenArgs *> $log
                $result = Read-SuiteResult $suite $started $LASTEXITCODE $log
                $summary.suites += $result
                Write-Output "$suite $($result.tests) 项，失败 $($result.failures + $result.errors)，跳过 $($result.skipped)"
                if (!$result.passed) { throw "测试组未全部通过，见 $log" }
            }
        }
    }
} catch {
    $summary.errors += $_.Exception.Message
    $exitCode = 1
} finally {
    if ($summary.preflight -and !$PreflightOnly) {
        try {
            Invoke-LocalJava 'scripts/CheckLocalTestEnvironment.java' (@('finish') + $javaArgs) (Join-Path $output 'cleanup.log')
            $summary.cleanup = $true
        } catch {
            $summary.cleanup = $false
            $summary.errors += $_.Exception.Message
            $exitCode = 1
        }
    }
    foreach ($key in $environment.Keys) { [Environment]::SetEnvironmentVariable($key, $environment[$key], 'Process') }
    $summary.exitCode = $exitCode
    $summary | ConvertTo-Json -Depth 7 | Set-Content -Encoding utf8 (Join-Path $output 'summary.json')
    $lock.Dispose()
    Pop-Location
}
foreach ($message in $summary.errors) { Write-Output $message }
Write-Output "验收报告 $output"
exit $exitCode
