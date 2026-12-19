# 一键本地启动脚本（零 Docker）：先启 oncall-mcp-server (9901)，就绪后再启 oncall-agent (9900)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$logDir = Join-Path $root 'logs'
New-Item -ItemType Directory -Path $logDir -Force | Out-Null

function Test-UrlOk($url) {
    try {
        $r = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 2
        return ($r.StatusCode -eq 200)
    } catch { return $false }
}

Write-Host '==> [1/2] 启动 oncall-mcp-server (Port 9901)...' -ForegroundColor Cyan
if (Test-UrlOk 'http://localhost:9901/health') {
    Write-Host '    oncall-mcp-server 已在运行中' -ForegroundColor Green
} else {
    $mcpOut = Join-Path $logDir 'mcp-server.log'
    $mcpErr = Join-Path $logDir 'mcp-server.err.log'
    $mcpProc = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c', 'mvn -pl oncall-mcp-server spring-boot:run -Dspring-boot.run.fork=false' -WorkingDirectory $root -RedirectStandardOutput $mcpOut -RedirectStandardError $mcpErr -PassThru -WindowStyle Hidden
    $mcpProc.Id | Set-Content (Join-Path $logDir 'mcp-server.pid')

    $ready = $false
    for ($i = 0; $i -lt 45; $i++) {
        if (Test-UrlOk 'http://localhost:9901/health') { $ready = $true; break }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) {
        Write-Error "oncall-mcp-server 启动超时，请查看 $mcpOut"
        exit 1
    }
    Write-Host '    oncall-mcp-server 已就绪 (http://localhost:9901/health)' -ForegroundColor Green
}

Write-Host '==> [2/2] 启动 oncall-agent (Port 9900)...' -ForegroundColor Cyan
if (Test-UrlOk 'http://localhost:9900/api/health') {
    Write-Host '    oncall-agent 已在运行中' -ForegroundColor Green
} else {
    $agentOut = Join-Path $logDir 'oncall-agent.log'
    $agentErr = Join-Path $logDir 'oncall-agent.err.log'
    $agentProc = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c', 'mvn -pl oncall-agent spring-boot:run -Dspring-boot.run.fork=false' -WorkingDirectory $root -RedirectStandardOutput $agentOut -RedirectStandardError $agentErr -PassThru -WindowStyle Hidden
    $agentProc.Id | Set-Content (Join-Path $logDir 'oncall-agent.pid')

    $ready = $false
    for ($i = 0; $i -lt 45; $i++) {
        if (Test-UrlOk 'http://localhost:9900/api/health') { $ready = $true; break }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) {
        Write-Error "oncall-agent 启动超时，请查看 $agentOut"
        exit 1
    }
    Write-Host '    oncall-agent 已就绪 (http://localhost:9900/api/health)' -ForegroundColor Green
}

Write-Host ''
Write-Host '======================================================' -ForegroundColor Green
Write-Host '  VigilOps · 智守 v1 已就绪（零 Docker 双模块 MCP）' -ForegroundColor Green
Write-Host '  Web 控制台 : http://localhost:9900' -ForegroundColor White
Write-Host '  系统健康   : http://localhost:9900/api/health' -ForegroundColor White
Write-Host '  MCP 服务端 : http://localhost:9901/health' -ForegroundColor White
Write-Host '  停止服务   : .\stop-local.ps1' -ForegroundColor Yellow
Write-Host '======================================================' -ForegroundColor Green
