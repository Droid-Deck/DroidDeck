# Who sends the quality-of-service probes during a real Horizon Life join?
#
# The PC capture showed UDP probes to port 3075 from ephemeral local ports, but a
# packet capture cannot say which process emitted them. That is the one fact left
# that decides where the work belongs: if ForzaHorizon4.exe owns those sockets, the
# title probes and the shim only has to stop getting in its way; if the Xbox Live
# Networking Service (a svchost) owns them, the platform does the measuring and the
# shim has to perform it, because on the device the shim *is* the platform.
#
# UDP probes are sent to a port without connecting the socket, so the endpoint table
# has no remote address to filter on. Instead this watches for *new* UDP endpoints
# appearing in the dynamic range and records which process owns each one. During a
# join the probing process will open a burst of them.
#
# No address leaves this script: it records ports, pids and process names only.

param(
    [int]$Minutes = 12,
    [string]$Out = "$env:TEMP\pc-udp-owners.csv"
)

$deadline = (Get-Date).AddMinutes($Minutes)
$seen = @{}
"time,pid,process,localPort" | Set-Content -LiteralPath $Out

Write-Host "watching for new UDP endpoints for $Minutes minutes, writing $Out"
Write-Host "start the join on the PC now"

while ((Get-Date) -lt $deadline) {
    $eps = Get-NetUDPEndpoint -ErrorAction SilentlyContinue
    foreach ($ep in $eps) {
        $port = [int]$ep.LocalPort
        # Only the dynamic/ephemeral band: a probe socket is bound there, while the
        # game's fixed sockets (its own transport ports) are not going to appear and
        # disappear during a join.
        if ($port -lt 49152 -or $port -gt 65535) { continue }
        $procId = [int]$ep.OwningProcess
        if ($procId -le 0) { continue }
        $key = "$procId/$port"
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = $true
        $name = try { (Get-Process -Id $procId -ErrorAction Stop).ProcessName } catch { "?" }
        "{0:HH:mm:ss},{1},{2},{3}" -f (Get-Date), $procId, $name, $port |
            Add-Content -LiteralPath $Out
    }
    Start-Sleep -Milliseconds 400
}

Write-Host "done. endpoint owners seen:"
Get-Content -LiteralPath $Out | Select-Object -Skip 1 |
    ForEach-Object { ($_ -split ",")[2] } |
    Group-Object | Sort-Object Count -Descending |
    Select-Object Count, Name | Format-Table -AutoSize | Out-String | Write-Host
