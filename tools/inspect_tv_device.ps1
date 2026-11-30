$finder = New-Object -ComObject "UPnP.UPnPDeviceFinder"
$devices = $finder.FindByType("urn:schemas-upnp-org:device:MediaRenderer:1", 0)
foreach ($d in $devices) {
    Write-Host "=========================================="
    Write-Host "FriendlyName:           $($d.FriendlyName)"
    Write-Host "DescriptionDocumentURL: $($d.DescriptionDocumentURL)"
    Write-Host "UniqueDeviceName:       $($d.UniqueDeviceName)"
    Write-Host "Type:                   $($d.Type)"
    Write-Host "ModelName:              $($d.ModelName)"
    Write-Host "ManufacturerName:       $($d.ManufacturerName)"
    Write-Host "ModelNumber:            $($d.ModelNumber)"
    Write-Host "PresentationURL:        $($d.PresentationURL)"
    Write-Host "Services Count:         $($d.Services.Count)"
    foreach ($s in $d.Services) {
        Write-Host "  Service ID: $($s.Id) | Type: $($s.ServiceTypeIdentifier)"
    }
}
