# USAGE — invocations & arguments

Quick reference so we never re-guess commands. All real work runs in the nix
dev shell; `make` is the entrypoint.

## Dev shell & build

```sh
nix develop                       # JDK 25, Gradle 9, jextract, libsodium-vrf
make                              # task menu (self-documenting)
make build                       # compile all modules
make test                        # unit + property tests (all modules)
make test MODULE=cbor            # restrict to one module
make test-unit MODULE=cbor       # JUnit 5 only
make test-property MODULE=cbor   # jqwik only
make test-watch MODULE=cbor      # TDD loop (continuous)
make verify-rules                # license + trailers + tech-debt + docs gates
make format                      # google-java-format + nixpkgs-fmt
```

Direct Gradle (inside `nix develop -c`): `gradle :cbor:test --tests '*Integer*'`.

## Network config (Preview / Preprod / Mainnet)

```sh
nix develop -c ./scripts/fetch-network-config.sh preview
# -> config/preview/{config,topology,*-genesis}.json   (gitignored)
# magic: preview=2, preprod=1, mainnet=764824073
```

## Git / GitHub

- Remote: `github:angerman/cardano-bean` (private), default branch `master`.
- Commits: no attribution/co-author trailers (enforced by the commit-msg hook).
- **Pushing changes under `.github/workflows/` needs a `workflow`-scoped
  credential.** git's macOS keychain helper may serve a stale `repo`-only PAT
  and the push is rejected. Workaround (gh's token has `workflow` scope):

  ```sh
  git push "https://x-access-token:$(gh auth token)@github.com/angerman/cardano-bean.git" master
  ```

  Ordinary (non-workflow) pushes work with a plain `git push`.

## Tech-debt ritual (rule 7)

`make tech-debt-check` warns at ≥50 commits since the last sweep. After a sweep,
`git rev-list --count HEAD > .tech-debt-baseline` and commit it.
See `lode/runbooks/tech-debt-ritual.md`.

## Forge a block a stock node adopts (M3.5 cross-check)

`make forge-serve` forges as the devnet pool over wall-clock slots and serves
N2N on `:FORGE_PORT`; a stock cardano-node run as a relay peering with it logs
`ChainDB.AddBlockEvent.AddedToCurrentChain` with our forged hash.

```sh
# Empty blocks:
make forge-serve EPOCH_NONCE=<genesis epoch nonce hex>   # POOL_DIR/FORGE_PORT/FORGE_MAGIC overridable

# Non-empty (real tx). Build a signed tx spending utxo1's genesis UTxO:
DEV=devnet; CLI="$DEV/bin/cardano-cli"; M=42
ADDR=$(nix develop -c $CLI address build \
        --payment-verification-key-file $DEV/data/utxo-keys/utxo1/utxo.vkey --testnet-magic $M)
# genesis TxIn: query a running node once (scripts/devnet/run.sh in another shell):
nix develop -c $CLI query utxo --address $ADDR --testnet-magic $M --socket-path $DEV/node.sock
nix develop -c $CLI conway transaction build-raw --tx-in <TxIn>#0 \
        --tx-out "$ADDR+<amount-200000>" --fee 200000 --invalid-hereafter 99999999 --out-file $DEV/tx.raw
nix develop -c $CLI conway transaction sign --tx-body-file $DEV/tx.raw \
        --signing-key-file $DEV/data/utxo-keys/utxo1/utxo.skey --testnet-magic $M --out-file $DEV/tx.signed
grep -oE '[0-9a-f]{64,}' $DEV/tx.signed | head -1 > $DEV/tx1.hex      # the cborHex (avoids the nix banner)
make forge-serve EPOCH_NONCE=<nonce> TX_FILE=$DEV/tx1.hex
# the relay node adopts the non-empty block; `query utxo` on it shows the input spent.
```

Devnet integration tests (nonce known): `gradle :node-app:integrationTest
-Ddevnet.epoch.nonce=<hex>` (the offline forge/key ITs run without a live node).

## Snapshot bootstrap + Mithril verification (ADR-0013 track 1)

```bash
# Fetch a certified Conway snapshot (persists ancillary.vkey + best-effort the manifest):
nix develop -c make snapshot NETWORK=preview

# Run the full node from a snapshot. If db/<net>/db/ancillary_manifest.json + ancillary.vkey are
# present, bean verifies the ancillary Ed25519 signature over the loaded state/tables — FAIL-CLOSED
# (a bad/absent signature aborts the boot). If no manifest is present it boots with a loud
# "unverified" warning. FullNodeMain flags (via -PnodeArgs= or `make node`):
#   --snapshot <dir|state>          the Conway snapshot (dir with state+tables, or the state file)
#   --insecure-snapshot             skip verification (devnets / hand-built snapshots); also
#                                   BEAN_INSECURE_SNAPSHOT=1
#   --mithril-ancillary-vkey <path> override the ancillary verification key location
#   --peers host:port,host:port     follow MULTIPLE peers (MultiPeerFollower + bean fork choice)
#   --ledger-peers <N>              P2P: curate the follow set = --peers roots + N stake-weighted,
#                                   DNS-resolved ledger-pool relays (needs --snapshot). 0 ⇒ off.
#                                   With this on, the follow set is re-sampled LIVE every 60s
#                                   (ledger-peer churn) — watch "[multipeer] churn: +N -M" in the log.
nix develop -c make node NETWORK=preview SNAPSHOT=db/preview/db/ledger/<slot>

# Extra FullNodeMain flags not exposed as make vars go through NODE_EXTRA_ARGS (space-separated),
# e.g. exercise live ledger-peer churn against the network (6 peers, skip Mithril verify):
NODE_EXTRA_ARGS="--ledger-peers 6 --insecure-snapshot" nix develop -c make node NETWORK=preview
```

### History truncation (configurable, ADR-0020)

`Main` (follow) and `FullNodeMain` take `--history-retention <spec>` to bound the on-disk
block store; omitted ⇒ archival (keep the full settled chain — the default). The store is a
directory of `seg-NNNNNNNN.dat` segments; pruning unlinks whole segments below the horizon
(O(1), no rewrite). `--immutable-chunk <spec>` sets the segment size.

```sh
# retention units: months|days|hours|epochs|slots ; bare number (no unit) rejected
--history-retention none          # archival (default)
--history-retention 14d           # keep ~14 days; GC older
--history-retention 3mo / 48h / 2epochs / 21600slots
# chunk size (default: 512MB byte budget that also breaks at the epoch boundary)
--immutable-chunk 256MB / 1GB / 1epoch / 21600slots / 6h

NODE_EXTRA_ARGS="--history-retention 14d --immutable-chunk 256MB" \
  nix develop -c make node NETWORK=preview SNAPSHOT=db/preview/db/ledger/<slot>
```

Notes: the window is frontier-relative (prunes during catch-up too) and rounds up to a
segment boundary (whole-segment GC). A legacy single-file `db/<net>/immutable` migrates to
the chunked layout on first start. The pruner never prunes at/above the latest ledger
checkpoint, so a restart's resume point is always retained.

## Light fan-out relay (#58 — bean's datacenter amplifier)

Follow ONE upstream (a NAT'd bean producer over its WireGuard link) and fan its chain out
to public peers from a datacenter host. No ledger, no validation, no block production →
**no native crypto** (trivial Linux packaging). Replaces the per-port socat/SSH forwarder:
bean uploads each block once, the relay serves N peers from a fast uplink, and the relay
logs **real peer IPs**. Design: `lode/research/networking/light-relay-design.md`;
deploy: `lode/plan/light-relay-build-handoff.md`.

```bash
# make target (required: RELAY_UPSTREAM=<bean-host:port>):
nix develop -c make relay NETWORK=preview RELAY_UPSTREAM=10.2.0.4:3001 RELAY_LISTEN=3001

# or directly (RelayMain via the dispatcher or the gradle task):
nix develop -c gradle :node-app:relay \
  -PrelayArgs="--network preview --upstream 10.2.0.4:3001 --listen 3001"
nix develop -c gradle :node-app:run \
  --args="--relay-mode --network preview --upstream 10.2.0.4:3001 --listen 3001"
```

RelayMain flags:
- `--network <preview|preprod|mainnet>`  derives magic + k (Preview 432, else 2160)
- `--upstream <host:port>`               dial mode (topology ii): the bean producer to follow
- `--upstream-listen <port>`             listen mode (topology i, #58): the NAT'd producer dials IN
                                         here and serves its chain back (no tunnel). XOR --upstream.
- `--pool-cold-vkey <hex>`               (listen mode, required) the pool cold vkey (64 hex) the relay
                                         authenticates the dialing producer against (option (1) auth)
- `--swarm`                              (#58 W8) join the fly diffusion swarm: discover the app's other
                                         machines via `<FLY_APP_NAME>.internal`, HEADER-only-follow them,
                                         and pull bodies on demand (additive; works with/without an
                                         upstream — a pure-`--swarm` machine fans out peers' chain only)
- `--listen <port>`                      public fan-out port (default 3001)
- `--window-headers <n>`                 header-window cap (default k + 600)
- `--body-cache-blocks <n>`              RAM body-cache cap when --body-store mem (default = window)
- `--body-store mem|disk`                where block bodies live (default mem = RAM, disk-free;
                                         disk = off-heap segment files, for mainnet/constrained hosts)
- `--body-dir <path>`                    disk body-store dir (default db/relay-bodies; fly: /data/bodies)
- `--tx-buffer <n>`                      inbound-tx forward buffer (default 1024; 0 = chain only)
- `--reconnect-backoff-ms <n>`           re-dial backoff after an upstream drop (default 5000)

Topology (i) — the NAT'd producer dials the relay (no WireGuard). Mint the relay-auth credential
ONCE, offline, where the pool cold key lives (the cold key signs a dedicated relay-auth key, then
stays offline; rotation bumps the counter, no relay redeploy):

```sh
# Offline ceremony (full runbook: lode/runbooks/relay-auth-keygen.md). Reads the pool cold signing
# key FROM A FILE (cardano cold.skey envelope or raw hex — secret never on the command line) and
# prints the relay-auth secret (→ producer --relay-auth-skey), the cert (→ producer
# --relay-auth-cert), and the pool cold vkey (→ relay --pool-cold-vkey).
nix develop -c gradle :node-app:relayAuthKeygen -PkeygenArgs="/path/to/cold.skey [counter]"
```

The relay runs with `--upstream-listen <port> --pool-cold-vkey <poolColdVKeyHex>` (the cold vkey is
public/on-chain). The producer (the full node) dials its relays — pipe the keygen's
`relay-auth-secret-hex` / `relay-auth-cert-hex` into files and pass:

```sh
# producer side (FullNodeMain): dial the relays from behind NAT and serve our chain over each.
nix develop -c gradle :node-app:fullNode -PfullNodeArgs="--network preview \
  --relay relay1.example:3001,relay2.example:3001 \
  --relay-auth-skey keys/relay-auth.skey --relay-auth-cert keys/relay-auth.cert"
```

See `lode/plan/light-relay-roadmap.md` W1.

## Network-fork CLI (`fork-scan` / `am-i-forked` / `diverge`, `NetworkForkMain`)

`fork-scan`/`am-i-forked` are ACTIVE, self-contained fork checks — no external oracle. Reuses
`RelayFleetHealthMain`'s probe (handshake + one ChainSync `findIntersect`) + fork detection;
`<target>` is always `<net>:<host>:<port>:<magic>` (e.g. `preview:relay1.example:3001:2`).

```sh
# fork-scan: probe N nodes, print a compact table, flag same-blockNo/different-hash forks.
# Exit codes: 0 = no fork, 2 = usage error (no targets), 3 = fork detected.
nix develop -c make net-fork-scan NET_ARGS="preview:host1:3001:2 preview:host2:3001:2"
# … or directly via gradle:
nix develop -c gradle :node-app:networkFork \
  -PnetArgs="fork-scan --timeout 4000 --region scan preview:host1:3001:2 preview:host2:3001:2"

# am-i-forked: is OUR producer's tip on the branch the network holds, or forging ahead on a
# private fork (the leios-512 signature)? Exit codes: 0 = AGREED/BEHIND, 1 = UNKNOWN, 3 = FORKED/AHEAD.
nix develop -c make am-i-forked NET_ARGS="--producer leios:darwin-2:3003:164 leios:ref1:3003:164 leios:ref2:3003:164"
# … or directly via gradle:
nix develop -c gradle :node-app:networkFork \
  -PnetArgs="am-i-forked --producer leios:darwin-2:3003:164 leios:ref1:3003:164"
```

`--timeout <ms>` (default 4000) and `--region <label>` (default `scan`) are optional on both
subcommands. `classifyProducer` (the pure verdict function behind `am-i-forked`) is unit-tested in
`NetworkForkMainTest` — AGREED / FORKED / AHEAD / BEHIND / UNKNOWN, plus FORKED-takes-precedence
cases.

`diverge` is PASSIVE — it fetches the sentry fleet's `/v1/chain` fork-oracle window
(`SentryChainClient`) and answers WHERE two competing tips split from a common ancestor and WHY (a
same-slot VRF collision vs a propagation/height race). No gradle make target yet — invoke directly:

```sh
# explicit mode: analyse a specific pair of competing hashes (e.g. from fork-scan's output).
nix develop -c gradle :node-app:networkFork \
  -PnetArgs="diverge --net preview --minutes 30 --a <hashA> --b <hashB>"

# auto mode: scan the whole window for off-spine competitors, report one divergence per branch.
nix develop -c gradle :node-app:networkFork -PnetArgs="diverge --net preview --minutes 30"

# override the oracle endpoint/auth (defaults: https://sentry-api.kalxas.com, env
# SENTRY_API_BASIC_AUTH else the kalxas:beta beta-gate literal):
nix develop -c gradle :node-app:networkFork \
  -PnetArgs="diverge --net preview --api-base https://sentry-api.kalxas.com --auth 'Basic …'"
```

`--minutes <1..360>` (default 30) sets the oracle window. Exit codes: 0 always on a successful fetch
(a report, not a gate — prints "no forks" / "no common ancestor" rather than failing), 2 on a usage
error, 1 if the `/v1/chain` fetch itself fails (`SentryChainException`, printed to stderr, no stack
trace). The pure core — `DivergenceAnalyzer.analyze`/`analyzeAll`/`offSpineTips` plus the
`BranchInfo`/`Divergence`/`BattleKind` types (`com.zw3rk.bean.node.forkoracle`) — is
unit-tested in `DivergenceAnalyzerTest` on hand-crafted `ChainDag` fixtures, no network I/O.

## N2N wire-native forge-adoption oracle (`forgeAdoptionN2n`, `N2NAdoptionMain`)

Answers "did the network adopt the block we forged?" **purely over N2N ChainSync — no external
indexer** (Koios/KleioScan/sentry). The primitive is `findIntersect`: offering a peer the forged
block's own point `[slot, hash]` is a **membership query** — it replies `IntersectFound` iff that
block is on its selected chain, and the reply's tip gives the burial depth. Reuses
`RelayFleetHealthMain.probe` unchanged (offer the block's point instead of our tip). This is the
wire-native replacement for the HTTP `ForgeAdoptionOracle`s; it asks live consensus nodes their
*current selected chain* in real time (works on leios where KleioScan is flaky, and is not our own
fork-prone `ChainDb`).

Trust = **honest-majority-of-the-peer-set**: the verdict is a quorum over independent peers. Quorum
= the IOG upstream (`NetworkTarget.resolve`, always) + any repeatable `--peer net:host:port:magic`.
**Use full-history peers** for `--peer` (real SPO relays / cardano-nodes): a live probe showed
bean's own relay is **windowed / non-archival** — it cannot see settled blocks below its window, so
it only drags deep-block verdicts to `UNKNOWN` and is never a default. The producer's own address is
also never a default (a stranded producer calls its own private fork canonical). It is a **SHADOW** —
writes `forge-adoption-n2n-<net>.csv` alongside, never overwriting, the authoritative CSV; the
shadow→primary flip in `forge-plots.R` stays owner-gated.

```bash
# leios, default quorum = the full-history IOG upstream; writes forge-adoption-n2n-leios.csv.
nix develop -c gradle :node-app:forgeAdoptionN2n \
  -Pn2nArgs="--network leios --metrics forge-metrics-leios.csv --verbose"

# widen the quorum with a real full-history SPO relay, and just print the summary:
nix develop -c gradle :node-app:forgeAdoptionN2n \
  -Pn2nArgs="--network preprod --peer preprod:<spo-relay>:3001:1 --dry-run"
```

Verdict rules (asymmetric fail-soft — **never a false ORPHANED**, per `AdoptionStatus`): `ADOPTED`
when a majority of reachable peers hold the block ≥ `--min-confirmations` deep (default 3);
`ORPHANED` when a majority moved ≥ `--orphan-gap` blocks past its height *without* it **and not one
peer still holds it** (a lone holder vetoes the orphan) **and** the block is within
`--orphan-max-depth` of the peer's tip (default 2160 = k — beyond that a possibly-windowed peer's
miss is uninformative, and nothing past k can be orphaned, so it is never read as one); else
`UNKNOWN` (split votes, not-seen-yet, found-but-shallow, not-found-but-too-deep, or fewer than
`--min-peers` witnesses). Driven through the SAME `ForgeAdoptionAuthoritative.refresh` merge
(idempotent terminal verdicts, slot-settle window, two-strike ORPHANED) as every other oracle, so
only the recent non-terminal tail is probed each run. Hooked fail-soft into
`scripts/regen-forge-pdfs.sh` (never breaks the authoritative regen). **Live-proven** on leios: 3
settled blocks → `ADOPTED`, a bogus hash → provisional orphan, against the IOG upstream. Pure
`N2NAdoptionOracle.classify` + `resolvePeers` are unit-tested (`N2NAdoptionOracleTest` 15,
`N2NAdoptionMainTest` 3), no network I/O.

## Standalone node operator tools

The Bitgongjakso-owned operator utilities are available through the `node-ops-tools` Gradle aliases
and the installed `node-ops-tools <command> [args]` dispatcher. Build the standalone distribution
with `nix develop -c gradle :node-ops-tools:installDist`; run its generated launcher with `--help` to
list the available commands.

An installed launcher resolves every relative input or output path from the caller working directory.
Run it from the intended data directory or pass absolute paths. The preserved Gradle aliases keep
their historical task behavior; aliases with
`workingDir = rootProject.projectDir` continue to resolve relative paths from the repository root.
The installed launcher also retains the operator tools' 2 GiB maximum heap and native-access JVM
settings.

The final facade-backed tools use these installed commands and preserved Gradle aliases:

| Installed command | Gradle alias |
|---|---|
| `checkpoint-soak` | `:node-ops-tools:ledgerCheckpointRealDbSoak` |
| `eta-refold` | `:node-ops-tools:etaRefold` |
| `v2ctx-rca` | `:node-ops-tools:v2CtxRca` |
| `genesis-sync-probe` | `:node-ops-tools:genesisSyncProbe` |

For `eta-refold` and `v2ctx-rca`, the Gradle aliases explicitly retain
`workingDir = rootProject.projectDir`; their relative paths therefore start at the repository root.
The installed dispatcher does not impose that override: like every installed command above, it
resolves relative paths from the caller working directory.

## N2C staking-query byte-exact cross-check (#98 / I6)

Prove bean's nine N2C LocalStateQuery staking encoders are byte-identical to a stock cardano-node.
Full procedure + memory-safety caveats: `lode/runbooks/staking-crosscheck.md`.

```sh
# Offline self-tests — no stock node, no snapshot (CI-safe):
nix develop -c gradle --no-daemon :node-app:test \
  --tests 'com.zw3rk.bean.node.localclient.StakingQuerySpecGoldenTest'         # spec-derived goldens (5)
nix develop -c gradle --no-daemon :node-app:integrationTest \
  --tests 'com.zw3rk.bean.node.localclient.StakingQueryLoopbackIT'             # capture-tool round-trip (bean vs bean)

# Capture goldens from a node socket (a stock cardano-node oracle, OR a running bean):
#   --socket <path>  --out <dir>  [--magic 2] [--era 6] [--creds K:hex,S:hex,…] [--pools hex,…] [--max-pools 8]
# Pool ids default to the first --max-pools from GetStakePools; creds default to the empty set.
nix develop -c gradle --no-daemon :node-ops-tools:captureStakingQueries \
  -PcaptureArgs="--socket /tmp/oracle.socket --out /tmp/staking-goldens --magic 2 --creds K:<hex28>"
# Output: getStakePools.cbor/.hex, getFilteredDelegationsAndRewardAccounts.*, getStakeDelegDeposits.*,
#         getFilteredVoteDelegatees.*, getStakePoolParams.*, getPoolState.*, getStakeSnapshots.*,
#         getStakeDistribution2.*, getProposals.* + manifest.txt (the exact era/cred/pool args used).

# Offline byte-exact golden comparison — bean's PRODUCTION encoder over the SAME snapshot state vs
# the captured stock-node goldens (skips unless both -D props are set):
nix develop -c gradle --no-daemon :node-app:integrationTest \
  --tests 'com.zw3rk.bean.node.localclient.StakingQueryGoldenCrossCheckIT' \
  -Dstaking.crosscheck.state=$PWD/db/preview/db/ledger/<slot>/state \
  -Dstaking.crosscheck.goldens=/tmp/staking-goldens \
  -Dstaking.crosscheck.networkId=0       # 0 testnet (default), 1 mainnet
```

The one-time stock-node capture (`make oracle` then `captureStakingQueries`) is the only step that
needs a real cardano-node + its several GB of RAM — run only when the host has headroom, never kill
the live node. Everything else (spec goldens, loopback, the offline comparison) runs with no node.

## cardanoscan-compat differential (`make scan-diff`, ADR-0033)

```bash
# Cross-check bean's cardanoscan-compat surface (the CardanoscanHttpServer, default port 1444)
# against the real cardanoscan.io, in the spirit of `make pluc-diff` / `make onchain-diff`. It curls
# bean's /api/v1/{block,transaction,pool,asset} + the cardanoscan equivalent and diffs the
# NON-STUBBED top-level structural fields. Stubbed fields are EXCLUDED — the exclusion set is read
# live from bean's own registry at /api/v1/_meta/stubs (ScanStubs), so the two never drift.
# Needs a running bean-index cardanoscan server:
nix develop -c make index-serve INDEX_ARGS="--immutabledb=db/preview/db/immutable --cardanoscan-port=1444"

# Self-check only (oracle skipped — no apiKey needed). Verifies bean serves each entity as a JSON
# object + honors the stub-null contract. Entities are auto-discovered from bean (block/latest → a
# block hash + its first tx; pool/list → a pool id). Exit 0 = shapes ok.
nix develop -c make scan-diff                            # bean at http://127.0.0.1:1444
nix develop -c make scan-diff SCAN_BEAN_BASE=http://host:1444

# + the LIVE cardanoscan oracle (needs an apiKey). Diffs non-stubbed fields; exit 1 on a mismatch
# (a non-stubbed cardanoscan field bean fails to mirror). bean's extra enrichment fields
# (poolIdHex, marginRatio, absSlot, slotLeaderHash, …) are reported informationally, not a failure.
SCAN_ORACLE_KEY=<apiKey> SCAN_ORACLE_BASE=https://api.cardanoscan.io \
  nix develop -c make scan-diff

# Pin the entities (else discovered from bean); cardanoscan pool DETAIL is /api/v1/pool/stats,
# overridable via SCAN_ORACLE_POOL_PATH (defaulted for you); asset leg is opt-in via SCAN_ASSET_ID.
SCAN_ORACLE_KEY=<apiKey> SCAN_BLOCK_HASH=<hex> SCAN_TX_HASH=<hex> \
  SCAN_POOL_ID=pool1… SCAN_ASSET_ID=<policyHex+nameHex> nix develop -c make scan-diff
```

Opt-in dev/verification target (network + a running server), NOT a CI gate. All env selectors flow
through to `scripts/scan-diff.sh` (see its header for the full list). Exit: 0 ok · 1 mismatch/route
error · 2 usage/missing tool.

## cardanoscan-compat broad-sample sweep (`make scan-sweep`)

```bash
# The PROBABILISTIC counterpart to scan-diff: where scan-diff hand-picks ~4 entities, scan-sweep
# SAMPLES a large, diverse set of live entities across eras + feature combos and diffs each vs the
# oracle on the NON-stubbed fields — the `make onchain-diff SAMPLE=N` of the cardanoscan surface.
# It walks N block heights (random below the tip, or every-Kth with SWEEP_STRIDE), harvests each
# block's transactions + slot-leader pool, and from each tx its assets (mint + output tokens) and
# reward accounts, then diffs blocks/transactions/pools/assets/reward-accounts. Same stub-mask reuse
# (/api/v1/_meta/stubs) and SCAN_ORACLE_KEY/BASE contract as scan-diff. Needs `make index-serve`.

# Self-check only (no apiKey): validates bean's OWN shape over the whole sample — every sampled
# entity serves a JSON object carrying its identity field. Reports a per-kind + total pass-rate.
nix develop -c make scan-sweep                                  # 20 random heights, bean at :1444
nix develop -c make scan-sweep SWEEP_BLOCKS=50 SWEEP_SEED=42    # reproducible via the seed
nix develop -c make scan-sweep SWEEP_BLOCKS=50 SWEEP_STRIDE=1000  # every-1000th height from the tip

# + the LIVE cardanoscan oracle: diffs identically-named, non-stubbed, scalar top-level fields (and
# flags any non-stubbed oracle field bean lacks). Prints `sampled=N matched=M pass-rate=X%` + up to
# SWEEP_MAX_DIVERGENCES rows `<kind> <selector> · <field>: bean=… oracle=…`, and writes each diverging
# entity as a candidate golden fixture under bean-index/src/test/resources/scan-golden/oracle/
# (scan-capture.sh format, provenance "oracle-divergence" — a ready bug artifact / future vector).
SCAN_ORACLE_KEY=<apiKey> SCAN_ORACLE_BASE=https://api.cardanoscan.io \
  nix develop -c make scan-sweep SWEEP_BLOCKS=100

# Sampling knobs (all env, all optional): SWEEP_BLOCKS (20) · SWEEP_STRIDE (unset⇒random) ·
# SWEEP_SEED (epoch secs) · SWEEP_TX_PER_BLOCK (3) · SWEEP_POOLS (5) · SWEEP_ASSETS (10) ·
# SWEEP_ACCOUNTS (10) · SWEEP_MIN_HEIGHT (1) · SWEEP_MAX_DIVERGENCES (20) · SWEEP_EMIT_GOLDEN
# (1 in oracle mode) · OUT_DIR (scan-golden/oracle). Exit: 0 all agreed · 1 divergence/shape failure ·
# 2 usage/missing tool/bean unreachable.
```

Opt-in soak (network + a running bean + an apiKey), NOT a CI gate — mirror `make onchain-diff`.

## bean-sentry — lightweight network-capture agent

```bash
# Run the edge capture agent (lode/plan/bean-sentry-design.md). It dials the configured
# peers as InitiatorAndResponder, captures the txs they push + the headers/blocks they
# serve, spools durably, and writes captured events to <out.dir>/events.jsonl (one JSON
# object per line) + raw tx/block CBOR under <out.dir>/raw/. NO ledger, NO chain DB.
cp config/sentry.properties.example config/sentry.properties   # then edit peers/network
nix develop -c make sentry                                     # uses config/sentry.properties

# Quick run with no config file (overrides forwarded via -Dsentry.<key>):
nix develop -c make sentry NETWORK=preview SENTRY_PEERS=preview-node.world.dev.cardano.org:30002

# Watch the live capture stream:
tail -f sentry-data/out/events.jsonl

# Capture profiles (profile= in the config): light-body (default; tx ids+bodies, headers+
# first-peer bodies) or light-id (ids + headers only, cheapest). compute.txid=true computes
# the Cardano txid at the edge (default off — the central enricher recomputes it from raw bytes).
```

## bean-sentry-ingest — central collector

```bash
# Run the central ingest collector (lode/plan/bean-sentry-infrastructure.md §2). It receives
# batched observations from edge agents over HTTP, dedupes by event_id, stores raw tx/block
# CBOR under <data>/raw/<kind>/<sha>.cbor and decoded metadata as one JSON object per line in
# <data>/events.jsonl. Plain HTTP — put caddy/nginx in front for TLS/mTLS on the central box.
cp config/sentry-ingest.properties.example config/sentry-ingest.properties   # then edit
nix develop -c make sentry-ingest INGEST_PORT=8666 INGEST_DATA=sentry-ingest-data
curl -s localhost:8666/v1/health    # {"status":"ok","batches":N,"events":N,"raw":N,"deduped":N}

# Point an edge agent at it: set collector.url in the sentry config (else it writes locally).
nix develop -c make sentry SENTRY_PEERS=<relay:port> NETWORK=preview \
  COLLECTOR_URL=http://localhost:8666
```

## bean-sentry-enricher — structural decode (block tx-ids + txids)

```bash
# Decode the raw blocks/txs the ingest captured (work the lightweight edge defers): emits
# <out>/block_contents.jsonl (block_hash → tx_ids, tx_count) and <out>/tx_identity.jsonl
# (tx_cbor_sha256 → real Cardano txid). Incremental + idempotent (a processed.txt ledger).
cp config/sentry-enricher.properties.example config/sentry-enricher.properties   # then edit
nix develop -c make sentry-enricher ENRICHER_DATA=sentry-ingest-data ENRICHER_OUT=sentry-enriched

# One-shot backfill (process everything once, then exit):
nix develop -c make sentry-enricher ENRICHER_DATA=sentry-ingest-data ENRICHER_OUT=sentry-enriched \
  ENRICHER_INTERVAL=0
```

## CNT/DEX export (`CntDexExportMain` → Kalxas ClickHouse)

```bash
# Materializes sentry.cnt_asset (+ cnt_asset_metadata, DEX pool/swap rows) as ClickHouse JSONEachRow.
# Source selection (ADR-0039, Track B4 flipped): RocksDB is the PRIMARY, DEFAULT index source; the LSM
# (--off-heap-index) is the explicit, reversible FALLBACK + byte-identical oracle. The two are mutually
# exclusive. The production wrapper scripts/cip26-cnt-reload.sh DEFAULTS to RocksDB and reverts to the
# LSM with one signal (BEAN_EXPORT_SOURCE=lsm, --source=lsm, or passing --off-heap-index). The binary
# keeps both flags neutral (no guessed default RocksDB dir — it is deployment-specific; the ops scripts
# own the default). --sundae-v3-fast-backfill stays LSM-only (see the DEX backfill helpers).
#
#   --rocksdb-index=<primary current dir>   read the live serving node's RocksDB store, e.g.
#                                           /srv/bean-index/rocksdb/<net>/current
#   --rocksdb-read-mode=secondary|readonly|checkpoint
#                                           secondary (default) tails the live writer with NO lock
#                                           contention (openAsSecondary + tryCatchUpWithPrimary),
#                                           near-zero extra disk; readonly is a one-shot static snapshot;
#                                           checkpoint opens a FROZEN Checkpoint snapshot dir read-only
#   --rocksdb-secondary-dir=<scratch>       secondary info-log dir (default: a temp dir, auto-removed)
#   --rocksdb-checkpoint-dir=<snapshot>     with --rocksdb-read-mode=checkpoint: the frozen checkpoint
#                                           dir to read (created by the node's POST /admin/rocksdb/
#                                           checkpoint trigger); do not also pass --rocksdb-index
#   --off-heap-index=<dir>                  the LSM fallback (default /srv/bean-index/fg/<net>-lsm-idx)
#
# The RocksDB CNT emit reads the maintained ASSET_HOLDER_COUNT / ASSET_SUPPLY / ASSET_FIRST_MINT
# projections directly — no holder-count sort-merge, no 487 GB LSM. Requires a store built through
# finishSettledBackfill (a from-genesis --backend=rocksdb node); it refuses (falls back) otherwise.
#
# CNT-only export from the live node's RocksDB store (secondary mode, capped block cache):
BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256 nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --cnt-only \
    --rocksdb-index=/srv/bean-index/rocksdb/mainnet/current --rocksdb-read-mode=secondary \
    --cip26-dir=<registry> --out-dir=<out>"
# Fallback (LSM oracle): swap --rocksdb-index... for --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx
#
# FOLD-FREE CNT+metadata export (#96): with --cnt-only --token-metadata against a RocksDB store built
# with CIP-25 capture (schema v6 ASSET_CIP25 CF; any from-genesis --backend=rocksdb node), CIP-25 is
# read straight from the CF and NO --immutabledb is needed — the ~2h swap-inducing metadata fold is
# gone. (DEX still needs --immutabledb; "fold-free" is scoped to CNT+metadata.)
BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB=256 nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --cnt-only --token-metadata \
    --rocksdb-index=/srv/bean-index/rocksdb/mainnet/current --rocksdb-read-mode=secondary \
    --cip26-dir=<registry> --out-dir=<out>"
# If the store predates CIP-25 capture (ASSET_CIP25 not current), the run fails fast with an actionable
# message. Populate the CF once (one ImmutableDB fold, not a full 46 GB rebuild) via Cip25BackfillMain —
# run it as a maintenance step on the PRIMARY (it writes; not concurrent with live follow):
nix develop -c gradle :bean-index:cip25Backfill \
  -Pcip25BackfillArgs="--rocksdb-index=/srv/bean-index/rocksdb/mainnet/current \
    --immutabledb=/srv/bean-index/immutable/mainnet"

# Tip-aligned frozen-tip diff (ADR-0039 §5.2, B3 option (a)). The node freezes a checkpoint on its
# LIVE writer handle (only the primary can capture the current tip — a secondary snapshot is
# flush-bounded); the export opens the frozen dir read-only and diffs it against the LSM at that tip.
# Enable the trigger by starting the node with --backend=rocksdb --rocksdb-checkpoint-admin-port=<port>
# (off by default) and optionally --rocksdb-checkpoint-dir=<base>. Then:
curl -sS -XPOST 'http://127.0.0.1:9099/admin/rocksdb/checkpoint?name=b3-diff'   # → {"dir":"<checkpoint>",...}
scripts/cntdex-rocksdb-vs-lsm-diff.sh --network=mainnet \
  --checkpoint-dir=<checkpoint dir from the POST> \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --cip26-dir=<registry> --lsm-tip-slot=<LSM build tip>
# Reports per-table IDENTICAL/DIVERGED; for cnt_asset splits rocks-only rows into SETTLED (real
# divergence) vs TAIL (benign catch-up). A diff is a CONSISTENCY check (both are our own backends),
# not a correctness proof — adjudicate any SETTLED divergence with a node self-check / Koios / cardanoscan.
```

## bean-sentry analytics (ClickHouse)

```bash
# The ingest/enricher JSONL loads straight into ClickHouse (config/sentry-clickhouse/):
#   schema.sql  — sentry.events (+ tx_id_seen / block_header_seen views), block_contents, tx_identity
#   load.sh     — applies the schema + loads the JSONL via FORMAT JSONEachRow
#   queries.sql — example diffusion (first-seen, p50/p90/p99 spread) + fork (competing tips) queries
config/sentry-clickhouse/load.sh sentry-ingest-data sentry-enriched
clickhouse-client --query "SELECT tx_id, count(DISTINCT sensor_id) s FROM sentry.tx_id_seen GROUP BY tx_id ORDER BY s DESC LIMIT 5"
```

## bean-sentry-forktracker — chain splits & rollbacks

```bash
# Replay the ingest's event feed into a block DAG and surface forks (competing tips at a
# common ancestor) + observed rollbacks → <out>/fork_events.jsonl. One of the four core
# intelligence goals; complements the SQL competing-tips query with stateful tracking.
nix develop -c make sentry-forktracker FORK_DATA=sentry-ingest-data FORK_OUT=sentry-forks
cat sentry-forks/fork_events.jsonl     # {"kind":"fork_created",...} / {"kind":"rollback_observed",...}
```

## Leios testnet — follow / relay / vote (M9.x, participation Levels 1–4)

Run the follower as a **plain java process**, not `gradle :node-app:leiosFollow`
(that holds a Gradle daemon for the whole open-ended run and contends with other
builds). Build the runtime classpath once, then launch from the repo root:

```sh
nix develop -c gradle :node-app:leiosClasspath   # → node-app/build/leios-classpath.txt
# RE-RUN leiosClasspath after ANY library-module change: it rebuilds the runtime
# JARs. A plain `:node-app:compileJava` leaves a stale consensus jar on the
# classpath → NoClassDefFoundError (e.g. for a freshly added consensus class).
nix develop -c java -cp "$(cat node-app/build/leios-classpath.txt)" \
  --enable-native-access=ALL-UNNAMED \
  com.zw3rk.bean.node.leios.LeiosFollowMain \
  --listen 4001 --vote-key devnet/data/leios-keys --voter-id 0
# flags: --host H  --port P  --magic N (default 164)  --db DIR
#        --listen PORT            also serve as a relay  (Level 1)
#        --pool-id HEX --voter-id N    cast votes AS that pool — vote key DERIVED from the
#                                      cold-key hash (the prototype scheme); the testnet voter path
#        --committee-pool-ids H,H,…    verify live votes against candidate pools (confirms the
#                                      vote scheme byte-exact + reveals voter_id↔pool) — no stake
#        --vote-key DIR --voter-id N   CIP/standalone key (loopback), not the testnet path
```

Confirm the vote scheme against the **live** wire today (no funding/registration) —
the genesis bootstrap pool is the active committee voter:

```sh
nix develop -c gradle :node-app:leiosFollow \
  -PleiosArgs="--committee-pool-ids 3da8d5ba744b36249e8f9c9afa4ac27dbc1d2725223f197e90cbbe11"
# watch for: 🔎 ✓ live vote voterId=N verified — scheme matches; pool=3da8d5ba…
```

### Per-EB vote accounting — the vote ledger + miss RCA

A `--leios-produce` node writes one final row per announced EB to
`vote-ledger-<network>.csv` (cwd; override `-Dbean.leios.vote.ledger.csv=…`):
voted (closure path + seats signed) or a classified miss
(`CATCHUP_EXPIRED` / `NO_CLOSURE_LADDER_EXHAUSTED` / `NO_CLOSURE_TIMEOUT` /
`TOO_LATE_CLOSURE` / `OTHER` / `UNKNOWN_RB` / `SHUTDOWN`). Headline metric
(also on the periodic 🗳 log line): **votable EBs voted / votable EBs → 100%**
(catch-up rows with an already-expired window are excluded from the denominator).

```sh
# Print every NON-catch-up miss with its full RCA context + the headline metric.
nix develop -c gradle :node-ops-tools:voteMisses                 # vote-ledger-leios.csv (repo root)
nix develop -c gradle :node-ops-tools:voteMisses -Pcsv=path/to/vote-ledger-leios.csv
```

### Run bean as the magic-164 node.socket (query utxo + submit) — from-genesis

For the snapshot-less Leios devnet, seed the UTxO from its shelley-genesis and let
bean serve N2C (the funding check + the pool registration/delegation submission):

```sh
# the magic-164 genesis is pinned in cardano-playground next-2026-05-15:
curl -sL -o shelley-genesis.json \
  https://raw.githubusercontent.com/input-output-hk/cardano-playground/next-2026-05-15/docs/environments-pre/leios/shelley-genesis.json
nix develop -c gradle :node-app:fullNode -PnodeArgs="\
  --network leios --target leios-node.play.dev.cardano.org:3001:164 \
  --shelley-genesis shelley-genesis.json --socket db/leios/node.socket"
# then, against bean's socket:
nix develop -c cardano-cli query utxo --address <your-addr> --testnet-magic 164 \
  --socket-path db/leios/node.socket           # check the faucet funding landed
# build-raw the stake/pool registration, then: cardano-cli transaction submit … (M4.5 flow)
```

bean follows from genesis (≈90k blocks; first run takes a few min) applying every
block — incl. Dijkstra RBs — so the funding tx shows up. `query protocol-parameters`
is unavailable from genesis (no ledger state), so build the registration with
`build-raw` + genesis pparams, as in the M4.5 Preview flow.

**Chain data is offloaded to the big Cardano volume** so it never fills `/`:
`db/leios` is a symlink → `/Volumes/Cardano/leios/testnet-164` (the worktree `db/`
is gitignored, so the symlink is a local, machine-specific artifact). Recreate it
on a fresh checkout with:

```sh
mkdir -p /Volumes/Cardano/leios/testnet-164
ln -snf /Volumes/Cardano/leios/testnet-164 db/leios
```

### Multi-bean Leios production devnet (M9 T2 — `--leios-produce`)

A local **2-bean magic-42 devnet** where both beans are the entire stake and produce
Dijkstra ranking blocks **from genesis** (no snapshot), now with **live Leios EB / vote
/ certificate production** — each forged RB also forges an Endorser Block from the
mempool, the beans vote for each other's EBs, aggregate a quorum certificate, and embed
it on-chain in the RB. Genesis + pool keys come from the committed fixture
`node-app/src/integrationTest/resources/devnet/dev2bean/`; state lives only under
`db/dev2bean-run/` (separate from any magic-164 node on the host).

```sh
nix develop -c bash db/dev2bean-run.sh            # 2 beans + Leios production (default)
nix develop -c bash db/dev2bean-run.sh --no-leios # plain Dijkstra RBs (the T1.6 forge gate)
# Ctrl-C stops both beans. Logs: db/dev2bean-run/bean{1,2}.log
# Evidence to grep for in the logs:
#   🌿 forged Leios EB …            — a bean forged an EB from its mempool
#   🌿 voted for Leios EB …         — a committee vote was cast + diffused
#   🌿 Leios quorum cert #N ready … — a quorum certificate was aggregated
#   carriesLeiosCert=true / leiosCert=true  — a peer adopted an RB carrying the cert
```

NB: an EB is only forged when the **mempool is non-empty** (an empty mempool yields no
EB), so to see EB/vote/cert activity, submit transactions into a bean's mempool over its
N2C socket (`db/dev2bean-run/bean{1,2}/node.socket`) while it runs. The
`--leios-produce` flag is **default OFF** in `FullNodeMain` — without it (e.g. a
magic-164 node) behaviour is byte-for-byte unchanged (no Leios mini-protocol opened, RBs
carry a null `leios_cert`).

The offline acceptance gate (no devnet needed) is the integration test
`com.zw3rk.bean.node.leios.LeiosLiveProduceIT` — it drives the live
`LeiosProducerService` wiring end to end (forge → vote → aggregate → embed → peer-verify).

## Offload chain data off the main disk (`/`)

The main volume fills up; the `/Volumes/Cardano` volume has room. `make offload-db`
moves **this worktree's** Cardano chain/db dirs (`db`, `node-app/db`, `snapshots`)
onto the Cardano volume and symlinks them back, so growing chain data never fills
`/`. It is **safe across the many shared worktrees**:

```sh
make offload-db                                   # offload the current worktree
nix develop -c bash scripts/offload-db-to-cardano.sh /path/to/other/worktree
```

- per-worktree target `/Volumes/Cardano/cardano-bean/<worktree-name>/<sub>` — two
  worktrees never clobber each other's read-write databases;
- idempotent (skips an already-symlinked sub-dir) and skips empty ones;
- **refuses to move a database a running process holds open** (`lsof`) and refuses
  to clobber an existing destination — so it won't step on another worktree that
  is mid-offload or running a node. Run it per-worktree (each session offloads its
  own); it leaves active worktrees untouched.

## Observatory SPA dev server (`make observatory-dev`)

Fast-iteration dev harness for the `sentry.kalxas.com` SPA (`cloud/sentry-api-cf/public/`).
No bundler, no Cloudflare deps, zero external npm packages — pure Node 18+ built-ins.
Phase 2 adds a Figma-style comment-loop: click to annotate any element in the live SPA,
and an agent (Claude Code / Codex) reads the queue, implements the fix, and live-reload
shows the result.

```sh
make observatory-dev              # serves http://localhost:8788/ (default port)
PORT=9000 make observatory-dev    # custom port
make observatory-dev-test         # unit-test comment logic (no server needed)
```

What it does:

- **SPA static files** from `cloud/sentry-api-cf/public/` on PORT (default `8788`).
- **REST proxy** `/v1/*` → `https://sentry-api.kalxas.com/v1/*` with `Authorization: Basic kalxas:beta`
  injected. The browser sees same-origin JSON (no CORS friction); the SPA's `/v1/networks`, `/v1/blocks`,
  `/v1/pools`, etc. all work transparently against real prod data.
- **WebSocket straight to prod**: the dev server injects `window.__OBSERVATORY_WS_BASE = 'wss://sentry-api.kalxas.com'`
  into `index.html`. `chain-stream.js` uses that override (or falls back to `apiBase` = `location.origin`
  in prod). The `/v1/stream` WebSocket is stealth-gate-exempt — no auth required.
- **Live-reload** via SSE at `/__livereload` + `fs.watch(public/, {recursive:true})`:
    - `.css` changes → hot-swap the matching `<link>` href (cache-bust query, NO full reload — preserves
      scroll position, open panels, selected network chip, etc.)
    - `.js` / `.html` changes → `location.reload()`
  Changes are debounced 50 ms so a single save doesn't trigger two reloads.
- **Comment overlay** (`dev-annotate.js`, injected at `<script defer src="/dev-annotate.js">`) —
  the comment loop is explained in the next section.

For fullstack work (Worker logic changes or SQL queries against ClickHouse) use `make sentry-api-cf-dev`
(wrangler miniflare) together with an SSH tunnel to the ClickHouse instance on the intelligence box.

### Comment-loop API

Three endpoints, all served under `/__dev/` (never forwarded to the production Worker):

| Method | Path              | Description |
|--------|-------------------|-------------|
| POST   | `/__dev/comment`  | Store a new comment. Body: see schema below. Returns the stored record. |
| GET    | `/__dev/comments` | Return the current merged state for all comments (latest status per id). |
| POST   | `/__dev/resolve`  | Resolve a comment. Body: `{"id":"c-…"}`. Returns `{id, status:"resolved", ts}`. |

Comments are stored in `.observatory-dev/comments.jsonl` (git-ignored).

### JSONL schema

Every line is a valid JSON object terminated by `\n`.  Two record kinds:

**Full comment** (written by the browser overlay on submit):
```jsonc
{
  "id":          "c-1751716800000-a3f2x",   // "c-" + Date.now() + "-" + random suffix
  "ts":          "2026-07-05T10:00:00.000Z", // ISO-8601 creation time
  "url":         "http://localhost:8788/",
  "selector":    "#block-count",             // stable CSS selector for the element
  "rect":        { "x": 10, "y": 20, "w": 300, "h": 48 }, // viewport-relative bounding rect
  "elementHtml": "<div id=\"block-count\" class=\"stat\">…", // truncated outerHTML (≤500 chars)
  "comment":     "Change the text colour to match the amber theme",
  "status":      "open"
}
```

**Status update** (written by `POST /__dev/resolve` or directly by an agent):
```jsonc
{ "id": "c-1751716800000-a3f2x", "status": "resolved", "ts": "2026-07-05T10:05:00.000Z" }
```

`GET /__dev/comments` applies **last-status-wins**: if multiple status-update lines exist for
the same `id`, the last one in the file is used.  The base comment fields (selector, rect,
elementHtml, comment) are always preserved from the first full-comment line.

### How an agent drives the loop

An agent (Claude Code, Codex, or a background script) can implement the full comment→fix→resolve
cycle as follows:

1. **Watch the queue**: poll `GET http://localhost:8788/__dev/comments` every few seconds, or
   tail `.observatory-dev/comments.jsonl` with `fs.watch`.  Filter for `status:"open"` records.

2. **Read context**: for each open comment, use `selector` to locate the element in
   `cloud/sentry-api-cf/public/*.{html,js,css}`, and combine `elementHtml` + `comment` to
   understand the requested change.

3. **Implement the fix**: edit the relevant file(s) in `cloud/sentry-api-cf/public/`.
   The dev server's `fs.watch` detects the change and sends a live-reload SSE event;
   `.css` saves hot-swap in place, `.js`/`.html` trigger a full reload.

4. **Mark resolved**: `POST http://localhost:8788/__dev/resolve` with `{"id":"<comment-id>"}`.
   The pin on that element turns green.  The next poll cycle confirms the state.

The agent never needs a screenshot: `selector + rect + elementHtml + comment` provides enough
context for targeted edits in the source files.  Use the browser tool for visual confirmation
only when the spec requires it.

#### Example agent shell one-liner (bash watch loop)

```sh
# Tail the queue and auto-resolve when a fix is applied (replace FIX_COMMENT with real logic)
while true; do
  open_ids=$(curl -s http://localhost:8788/__dev/comments | jq -r '.[] | select(.status=="open") | .id')
  for id in $open_ids; do
    # … implement the fix here …
    curl -s -X POST http://localhost:8788/__dev/resolve \
      -H 'content-type: application/json' -d "{\"id\":\"$id\"}" > /dev/null
  done
  sleep 2
done
```
