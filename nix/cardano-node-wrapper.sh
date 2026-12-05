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
# A1 package wrapper (NOT the shim). Installed as bin/cardano-node by
# nix/bean-packages.nix via `substitute`, which replaces the @TOKENS@ below:
#   @BEAN_NODE@  the bean-node store path (BEAN_BIN default: absolute, no PATH lookup)
#   @PYTHON3@    the nix python3 store path (config/topology parsing)
#   @OUT@        this package's store path
# The shim itself is packaged verbatim at ../share/cardano-compat/ (A2 owns its behavior).
export BEAN_BIN="${BEAN_BIN:-@BEAN_NODE@/bin/bean-node}"
export PATH="@PYTHON3@/bin:$PATH"
exec "@OUT@/share/cardano-compat/cardano-node.sh" "$@"
