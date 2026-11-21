# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0; see LICENSE at the repository root.
#
# The notebook HARNESS shared by every notebooks/<name>.nb/flake.nix: JupyterLab (nbconvert
# included) and a Bash kernel, built the same way as lode/runbooks/flake.nix (kirelagin/jupyter.nix,
# nixpkgs release-25.05, the same flake.lock pins).
#
# What it deliberately does NOT provide: a JDK, libsodium, blst, secp256k1, or any other thing the
# release package needs. The walkthroughs install Java with the OS package manager and run the
# downloaded package, so the kernel's PATH is the host's system directories only, and each
# notebook's first cell asserts that `java` resolves outside /nix/store.
{ pkgs, jupyter }:
let
  py = pkgs.python3.withPackages (pp: [ pp.bash-kernel ]);
  systemPath = "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin";
  jupyterlab = jupyter.lib.makeJupyterLab {
    inherit pkgs;
    kernels."bash".kernelspec.spec = {
      argv = [ "${py}/bin/python" "-m" "bash_kernel" "-f" "{connection_file}" ];
      display_name = "Bash";
      language = "bash";
      # The kernel's bash and every cell see the host, not the Nix shell that started Jupyter.
      env = {
        PATH = systemPath;
        LD_LIBRARY_PATH = "";
        DYLD_LIBRARY_PATH = "";
        DYLD_FALLBACK_LIBRARY_PATH = "";
      };
    };
  };
in
{
  packages.default = jupyterlab;
  apps.default = {
    type = "app";
    program = "${jupyterlab}/bin/jupyter-lab";
  };
  # mkShellNoCC: no compiler toolchain on the shell PATH either; only Jupyter itself.
  devShells.default = pkgs.mkShellNoCC { packages = [ jupyterlab ]; };
}
