# Starts the real receiver on Windows, says hello, checks the reply and stops it.
$ErrorActionPreference = 'Stop'
$exe = Join-Path $PWD 'Bridge-Receiver.exe'
$server = Start-Process $exe -PassThru
Start-Sleep -Seconds 3

$client = [Net.Sockets.TcpClient]::new('127.0.0.1', 5000)
$stream = $client.GetStream()
$stream.ReadTimeout = 3000
$stream.Write([byte[]](8, 0, 0, 0, 0, 0, 0), 0, 7)
if ($stream.ReadByte() -ne [byte][char]'N') { throw 'no name reply' }
$length = $stream.ReadByte()
if ($length -lt 1) { throw 'empty PC name' }
"PC name length: $length"
"RAM (working set): $([math]::Round((Get-Process -Id $server.Id).WorkingSet64 / 1MB, 1)) MB"
"Private memory: $([math]::Round((Get-Process -Id $server.Id).PrivateMemorySize64 / 1MB, 1)) MB"
$client.Close()

Start-Process $exe -ArgumentList '--stop' -Wait
if (-not $server.WaitForExit(5000)) { throw 'receiver did not stop' }
'Smoke test passed'
