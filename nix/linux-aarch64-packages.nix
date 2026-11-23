# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0; see LICENSE at the repository root.
#
# Flake-output fragment drafting `packages.aarch64-linux.portable-natives`.
# NOT wired into flake.nix yet: sibling platform drafts (x86_64, darwin,
# windows) merge there together, so this file stays disjoint and only
# documents its splice. To wire it, merge the returned set into the flake
# outputs, e.g.:
#
#   linuxAarch64 = import ./nix/linux-aarch64-packages.nix;
#   # ... inside outputs: packages.aarch64-linux =
#   #   (linuxAarch64.packages.aarch64-linux // <sibling platforms>);
#
# or, once sibling drafts land, move the single package line into flake.nix
# directly and retire this file. The package value builds on the configured
# aarch64-linux builder from any host (verified from aarch64-darwin via the
# nix-darwin linux-builder; see linux-aarch64-portable-natives-notes.md). The
# derivation is self-contained: its toolchain is the pinned nixpkgs-22.11
# tarball (glibc 2.35), so the fragment needs no flake inputs.
{ }:

{
  packages.aarch64-linux.portable-natives =
    import ./linux-aarch64-portable-natives.nix { };
}
