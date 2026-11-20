# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0; see LICENSE at the repository root.
{
  description = "cardano-bean walkthrough notebook: mithril-sync (harness only: JupyterLab + Bash kernel)";

  # The same inputs and pins as lode/runbooks/flake.nix; the harness is ../harness.nix.
  inputs.flake-utils.url = "github:numtide/flake-utils";
  inputs.nixpkgs.url = "github:nixos/nixpkgs/release-25.05";
  inputs.jupyter.url = "github:kirelagin/jupyter.nix";

  outputs = { self, flake-utils, nixpkgs, jupyter }:
    flake-utils.lib.eachSystem [
      flake-utils.lib.system.aarch64-darwin
      flake-utils.lib.system.x86_64-linux
      flake-utils.lib.system.aarch64-linux
    ] (system: import ../harness.nix {
      pkgs = nixpkgs.legacyPackages.${system};
      inherit jupyter;
    });
}
