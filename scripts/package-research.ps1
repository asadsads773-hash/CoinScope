param([Parameter(Mandatory)][string]$Destination, [switch]$Handoff)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')
$root = [IO.Path]::GetFullPath($Destination, (Get-Location).Path)
if ((Test-Path -LiteralPath $root) -and (Get-ChildItem -LiteralPath $root -Force)) { throw 'Use a new directory' }
function Assert-ResearchQuiescent {
    foreach ($name in @('alpha06','alpha07')) {
        if (!(Test-Path -LiteralPath "output/$name/STOP")) { throw "Missing local STOP in $name" }
    }
    $running=Get-CimInstance Win32_Process | Where-Object {
        $_.Name -match '^python(w)?\.exe$' -and $_.CommandLine -match 'alpha(4_forward|5_paper|6_guard|7_shadow|7_verify|4_engine)\.py'
    }
    if ($running) { throw 'Wait for the local research processes to stop' }
}
if ($Handoff) { Assert-ResearchQuiescent }
New-Item -ItemType Directory -Path $root -Force | Out-Null
py -3.12 -B quant/research_snapshot.py save output "$root/snapshot"
if ($LASTEXITCODE) { throw 'Snapshot failed' }
if ($Handoff) { Assert-ResearchQuiescent }
$files=@('compose.research.yaml','compose.research-ui.yaml','.env.research.example','quant/Dockerfile.research','quant/Dockerfile.research.dockerignore','docs/Alpha04协议.md','docs/RESEARCH_DEPLOYMENT.md','scripts/probe-research.py')
$files+='docs/RESEARCH_RELEASE_09.md'
$files+=Get-ChildItem quant/alpha*.py,quant/research_*.py,scripts/*-research.sh | ForEach-Object { [IO.Path]::GetRelativePath((Get-Location).Path,$_.FullName) }
tar -cf "$root/release.tar" @files
if ($LASTEXITCODE) { throw 'Release failed' }
tar -cf "$root/state.tar" -C "$root/snapshot" .
if ($LASTEXITCODE) { throw 'State archive failed' }
Push-Location $root
try {
    Get-FileHash release.tar,state.tar | ForEach-Object { $_.Hash.ToLower()+'  '+[IO.Path]::GetFileName($_.Path) } | Set-Content SHA256SUMS -Encoding ascii
    if ($Handoff) { New-Item -ItemType File -Path HANDOFF-READY | Out-Null }
} finally { Pop-Location }
