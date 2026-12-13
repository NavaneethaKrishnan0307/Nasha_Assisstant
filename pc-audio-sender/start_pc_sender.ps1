<#
.SYNOPSIS
  Stream PC audio to LoveBot (Mobile 2 test phone or ESP32) over LAN.
.EXAMPLE
  .\start_pc_sender.ps1 -Host "192.168.1.42:8889"   # Mobile 2 receiver
  .\start_pc_sender.ps1 -Host "192.168.1.50"        # ESP32 (port 80)
#>
param(
    [Parameter(Mandatory = $true)][string]$Host,
    [int]$SampleRate = 48000
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
py sender.py --host $Host --sample-rate $SampleRate
