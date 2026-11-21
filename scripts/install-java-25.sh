#!/usr/bin/env bash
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
# Install a Java 25 runtime the way a user would, with the OS's own package manager, and make it the
# `java` on PATH. Used by the install-test CI jobs; the commands are the ones the README gives.
#   Debian/Ubuntu: the distribution's openjdk-25-jre-headless when the release has it, otherwise
#                  temurin-25-jre from the Adoptium apt repository (https://adoptium.net).
#   macOS:         Homebrew's openjdk@25 (keg-only, so it is linked onto PATH explicitly).
# Prints `JAVA25=<path to the java executable>` as its last line.
set -euo pipefail
SUDO=
[[ "$(id -u)" == 0 ]] || SUDO=sudo
export DEBIAN_FRONTEND=noninteractive

case "$(uname -s)" in
  Linux)
    $SUDO apt-get update -qq
    if apt-cache show openjdk-25-jre-headless >/dev/null 2>&1 \
      && apt-cache policy openjdk-25-jre-headless | grep -q 'Candidate: [0-9]'; then
      printf '→ the distribution has openjdk-25-jre-headless\n'
      $SUDO apt-get install -y -qq --no-install-recommends openjdk-25-jre-headless
      java=$(ls -d /usr/lib/jvm/java-25-openjdk-*/bin/java | head -n 1)
    else
      printf '→ no openjdk-25 in this release; using the Adoptium apt repository (temurin-25-jre)\n'
      # A host (a CI image, say) may already list the Adoptium repository; a second entry with
      # another signed-by would make apt refuse both.
      if grep -rqs 'packages.adoptium.net' /etc/apt/sources.list /etc/apt/sources.list.d/; then
        printf '→ the Adoptium repository is already configured\n'
      else
        $SUDO apt-get install -y -qq --no-install-recommends ca-certificates curl gnupg
        $SUDO install -d -m 0755 /etc/apt/keyrings
        curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public \
          | gpg --dearmor | $SUDO tee /etc/apt/keyrings/adoptium.gpg >/dev/null
        codename=$(. /etc/os-release && printf '%s' "$VERSION_CODENAME")
        printf 'deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb %s main\n' \
          "$codename" | $SUDO tee /etc/apt/sources.list.d/adoptium.list >/dev/null
      fi
      $SUDO apt-get update -qq
      $SUDO apt-get install -y -qq --no-install-recommends temurin-25-jre
      java=$(ls -d /usr/lib/jvm/temurin-25-jre*/bin/java | head -n 1)
    fi
    # A host with several Java runtimes: make 25 the `java` on PATH, as a user would.
    if command -v update-alternatives >/dev/null 2>&1; then
      $SUDO update-alternatives --set java "$java" >/dev/null 2>&1 || true
    fi
    ;;
  Darwin)
    HOMEBREW_NO_AUTO_UPDATE=1 HOMEBREW_NO_INSTALL_CLEANUP=1 brew install openjdk@25
    java="$(brew --prefix openjdk@25)/bin/java"
    ;;
  *)
    printf '✗ unsupported OS: %s (Windows: winget install EclipseAdoptium.Temurin.25.JRE)\n' "$(uname -s)" >&2
    exit 2
    ;;
esac
[[ -x "$java" ]] || { printf '✗ no java executable at %s\n' "$java" >&2; exit 1; }
"$java" -version
printf 'JAVA25=%s\n' "$java"
