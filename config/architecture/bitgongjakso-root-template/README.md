# Bitgongjakso Cardano operations product — provisional root

This copy-materializable scaffold describes a possible future repository root for wallet, relay,
integration, control-plane, and node operations software. It is a checked PKG-06C planning artifact,
not a materializable repository, standalone build, release, or source-cut authority.

Current definite source views include `bean-wallet`, `tx-fuzzer`, `cloud/relay-fly`,
`ops/darwin-2`, passive fork analysis, and already separable operational tools. Seam-dependent relay
and node-tool paths remain explicitly conditional and are absent from the definite materialization
view.

The Gradle settings name only the two current whole-project roots. Their project dependencies have
not yet been converted to immutable zw3rk coordinates, and relay/tool modules do not yet exist.
Therefore this template must not be described as buildable until PKG-13, LEAN-01, LEAN-05, PKG-16D,
and the clean-consumer gates pass.

The manual CI workflow is intentionally read-only, static, and policy-only. All build, check,
publish, release, deploy, and materialize Make targets fail closed. PKG-19B replaces the workflow
after D-12 names the repository, remote, release/security/integration/operations owners, and
protected checks. Nothing here permits publication, deployment, remote creation, credential access,
or live-system changes.

Marker: `NOT_D01B_NOT_CUT_AUTHORITY`.
