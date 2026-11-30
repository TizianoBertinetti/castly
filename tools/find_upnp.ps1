$finder = New-Object -ComObject "UPnP.UPnPDeviceFinder"
$devices = $finder.FindByType("urn:schemas-upnp-org:device:MediaRenderer:1", 0)
Write-Host "Found MediaRenderers:" $devices.Count
foreach ($d in $devices) {
    Write-Host "Device: $($d.FriendlyName) | Model: $($d.ModelName) | URL: $($d.PresentationURL)"
}

$all = $finder.FindByType("ssdp:all", 0)
Write-Host "Total UPnP devices:" $all.Count
foreach ($d in $all) {
    Write-Host "Device: $($d.FriendlyName) | Type: $($d.Type) | Desc: $($d.Description)"
}
