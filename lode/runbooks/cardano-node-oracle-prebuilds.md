---
type: Runbook
title: "Getting a stock cardano-node oracle — zw3rk Hydra prebuilds (haskell-nix-example)"
date: 2026-07-16
---

# Getting a stock cardano-node oracle (zw3rk Hydra prebuilds)

Several gates cross-check bean against a **stock cardano-node/cardano-cli** oracle: the M3.5 / M4.5
adoption gates, the N2C CLI cross-check (`scripts/n2c-cli-crosscheck.sh`), the devnet
(`scripts/devnet/setup.sh`), the full-chain oracle (`scripts/oracle.sh`), the van-Rossem fork soak,
and the B7 unregistered-return treasury cross-check
([../handoff/2026-07-16-deferred-workstreams.md](../handoff/2026-07-16-deferred-workstreams.md) §3).
None of these need us to *build* cardano-node — IOG's **zw3rk Hydra** publishes prebuilt native
`cardano-node` + `cardano-cli` for every platform, from the **`input-output-hk/haskell-nix-example`**
flake. This is the reproducible, no-local-GHC way to get the oracle binary.

## Two ways to get the binaries

Both yield the *same* artifact (a zip with `cardano-node` + `cardano-cli`); the scripts accept either.

### 1. Nix flake (preferred — content-addressed, cached)

```
# The pinned cardano-tools attribute (a rev of input-output-hk/haskell-nix-example):
TOOLS=$(nix build \
  "github:input-output-hk/haskell-nix-example/7a5a76bc28bfa43c402e82e0c18f6089a3f13324#cardano-tools" \
  --no-link --print-out-paths)
ZIP=$(find "$TOOLS" -type f -name '*.zip' | head -1)
unzip -o "$ZIP" -d /tmp/cardano-tools   # → /tmp/cardano-tools/{cardano-node,cardano-cli}
```

- Substituted from **`cache.zw3rk.com`** (add it as a substituter, or the build runs locally). This is
  the exact ref `scripts/oracle.sh`, `scripts/n2c-cli-crosscheck.sh`, and
  `lode/plan/hardening-implementation-plan.md` already pin (cardano-node **11.0.1**).
- Works on any nix host; `#cardano-tools` resolves to the host's platform automatically.

### 2. Prebuilt zip (for hosts that can't substitute/build — e.g. the soak box)

Every Hydra build exposes its output zip as a direct download. Set `NODE_ZIP_URL` and the scripts skip
nix entirely:

```
# aarch64-darwin example (the shape used by scripts/devnet/setup.sh + scripts/oracle.sh):
NODE_ZIP_URL=https://ci.zw3rk.com/build/1263628/download/1/aarch64-darwin-cardano-node-11.0.1-97036a6.zip
curl -fsSL "$NODE_ZIP_URL" -o /tmp/cardano-tools.zip
unzip -o /tmp/cardano-tools.zip -d /tmp/cardano-tools
```

- The URL shape is `https://ci.zw3rk.com/build/<buildId>/download/1/<platform>-cardano-node-<ver>-<rev>.zip`.
- Platforms are per-build: `aarch64-darwin`, `x86_64-linux`, `x86_64-darwin`, `aarch64-linux`.

## Bumping to a newer build

1. Open the eval page: **`https://ci.zw3rk.com/eval/<evalId>?full=1`** (the current pin is eval **1611**,
   build **1263628** — see `scripts/devnet/setup.sh`).
2. Find your platform's `cardano-node`/`cardano-tools` job, copy its **build id** → the `download/1/…zip`
   URL, and/or bump the `haskell-nix-example` flake **rev** in `CARDANO_TOOLS_REF`.
3. Update the pins in `scripts/oracle.sh`, `scripts/n2c-cli-crosscheck.sh`, `scripts/devnet/setup.sh`
   together (they must agree on the node version for a cross-check to be apples-to-apples).

## Using it as an oracle

- **Full-chain oracle** (query tip / utxo / protocol-parameters / treasury): `scripts/oracle.sh` runs
  the prebuilt node on a full chain DB (`make snapshot` for the DB) exposing a socket, then
  `cardano-cli query …` against `$SOCKET`. This is the shape the **B7** treasury cross-check needs:
  run the oracle on the same preprod chain, cross an epoch boundary that returns a deposit/reward to an
  **unregistered** account, and compare its `query ledger-state` treasury delta to bean's.
- **N2C CLI cross-check**: `scripts/n2c-cli-crosscheck.sh` uses the same `cardano-cli` against bean's
  own socket (M4.x).
- The soak box `aarch64-darwin-1.lan` ([[soak-infra-aarch64-darwin-1]]) has only the cardano-node 8.7.0
  *lib* in its store, no runnable stock node — fetch the prebuilt **aarch64-darwin** zip there (method 2)
  to give it an oracle for B7.
