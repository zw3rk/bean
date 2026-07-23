{
  description = "Provisional Bitgongjakso Cardano operations development shell";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs = { nixpkgs, flake-utils, ... }:
    flake-utils.lib.eachDefaultSystem
      (system:
        let
          pkgs = import nixpkgs { inherit system; };
        in
        {
          devShells.default = pkgs.mkShell {
            name = "bitgongjakso-cardano-operations-provisional";
            packages = [
              pkgs.temurin-bin-25
              pkgs.gradle_9
              pkgs.git
              pkgs.gnumake
              pkgs.shellcheck
              pkgs.yamllint
            ];
            shellHook = ''
              export JDK25="${pkgs.temurin-bin-25}"
              printf '%s\n' 'NOT_D01B_NOT_CUT_AUTHORITY'
            '';
          };
        });
}
