$finder = New-Object -ComObject "UPnP.UPnPDeviceFinder"
$devices = $finder.FindByType("urn:schemas-upnp-org:device:MediaRenderer:1", 0)

foreach ($d in $devices) {
    Write-Host "Invoking on $($d.FriendlyName)..."
    foreach ($s in $d.Services) {
        if ($s.Id -like "*ConnectionManager*") {
            Write-Host "--- ConnectionManager GetProtocolInfo ---"
            try {
                $outArgs = $null
                $res = $s.InvokeAction("GetProtocolInfo", @(), [ref]$outArgs)
                Write-Host "Result: $res"
                Write-Host "OutArgs: $($outArgs | Out-String)"
            } catch {
                Write-Host "Error invoking GetProtocolInfo: $_"
                Write-Host "LastTransportStatus: $($s.LastTransportStatus)"
            }
        }
        if ($s.Id -like "*AVTransport*") {
            Write-Host "--- AVTransport GetTransportInfo ---"
            try {
                $outArgs = $null
                $res = $s.InvokeAction("GetTransportInfo", @([uint32]0), [ref]$outArgs)
                Write-Host "Result: $res"
                Write-Host "OutArgs: $($outArgs | Out-String)"
            } catch {
                Write-Host "Error invoking GetTransportInfo: $_"
                Write-Host "LastTransportStatus: $($s.LastTransportStatus)"
            }
        }
    }
}
