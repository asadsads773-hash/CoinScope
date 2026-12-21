param([ValidateSet('check','publish','rollback')][string]$Action='check')
$ErrorActionPreference = 'Stop'
$check = @'
set -eu
cd "$HOME/coinscope09/live11"
echo "7e1f8be06906156f627bbf8cf9e667c322d429a977a8f3f8088253b5317ec9a4  release.sha256" | sha256sum -c -
echo "1553008f70103e6e320d44e14eb09fb11ce044a4e56c231dfa8894048a9f7b0b  base.sha256" | sha256sum -c -
sha256sum -c release.sha256
bash -n publish-live11.sh
(cd /srv/coinscope && sha256sum -c "$HOME/coinscope09/live11/base.sha256")
'@
$check = $check.Replace("`r","")
if ($Action -eq 'check') {
    ssh -o BatchMode=yes coinscope $check
} else {
    ssh -tt coinscope "$check`nsudo -v && bash publish-live11.sh $Action"
}
if ($LASTEXITCODE) { throw "Remote $Action failed. Check server output." }
$page = Invoke-WebRequest -Uri 'https://121.43.39.86/quant-real' -UseBasicParsing -TimeoutSec 15
$entry = [regex]::Match($page.Content,'index-[a-zA-Z0-9_-]+\.js').Value
Write-Output "Public entry $entry"
if ($Action -eq 'publish' -and $entry -ne 'index-DUtM-GRc.js') { throw 'Public release mismatch' }
if ($Action -eq 'rollback' -and $entry -ne 'index-BMr4Lqgh.js') { throw 'Public rollback mismatch' }
