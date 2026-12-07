#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Install-test smoke for an UNPACKED Windows node distribution: the PowerShell twin of
# scripts/smoke-distribution.sh (same four checks, same marker lines), driving bin\cardano-bean.cmd
# the way a Windows user does. With -Standalone, steps 1-3 run with no Java reachable at all
# (proving the bundled runtime\ carries them) and the no-Java refusal check is skipped.
#
# usage: scripts\smoke-distribution.ps1 -Dir UNPACKED_DIR -Version EXPECTED_VERSION [-Standalone]
param(
  [Parameter(Mandatory = $true)] [string] $Dir,
  [Parameter(Mandatory = $true)] [string] $Version,
  [switch] $Standalone
)
$ErrorActionPreference = 'Stop'
$Launcher = Join-Path (Resolve-Path $Dir) 'bin\cardano-bean.cmd'

function Fail([string] $Message) { throw "x $Message" }

$StandaloneSaved = $null
if ($Standalone) {
  if (-not (Test-Path -LiteralPath (Join-Path $Dir 'runtime\bin\java.exe') -PathType Leaf)) {
    Fail 'the standalone distribution has no bundled runtime\bin\java.exe'
  }
  Write-Output 'BEAN_SMOKE_STANDALONE_RUNTIME_OK'
  # Prove the bundled runtime carries every step below: hide every system Java first.
  $StandaloneSaved = @{
    BEAN_JAVA = (Get-Item Env:BEAN_JAVA -ErrorAction SilentlyContinue).Value
    JAVA_HOME = (Get-Item Env:JAVA_HOME -ErrorAction SilentlyContinue).Value
    Path      = $env:Path
  }
  Remove-Item Env:BEAN_JAVA -ErrorAction SilentlyContinue
  Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
  $env:Path = "$env:SystemRoot\System32;$env:SystemRoot;$env:SystemRoot\System32\WindowsPowerShell\v1.0"
  if (Get-Command java.exe -ErrorAction SilentlyContinue) { Fail 'the system directories still hold a java.exe' }
}

function Restore-StandaloneEnv {
  if ($null -eq $StandaloneSaved) { return }
  if ($null -eq $StandaloneSaved.BEAN_JAVA) { Remove-Item Env:BEAN_JAVA -ErrorAction SilentlyContinue }
  else { $env:BEAN_JAVA = $StandaloneSaved.BEAN_JAVA }
  if ($null -eq $StandaloneSaved.JAVA_HOME) { Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue }
  else { $env:JAVA_HOME = $StandaloneSaved.JAVA_HOME }
  $env:Path = $StandaloneSaved.Path
}

function Invoke-Bean([string[]] $Arguments) {
  # A native command's stderr arrives as error records; they are output here, not failures.
  $ErrorActionPreference = 'Continue'
  $output = & $Launcher @Arguments 2>&1 | ForEach-Object { "$_" }
  return @{ Code = $LASTEXITCODE; Text = ($output -join "`n") }
}

# 1. --help and --version print the exact version.
$help = Invoke-Bean @('--help')
Write-Output $help.Text
if ($help.Code -ne 0 -or $help.Text -notlike "*cardano-bean node distribution $Version*") { Fail "--help does not print version $Version" }
$ver = Invoke-Bean @('--version')
if ($ver.Text.Trim() -ne "cardano-bean $Version") { Fail "--version printed '$($ver.Text)'" }
Write-Output "BEAN_SMOKE_HELP_OK version=$Version"

# 2. All three bundled DLLs load.
$smoke = Invoke-Bean @('native-smoke')
Write-Output $smoke.Text
if ($smoke.Code -ne 0 -or $smoke.Text -notlike '*NODE_DISTRIBUTION_NATIVE_OK*') { Fail 'native-smoke did not print NODE_DISTRIBUTION_NATIVE_OK' }

# 3. local-n2c serves an AF_UNIX N2C socket; query-tip, a second process, reads the tip over it.
$work = Join-Path ([IO.Path]::GetTempPath()) ("bean-smoke-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Path $work | Out-Null
$socket = Join-Path $work 'n2c.sock'
$log = Join-Path $work 'local-n2c.log'
$server = Start-Process -FilePath $Launcher -ArgumentList @('local-n2c', '--socket', "`"$socket`"", '--magic', '2') `
  -RedirectStandardOutput $log -RedirectStandardError "$log.err" -PassThru -NoNewWindow
try {
  $deadline = (Get-Date).AddSeconds(90)
  while ((Get-Date) -lt $deadline) {
    if ((Test-Path $log) -and (Select-String -Path $log -Pattern 'serving N2C' -Quiet)) { break }
    if ($server.HasExited) { Get-Content $log, "$log.err" -ErrorAction SilentlyContinue; Fail 'local-n2c exited early' }
    Start-Sleep -Milliseconds 500
  }
  Get-Content $log
  if (-not (Select-String -Path $log -Pattern 'serving N2C' -Quiet)) { Get-Content "$log.err"; Fail 'local-n2c did not start within 90 s' }
  $tip = Invoke-Bean @('query-tip', '--socket', $socket, '--magic', '2')
  Write-Output $tip.Text
  if ($tip.Code -ne 0 -or $tip.Text.Trim() -ne 'N2C_TIP origin') { Fail "query-tip over the local-n2c socket returned: $($tip.Text)" }
} finally {
  # cardano-bean.cmd -> powershell -> java: stop the whole tree by the server's pid.
  & taskkill.exe /PID $server.Id /T /F 2>&1 | Out-Null
}
Write-Output 'BEAN_SMOKE_LOCAL_N2C_OK'

if ($Standalone) {
  Restore-StandaloneEnv
  Write-Output "PASS: standalone distribution smoke ($Version)"
  $global:LASTEXITCODE = 0
  exit 0
}

# 4. No Java reachable: BEAN_JAVA/JAVA_HOME unset and a PATH with only the system directories.
$savedPath = $env:Path
try {
  Remove-Item Env:BEAN_JAVA -ErrorAction SilentlyContinue
  Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
  $env:Path = "$env:SystemRoot\System32;$env:SystemRoot;$env:SystemRoot\System32\WindowsPowerShell\v1.0"
  if (Get-Command java.exe -ErrorAction SilentlyContinue) { Fail 'the system directories still hold a java.exe' }
  $none = Invoke-Bean @('native-smoke')
} finally {
  $env:Path = $savedPath
}
Write-Output $none.Text
if ($none.Code -eq 0) { Fail 'the launcher succeeded without any Java' }
if ($none.Text -notlike '*needs Java 25 or newer*' -or $none.Text -notlike '*winget install EclipseAdoptium.Temurin.25.JRE*') {
  Fail "the launcher's no-Java message lacks the install instructions"
}
Write-Output "BEAN_SMOKE_NO_JAVA_OK exit=$($none.Code)"
Write-Output "PASS: distribution smoke ($Version)"
# The last native command (the no-Java launcher) set $LASTEXITCODE to 3 on purpose; the step's
# PowerShell wrapper would report that as the script's exit status.
$global:LASTEXITCODE = 0
exit 0
