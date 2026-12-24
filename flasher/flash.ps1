# baktraq flasher for Windows. Sets up Python's esptool in a private folder next to this script, then runs the flasher.
#   .\flash.ps1 flash firmware.zip            update (keeps Wi-Fi and settings)
#   .\flash.ps1 flash firmware.zip --full     first install
#   .\flash.ps1 flash firmware.zip --dry-run  check only, touches nothing
#   .\flash.ps1 check                         is this the right gadget?
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$venv = Join-Path $here '.venv'
$py = Join-Path $venv 'Scripts\python.exe'

if (-not (Test-Path $py)) {
    $base = $null
    foreach ($try in @(@('py', '-3'), @('python'), @('python3'))) {
        $exe = $try[0]
        if (Get-Command $exe -ErrorAction SilentlyContinue) {
            $rest = @()
            if ($try.Count -gt 1) { $rest = $try[1..($try.Count - 1)] }
            $ok = $false
            try { & $exe @rest -c "import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)" 2>$null; $ok = ($LASTEXITCODE -eq 0) } catch { $ok = $false }
            if ($ok) { $base = $try; break }
        }
    }
    if ($null -eq $base) {
        Write-Host 'Python 3.10 or newer is needed. Install it from https://www.python.org/downloads/ (tick "Add python.exe to PATH"), then run this again.'
        exit 3
    }
    Write-Host 'First run: setting up the flashing tools (about a minute) ...'
    $exe = $base[0]
    $rest = @()
    if ($base.Count -gt 1) { $rest = $base[1..($base.Count - 1)] }
    & $exe @rest -m venv $venv
    if ($LASTEXITCODE -ne 0) { Write-Host 'Could not set up Python tools.'; exit 3 }
    & $py -m pip install --quiet --disable-pip-version-check 'esptool>=5,<6' 'esp-idf-nvs-partition-gen>=0.1,<1'
    if ($LASTEXITCODE -ne 0) {
        Remove-Item -Recurse -Force $venv
        Write-Host 'Could not download esptool. Check the internet connection and run this again.'
        exit 3
    }
}

& $py (Join-Path $here 'baktraq_flash.py') @args
exit $LASTEXITCODE
