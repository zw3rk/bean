{
  description = "Structural zw3rk bean node development shell";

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
            name = "zw3rk-cardano-bean-structural";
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
              printf '%s\n' 'STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED'
            '';
          };
        });
}
