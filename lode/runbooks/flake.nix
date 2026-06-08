{
  description = "cardano-bean runbooks as executable Jupyter (bash-kernel) notebooks";

  # Self-contained from the main flake: the heavy Jupyter stack stays out of the
  # node dev shell. Enter with `make notebook` (see the repo Makefile).
  inputs.flake-utils.url = "github:numtide/flake-utils";
  inputs.nixpkgs.url = "github:nixos/nixpkgs/release-25.05";
  inputs.jupyter.url = "github:kirelagin/jupyter.nix";

  outputs = { self, flake-utils, nixpkgs, jupyter }:
    flake-utils.lib.eachSystem [
      flake-utils.lib.system.aarch64-darwin
      flake-utils.lib.system.x86_64-linux
    ] (system:
      let
        pkgs = nixpkgs.legacyPackages.${system};
        # A bash kernel: each runbook code cell runs shell — `nix develop -c make …`,
        # `cardano-cli …` — exactly the commands the markdown runbooks already carry.
        jupyterlab = jupyter.lib.makeJupyterLab {
          inherit pkgs;
          kernels."bash".kernelspec =
            let py = pkgs.python3.withPackages (pp: [ pp.bash-kernel ]);
            in {
              spec = {
                argv = [ "${py}/bin/python" "-m" "bash_kernel" "-f" "{connection_file}" ];
                display_name = "Bash";
                language = "bash";
              };
            };
        };
      in {
        packages.default = jupyterlab;
        # `make notebook` enters this shell: jupytext keeps lode/runbooks/*.md (the
        # diffable source) paired with *.ipynb; jupyter-lab opens them; jq for cells.
        devShells.default = pkgs.mkShell {
          packages = [ jupyterlab pkgs.python3Packages.jupytext pkgs.jq ];
        };
      });
}
