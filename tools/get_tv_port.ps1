$finder = New-Object -ComObject "UPnP.UPnPDeviceFinder"
$devices = $finder.FindByType("urn:schemas-upnp-org:device:MediaRenderer:1", 0)
$tv = $devices | Select-Object -First 1
$avt = $tv.Services | Where-Object { $_.Id -like "*AVTransport*" }

# Call GetTransportInfo
$outArgs = $null
$avt.InvokeAction("GetTransportInfo", @([uint32]0), [ref]$outArgs)

# Query active TCP connections to 192.168.0.21
Get-NetTCPConnection -RemoteAddress 192.168.0.21 -ErrorAction SilentlyContinue | Select-Object LocalAddress, LocalPort, RemoteAddress, RemotePort, State
