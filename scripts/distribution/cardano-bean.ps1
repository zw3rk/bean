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
# cardano-bean node distribution launcher (Windows). bin\cardano-bean.cmd runs this script; the
# stager substitutes the version. Same subcommands and the same Java lookup as bin/cardano-bean on
# Linux/macOS: $env:BEAN_JAVA, then the bundled standalone runtime\bin\java.exe, then
# $env:JAVA_HOME\bin\java.exe, then java on PATH; Java 25+.
$ErrorActionPreference = 'Stop'
$Version = '@VERSION@'
$MinJava = 25
$Here = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)

function Show-Usage {
  Write-Output "cardano-bean node distribution $Version"
  Write-Output @'
usage:
  cardano-bean --help | --version
  cardano-bean native-smoke
  cardano-bean local-n2c [--socket PATH] [--magic N]
  cardano-bean query-tip --socket PATH [--magic N]
  cardano-bean mithril-download --network NETWORK [--db DIR]
  cardano-bean [run-node] <FullNodeMain arguments...>   (not supported on Windows yet)

Needs Java 25 or newer: %BEAN_JAVA%, else the bundled runtime\bin\java.exe (-standalone),
else %JAVA_HOME%\bin\java.exe, else java on PATH.
JVM options (heap, system properties) go in %BEAN_JAVA_OPTS%, for example BEAN_JAVA_OPTS=-Xmx5g.
local-n2c starts only a temporary AF_UNIX N2C server; it opens no external network connection.
'@
}

function Stop-NoJava([string] $Reason) {
  [Console]::Error.WriteLine("x cardano-bean needs Java $MinJava or newer: $Reason")
  [Console]::Error.WriteLine(@'
Install a Java 25 runtime with your system's package manager, then run cardano-bean again:
  Windows:        winget install EclipseAdoptium.Temurin.25.JRE
  Debian/Ubuntu:  sudo apt install openjdk-25-jre-headless   (or temurin-25-jre from Adoptium)
  macOS:          brew install openjdk@25   (or: brew install --cask temurin@25)
To use a specific runtime, set BEAN_JAVA to its java.exe or JAVA_HOME to its home.
'@)
  exit 3
}

function Find-Java {
  if ($env:BEAN_JAVA) {
    $candidate = $env:BEAN_JAVA; $source = '%BEAN_JAVA%'
  } elseif (Test-Path -LiteralPath (Join-Path $Here 'runtime\bin\java.exe') -PathType Leaf) {
    $candidate = Join-Path $Here 'runtime\bin\java.exe'; $source = 'runtime\bin\java.exe'
  } elseif ($env:JAVA_HOME) {
    $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'; $source = '%JAVA_HOME%\bin\java.exe'
  } else {
    $found = Get-Command java.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $found) { Stop-NoJava 'no Java runtime found (BEAN_JAVA and JAVA_HOME unset, no java on PATH)' }
    $candidate = $found.Source; $source = 'java on PATH'
  }
  if (-not (Test-Path -LiteralPath $candidate -PathType Leaf)) {
    Stop-NoJava "$source is not a file: $candidate"
  }
  $previous = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  $settings = & $candidate -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" }
  $ErrorActionPreference = $previous
  $line = $settings | Where-Object { $_ -match '^\s*java\.specification\.version = ' } | Select-Object -First 1
  if (-not $line) { Stop-NoJava "$source ($candidate) did not report a Java version" }
  $spec = ($line -replace '^\s*java\.specification\.version = ', '').Trim() -replace '^1\.', ''
  $major = 0
  if (-not [int]::TryParse($spec, [ref] $major)) { Stop-NoJava "$source ($candidate) reported version '$spec'" }
  if ($major -lt $MinJava) { Stop-NoJava "$source ($candidate) is Java $major" }
  return $candidate
}

$Rest = @($args)
$Mode = if ($Rest.Count -gt 0) { [string] $Rest[0] } else { '' }
switch ($Mode) {
  { $_ -in '-h', '--help' } { Show-Usage; exit 0 }
  '--version' { Write-Output "cardano-bean $Version"; exit 0 }
  'native-smoke' { $Main = 'com.zw3rk.bean.node.NodeDistributionNativeSmokeMain'; $Rest = @($Rest | Select-Object -Skip 1) }
  'local-n2c' { $Main = 'com.zw3rk.bean.node.localclient.LocalNodeMain'; $Rest = @($Rest | Select-Object -Skip 1) }
  'query-tip' { $Main = 'com.zw3rk.bean.node.localclient.NodeTipQueryMain'; $Rest = @($Rest | Select-Object -Skip 1) }
  'mithril-download' { $Main = 'com.zw3rk.bean.node.SnapshotMain'; $Rest = @($Rest | Select-Object -Skip 1) }
  'run-node' { $Main = 'com.zw3rk.bean.node.FullNodeMain'; $Rest = @($Rest | Select-Object -Skip 1) }
  default { $Main = 'com.zw3rk.bean.node.FullNodeMain' }
}

$Java = Find-Java
$JavaOpts = @()
if ($env:BEAN_JAVA_OPTS) { $JavaOpts = @($env:BEAN_JAVA_OPTS -split '\s+' | Where-Object { $_ }) }
$Native = Join-Path $Here 'lib-native'
# -XX:-UseBASE64Intrinsics: CVE-2026-114938 (HotSpot Base64 intrinsic overflow, x86-64 AVX-512 VBMI).
# Bean decodes Base64 only at startup, from operator files, so this costs nothing measurable; it
# precedes BEAN_JAVA_OPTS, so an operator can re-enable it there. Drop it once the JDK floor is fixed.
& $Java --enable-native-access=ALL-UNNAMED `
  --add-exports=java.base/sun.net.dns=ALL-UNNAMED `
  -XX:-UseBASE64Intrinsics `
  @JavaOpts `
  "-Dcardano.bean.libsodium.path=$(Join-Path $Native 'libsodium.dll')" `
  "-Dcardano.bean.libblst.path=$(Join-Path $Native 'libblst.dll')" `
  "-Dcardano.bean.libsecp256k1.path=$(Join-Path $Native 'libsecp256k1.dll')" `
  -cp "$(Join-Path $Here 'lib')\*" $Main @Rest
exit $LASTEXITCODE
