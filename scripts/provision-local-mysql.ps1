[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$')]
    [string]$ProvisionerLoginPath,

    [ValidatePattern('^[A-Za-z][A-Za-z0-9_]{0,63}$')]
    [string]$DatabaseName = 'sql_manager',

    [ValidatePattern('^[A-Za-z][A-Za-z0-9_]{0,31}$')]
    [string]$ApplicationUser = 'sql_manager_app',

    [ValidatePattern('^[A-Za-z][A-Za-z0-9_.-]{0,63}$')]
    [string]$AdminUsername = 'admin',

    [ValidateLength(1, 64)]
    [string]$AdminRealName = '系统管理员',

    [ValidateRange(1024, 65535)]
    [int]$BootstrapPort = 19080,

    [ValidateRange(1024, 65535)]
    [int]$RuntimePort = 19080,

    [ValidateRange(1024, 65535)]
    [int]$FrontendPort = 3010,

    [ValidateRange(10, 300)]
    [int]$StartupTimeoutSeconds = 90,

    [string]$MySqlExecutable,
    [string]$JavaExecutable,
    [string]$BackendDirectory,

    # Recovery is deliberately limited to the empty database and the two
    # local-only application accounts created by an interrupted first run.
    [switch]$ResumeIncompleteProvisioning
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Resolve-Executable {
    param(
        [string]$RequestedPath,
        [string]$CommandName,
        [string]$FallbackPath
    )

    if ($RequestedPath) {
        if (-not (Test-Path -LiteralPath $RequestedPath -PathType Leaf)) {
            throw "找不到可执行文件: $RequestedPath"
        }
        return (Resolve-Path -LiteralPath $RequestedPath).Path
    }

    $command = Get-Command $CommandName -CommandType Application -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($command) {
        return $command.Source
    }

    if ($FallbackPath -and (Test-Path -LiteralPath $FallbackPath -PathType Leaf)) {
        return (Resolve-Path -LiteralPath $FallbackPath).Path
    }

    throw "找不到 $CommandName；请通过对应参数指定其绝对路径。"
}

function New-HexSecret {
    param([ValidateRange(1, 1024)][int]$ByteLength)

    $bytes = New-Object byte[] $ByteLength
    $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $random.GetBytes($bytes)
        return ([BitConverter]::ToString($bytes)).Replace('-', '').ToLowerInvariant()
    } finally {
        $random.Dispose()
    }
}

function New-Base64Secret {
    param([ValidateRange(1, 1024)][int]$ByteLength)

    $bytes = New-Object byte[] $ByteLength
    $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $random.GetBytes($bytes)
        return [Convert]::ToBase64String($bytes)
    } finally {
        $random.Dispose()
    }
}

function Protect-LocalFile {
    param([Parameter(Mandatory = $true)][string]$Path)

    $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
    $acl = New-Object System.Security.AccessControl.FileSecurity
    $acl.SetAccessRuleProtection($true, $false)
    $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
        $sid,
        [System.Security.AccessControl.FileSystemRights]::FullControl,
        [System.Security.AccessControl.AccessControlType]::Allow)
    [void]$acl.AddAccessRule($rule)
    Set-Acl -LiteralPath $Path -AclObject $acl
}

$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $BackendDirectory) {
    $BackendDirectory = Join-Path $repoRoot 'sql-manager-backend'
}
if (-not (Test-Path -LiteralPath $BackendDirectory -PathType Container)) {
    throw "找不到后端目录: $BackendDirectory"
}
$BackendDirectory = (Resolve-Path -LiteralPath $BackendDirectory).Path

$mysqlFallbacks = @()
if ($env:ProgramFiles) {
    $mysqlFallbacks += Join-Path $env:ProgramFiles 'MySQL\MySQL Server 8.3\bin\mysql.exe'
}
$backendDrive = Split-Path -Qualifier $BackendDirectory
if ($backendDrive) {
    $mysqlFallbacks += Join-Path ($backendDrive + '\') 'Program Files\MySQL\MySQL Server 8.3\bin\mysql.exe'
}
$mysqlFallback = $mysqlFallbacks |
    Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } |
    Select-Object -First 1
$mysql = Resolve-Executable -RequestedPath $MySqlExecutable -CommandName 'mysql.exe' -FallbackPath $mysqlFallback
$java = Resolve-Executable -RequestedPath $JavaExecutable -CommandName 'java.exe' -FallbackPath $null

function Invoke-MySql {
    param([Parameter(Mandatory = $true)][string]$Sql)

    $output = @($Sql | & $mysql "--login-path=$ProvisionerLoginPath" '--protocol=TCP' '--batch' '--skip-column-names' 2>&1)
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) {
        $details = ($output | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
        throw "MySQL 命令失败（退出码 $exitCode）。$details"
    }
    return @($output | ForEach-Object { $_.ToString().Trim() } | Where-Object { $_ })
}

$configDirectory = Join-Path $BackendDirectory 'config'
$runtimeConfigPath = Join-Path $configDirectory 'application.yml'
$runtimeConfigExists = Test-Path -LiteralPath $runtimeConfigPath -PathType Leaf
if ($runtimeConfigExists -and -not $ResumeIncompleteProvisioning) {
    throw "本地运行配置已存在，拒绝覆盖: $runtimeConfigPath"
}

if ([string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
    throw 'LOCALAPPDATA 未设置，无法安全保存本地管理员凭据。'
}
$credentialDirectory = Join-Path $env:LOCALAPPDATA 'SQLManager'
$credentialReportPath = Join-Path $credentialDirectory 'initial-admin-credential.txt'
if (Test-Path -LiteralPath $credentialReportPath -PathType Leaf) {
    throw "初始管理员凭据文件已存在，拒绝覆盖: $credentialReportPath"
}
$frontendDirectory = Join-Path $repoRoot 'sql-manager-frontend'
$frontendEnvPath = Join-Path $frontendDirectory '.env.local'

# Fail before every write when an existing deployment could be affected.
$probe = Invoke-MySql 'SELECT 1;'
if ($probe[-1] -ne '1') {
    throw 'MySQL 登录路径未返回预期探针结果。'
}
$databaseExists = [int](Invoke-MySql "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = '$DatabaseName';" | Select-Object -Last 1)
$applicationUserCount = [int](Invoke-MySql "SELECT COUNT(*) FROM mysql.user WHERE user = '$ApplicationUser' AND host IN ('localhost', '127.0.0.1');" | Select-Object -Last 1)
if ($ResumeIncompleteProvisioning) {
    if ($databaseExists -ne 1 -or $applicationUserCount -ne 2) {
        throw '恢复模式仅允许处理同名空数据库及 localhost、127.0.0.1 两个应用账号。'
    }
    $tableCount = [int](Invoke-MySql "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '$DatabaseName';" | Select-Object -Last 1)
    if ($tableCount -ne 0) {
        throw "恢复模式拒绝修改包含 $tableCount 张表的数据库 $DatabaseName。"
    }
} elseif ($databaseExists -ne 0) {
    throw "数据库 $DatabaseName 已存在，拒绝覆盖既有管理库。"
} elseif ($applicationUserCount -ne 0) {
    throw "应用账号 $ApplicationUser 已存在，拒绝重置其密码或授权。"
}

$createRuntimeConfig = -not $runtimeConfigExists
$applicationPassword = if ($createRuntimeConfig) { New-HexSecret 24 } else { $null }
$initialAdminPassword = New-HexSecret 24
$jwtSecret = if ($createRuntimeConfig) { New-Base64Secret 48 } else { $null }
$dataSourceEncryptionKey = if ($createRuntimeConfig) { New-Base64Secret 32 } else { $null }

# Identifier parameters are constrained above. Generated secrets are hexadecimal,
# so they cannot escape the single-quoted MySQL literals below.
$provisioningSql = $null
if ($ResumeIncompleteProvisioning -and $createRuntimeConfig) {
    $provisioningSql = @'
ALTER USER '{1}'@'localhost' IDENTIFIED BY '{2}';
ALTER USER '{1}'@'127.0.0.1' IDENTIFIED BY '{2}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW, TRIGGER, EXECUTE ON `{0}`.* TO '{1}'@'localhost';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW, TRIGGER, EXECUTE ON `{0}`.* TO '{1}'@'127.0.0.1';
'@ -f $DatabaseName, $ApplicationUser, $applicationPassword
} elseif (-not $ResumeIncompleteProvisioning) {
    $provisioningSql = @'
CREATE DATABASE `{0}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER '{1}'@'localhost' IDENTIFIED BY '{2}';
CREATE USER '{1}'@'127.0.0.1' IDENTIFIED BY '{2}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW, TRIGGER, EXECUTE ON `{0}`.* TO '{1}'@'localhost';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW, TRIGGER, EXECUTE ON `{0}`.* TO '{1}'@'127.0.0.1';
'@ -f $DatabaseName, $ApplicationUser, $applicationPassword
}
if ($provisioningSql) {
    Invoke-MySql $provisioningSql | Out-Null
}

$jdbcUrl = "jdbc:mysql://127.0.0.1:3306/${DatabaseName}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia%2FShanghai&useSSL=false&allowPublicKeyRetrieval=true"
$allowedOrigins = "http://localhost:$FrontendPort,http://127.0.0.1:$FrontendPort"
if ($createRuntimeConfig) {
    New-Item -ItemType Directory -Path $configDirectory -Force | Out-Null
    $runtimeConfig = @"
server:
  address: 127.0.0.1
  port: $RuntimePort

spring:
  datasource:
    url: '$jdbcUrl'
    username: '$ApplicationUser'
    password: '$applicationPassword'
  sql:
    init:
      mode: never

jwt:
  secret: '$jwtSecret'

app:
  management-database:
    platform: MYSQL
  security:
    allowed-origins: '$allowedOrigins'
    data-source-encryption-key: '$dataSourceEncryptionKey'
  bootstrap:
    enabled: false
  schema-migration:
    enabled: false
"@
    Set-Content -LiteralPath $runtimeConfigPath -Value $runtimeConfig -Encoding utf8NoBOM -NoNewline
    Protect-LocalFile -Path $runtimeConfigPath
}
if ((Test-Path -LiteralPath $frontendDirectory -PathType Container) -and -not (Test-Path -LiteralPath $frontendEnvPath -PathType Leaf)) {
    Set-Content -LiteralPath $frontendEnvPath -Value "VITE_API_PROXY_TARGET=http://127.0.0.1:$RuntimePort" -Encoding utf8NoBOM -NoNewline
}

New-Item -ItemType Directory -Path $credentialDirectory -Force | Out-Null
$bootstrapRunId = [DateTime]::UtcNow.ToString('yyyyMMddHHmmss')
$stdoutPath = Join-Path $credentialDirectory "bootstrap-$bootstrapRunId.stdout.log"
$stderrPath = Join-Path $credentialDirectory "bootstrap-$bootstrapRunId.stderr.log"
$jar = Get-ChildItem -LiteralPath (Join-Path $BackendDirectory 'target') -Filter 'sql-manager-backend-*.jar' -File |
    Where-Object { $_.Name -notlike '*.original' } |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if ($null -eq $jar) {
    throw '找不到后端可执行 JAR；请先在 sql-manager-backend 中执行 mvn package。'
}

$bootstrapEnvironment = @{
    'SERVER_ADDRESS' = '127.0.0.1'
    'SERVER_PORT' = [string]$BootstrapPort
    'SPRING_SQL_INIT_MODE' = 'always'
    'SQL_INIT_MODE' = 'always'
    'APP_SCHEMA_MIGRATION_ENABLED' = 'true'
    'APP_BOOTSTRAP_ENABLED' = 'true'
    'INITIAL_ADMIN_USERNAME' = $AdminUsername
    'INITIAL_ADMIN_PASSWORD' = $initialAdminPassword
    'INITIAL_ADMIN_REAL_NAME' = $AdminRealName
}
$previousEnvironment = @{}
$bootstrapProcess = $null
try {
    foreach ($name in $bootstrapEnvironment.Keys) {
        $previousEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        Set-Item -Path "Env:$name" -Value $bootstrapEnvironment[$name]
    }

    $javaArguments = "-jar `"$($jar.FullName)`" --server.address=127.0.0.1 --server.port=$BootstrapPort"
    $bootstrapProcess = Start-Process -FilePath $java -ArgumentList $javaArguments -WorkingDirectory $BackendDirectory -PassThru `
        -RedirectStandardOutput $stdoutPath -RedirectStandardError $stderrPath

    $loginBody = @{ username = $AdminUsername; password = $initialAdminPassword } | ConvertTo-Json -Compress
    $loginUri = "http://127.0.0.1:$BootstrapPort/sql-manager/api/auth/login"
    $deadline = [DateTime]::UtcNow.AddSeconds($StartupTimeoutSeconds)
    $loginResponse = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($bootstrapProcess.HasExited) {
            throw "管理员引导进程提前退出；请检查 $stdoutPath 和 $stderrPath。"
        }
        try {
            $loginResponse = Invoke-RestMethod -Method Post -Uri $loginUri -ContentType 'application/json' `
                -Headers @{ 'Accept-Language' = 'en-US' } -Body $loginBody -TimeoutSec 5
            if ($loginResponse.code -eq 0 -and $loginResponse.data.username -eq $AdminUsername) {
                break
            }
        } catch {
            # The application is still starting; retry until the bounded deadline.
        }
        Start-Sleep -Milliseconds 500
    }
    if ($null -eq $loginResponse -or $loginResponse.code -ne 0 -or $loginResponse.data.username -ne $AdminUsername) {
        throw "管理员登录验证未在 $StartupTimeoutSeconds 秒内成功；请检查 $stdoutPath 和 $stderrPath。"
    }
} finally {
    if ($bootstrapProcess -and -not $bootstrapProcess.HasExited) {
        Stop-Process -Id $bootstrapProcess.Id -ErrorAction SilentlyContinue
        $bootstrapProcess.WaitForExit(10000) | Out-Null
    }
    foreach ($name in $bootstrapEnvironment.Keys) {
        if ($null -eq $previousEnvironment[$name]) {
            Remove-Item -Path "Env:$name" -ErrorAction SilentlyContinue
        } else {
            Set-Item -Path "Env:$name" -Value $previousEnvironment[$name]
        }
    }
}

$credentialReport = @"
SQL Manager initial administrator
Username: $AdminUsername
Password: $initialAdminPassword
Created: $([DateTime]::Now.ToString('yyyy-MM-dd HH:mm:ss K'))

This file contains a bootstrap secret. Move it to your approved secret store and delete this file after recording it.
"@
Set-Content -LiteralPath $credentialReportPath -Value $credentialReport -Encoding utf8NoBOM -NoNewline
Protect-LocalFile -Path $credentialReportPath
Protect-LocalFile -Path $stdoutPath
Protect-LocalFile -Path $stderrPath

Write-Output "MYSQL_PROVISIONING_OK database=$DatabaseName applicationUser=$ApplicationUser admin=$AdminUsername"
Write-Output "管理员初始凭据已仅写入本机受保护文件: $credentialReportPath"
Write-Output "运行配置已仅写入 Git 忽略文件: $runtimeConfigPath (port=$RuntimePort)"
