$finder = New-Object -ComObject "UPnP.UPnPDeviceFinder"
$devices = $finder.FindByType("urn:schemas-upnp-org:device:MediaRenderer:1", 0)
foreach ($d in $devices) {
    Write-Host "Device: $($d.FriendlyName)"
    try {
        $docAccess = $d -as [UPnP.IUPnPDeviceDocumentAccess]
        Write-Host "DocAccess URL: $($docAccess.GetDocumentURL())"
    } catch {
        Write-Host "DocAccess error: $_"
    }
    foreach ($s in $d.Services) {
        Write-Host "Service: $($s.Id)"
        # Let's inspect properties of $s
        $s | Get-Member -MemberType Property,Method | ForEach-Object { Write-Host "   $($_.MemberType) $($_.Name)" }
    }
}
