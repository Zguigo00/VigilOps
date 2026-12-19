# 一键停止本地 oncall-agent (9900) 与 oncall-mcp-server (9901)
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$logDir = Join-Path $root 'logs'

foreach ($port in @(9900, 9901)) {
    $conns = Get-NetTCPConnection -LocalPort $port -ErrorAction SilentlyContinue
    if ($conns) {
        $conns | Select-Object -ExpandProperty OwningProcess -Unique | ForEach-Object {
            Stop-Process -Id $_ -Force -ErrorAction SilentlyContinue
            Write-Host "已停止监听端口 $port 的进程 PID=$_" -ForegroundColor Yellow
        }
    }
}

foreach ($pidFile in @('oncall-agent.pid', 'mcp-server.pid')) {
    $full = Join-Path $logDir $pidFile
    if (Test-Path $full) {
        $p = (Get-Content $full -ErrorAction SilentlyContinue | Select-Object -First 1)
        if ($p) {
            taskkill /PID $p /T /F 2>$null | Out-Null
        }
        Remove-Item $full -Force -ErrorAction SilentlyContinue
    }
}

Write-Host 'VigilOps · 智守 本地服务已全部停止。' -ForegroundColor Green
