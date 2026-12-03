param([switch]$InstallDependencies)
$ErrorActionPreference = 'Stop'
$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$local = Join-Path $root '.local/agent-c-ag0'
$run = [Guid]::NewGuid().ToString('N').Substring(0, 10)
$out = Join-Path $local "replay-$run"
New-Item -ItemType Directory -Path $out -Force | Out-Null
$venv = Join-Path $local 'venv'
$python = Join-Path $venv 'Scripts/python.exe'
$old = @{}
foreach ($key in @('PYTHONUTF8','PYTHONDONTWRITEBYTECODE','LANGSMITH_TRACING','LANGCHAIN_TRACING_V2','CAG0_PG_DSN','CAG0_MQ_PORT','CAG0_MYSQL_PORT','CAG0_BACKEND')) {
    $old[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
}
$owned = [System.Collections.Generic.List[string]]::new()
$prefix = "livestream-cag0-$run"
$pg = "$prefix-pg"; $mq = "$prefix-mq"; $mysql = "$prefix-mysql"
function Run-Owned([string]$name, [string[]]$arguments) {
    docker run -d --rm --name $name --label livestream.agent.poc=c-ag0 @arguments
    if ($LASTEXITCODE) { throw "Cannot create isolated container $name" }
    $owned.Add($name)
}
function Local-Port([string]$name, [string]$port) {
    $value = docker port $name "$port/tcp"
    if ($LASTEXITCODE -or $value -notmatch '^127\.0\.0\.1:(\d+)$') { throw "Unexpected port for $name" }
    return $Matches[1]
}
function Await-Ready([scriptblock]$check, [string]$name) {
    for ($i=0; $i -lt 40; $i++) {
        & $check | Out-Null
        if ($LASTEXITCODE -eq 0) { return }
        Start-Sleep -Seconds 2
    }
    throw "Readiness timeout: $name"
}
try {
    $env:PYTHONUTF8='1'; $env:PYTHONDONTWRITEBYTECODE='1'
    $env:LANGSMITH_TRACING='false'; $env:LANGCHAIN_TRACING_V2='false'
    if ($InstallDependencies) {
        if (!(Test-Path -LiteralPath $python)) {
            python -m venv $venv
            if ($LASTEXITCODE) { throw 'Cannot create virtual environment' }
        }
        & $python -m pip install --index-url https://pypi.org/simple -r (Join-Path $PSScriptRoot 'requirements.lock.txt')
        if ($LASTEXITCODE) { throw 'Cannot install isolated dependencies' }
    }
    if (!(Test-Path -LiteralPath $python)) { throw 'Run with -InstallDependencies first' }
    & $python -m pip check
    if ($LASTEXITCODE) { throw 'Dependency check failed' }
    docker version --format '{{.Server.Version}}'
    if ($LASTEXITCODE) { throw 'Start Docker Desktop first; this script does not change its lifecycle' }
    Run-Owned $pg @('--publish','127.0.0.1::5432','-e','POSTGRES_USER=cag0','-e','POSTGRES_PASSWORD=cag0-synthetic','-e','POSTGRES_DB=cag0_only','postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d')
    Run-Owned $mq @('--publish','127.0.0.1::5672','-e','RABBITMQ_DEFAULT_USER=cag0','-e','RABBITMQ_DEFAULT_PASS=cag0-synthetic','rabbitmq@sha256:ccc474914a27f60b402c0945847b4b95987968525bc608a25f91b4baab299055')
    Run-Owned $mysql @('--publish','127.0.0.1::3306','-e','MYSQL_ROOT_PASSWORD=cag0-synthetic-root','-e','MYSQL_DATABASE=cag0_only','-e','MYSQL_USER=cag0','-e','MYSQL_PASSWORD=cag0-synthetic','mysql@sha256:72c368d898861f3b3a07af0e6d690400f44f048799ed46822783d9224cc2c86d')
    Await-Ready { docker exec $pg pg_isready -U cag0 -d cag0_only 2>$null } $pg
    Await-Ready { docker exec $mq rabbitmq-diagnostics -q ping 2>$null } $mq
    Await-Ready { docker exec $mysql mysql -h 127.0.0.1 -u cag0 -pcag0-synthetic -D cag0_only -N -e 'SELECT 1' 2>$null } $mysql
    $pgPort = Local-Port $pg '5432'
    $env:CAG0_PG_DSN="host=127.0.0.1 port=$pgPort dbname=cag0_only user=cag0 password=cag0-synthetic connect_timeout=5"
    $env:CAG0_MQ_PORT=Local-Port $mq '5672'
    $env:CAG0_MYSQL_PORT=Local-Port $mysql '3306'
    $env:CAG0_BACKEND='mysql'
    & $python -B (Join-Path $PSScriptRoot 'run_suite.py') --engines self --output (Join-Path $out 'mysql.json') 2>&1 | Tee-Object (Join-Path $out 'mysql.log')
    $myExit = $LASTEXITCODE
    $env:CAG0_BACKEND='postgres'
    & $python -B (Join-Path $PSScriptRoot 'run_suite.py') --output (Join-Path $out 'postgres.json') 2>&1 | Tee-Object (Join-Path $out 'postgres.log')
    $pgExit = $LASTEXITCODE
    "Evidence directory: $out"
    if ($myExit -or $pgExit) { throw "PoC failed: MySQL=$myExit PostgreSQL=$pgExit" }
} finally {
    foreach ($name in $owned) {
        # Only containers successfully created by this invocation; --rm removes their own data.
        docker stop -t 10 $name
    }
    foreach ($key in $old.Keys) {
        [Environment]::SetEnvironmentVariable($key, $old[$key], 'Process')
    }
}
