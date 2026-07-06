# bean-index

An optional, first-party **chain index** for cardano-bean ([ADR-0011](../lode/decisions/0011-bean-index-component.md);
grounding in [lode/research/indexer/bean-index.md](../lode/research/indexer/bean-index.md)). It runs
alongside a bean node, folds the chain into a rollback-aware **multi-key `Match` index** (by address /
payment+stake credential / asset / policy / tx, with the full create→spend lifecycle), and serves the
standard interop surfaces:

- **Kupo** HTTP (`/matches`, `/datums`, `/scripts`, `/metadata`, `/patterns`, `/health`, `/metrics`)
- **Ogmios** JSON-RPC bridge + WebSocket firehose
- **UtxoRPC** (Connect-JSON + binary protobuf)
- a **Rich** entity API

plus domain decoders: CNT/NFT metadata (CIP-25/68, CIP-26 registry), ADA Handle resolution, SMASH
pool metadata, DeFi/DEX adapters, an off-chain metadata **anchor archive** (pool/DRep/governance),
and a historical `$handle`→address index.

It is a leaf module — dependencies flow downward only (`cbor`, `crypto`, `ledger-conway`,
`plutus-uplc`, `storage`, `network-protocols`); the node never depends on it.

> **Serving is Conway-only.** The long-running bean-index service decodes **Conway** blocks;
> pre-Conway blocks (Byron … Babbage) are skipped on the normal serving ingest paths
> (`ImmutableDbBackfill.conway()` and the live `N2nBlockSource` both drop non-Conway), and a spend
> of an output created before the index's origin is a no-op. This is the single most important fact
> for choosing how to **bootstrap** the service — see below. The offline CNT/DEX exporter is the
> exception: `:bean-index:cntDexExport` uses `MultiEraBlockDecoder.allEras()` for a settled
> ImmutableDB replay so mainnet CNT supply and DEX history can include Mary-and-later blocks.

## Bootstrapping: snapshot vs from-genesis

There are two ways to populate the index, and **they have different completeness trade-offs** that
follow directly from the Conway-only rule. Pick by what you query.

### `--snapshot=<dir>` — load a node ledger snapshot (recommended)

Loads the **complete current UTxO set** (every era's *surviving* outputs) straight from a node's
Conway ledger snapshot via `SnapshotBootstrap`, in seconds, then live-follows the tail.

- **Pro — the UTxO is complete + correct.** A snapshot is the full ledger state at a point, so
  UTxO / address / payment+stake-credential / asset / policy queries cover outputs created in *any*
  era. On a chain with pre-Conway history (Preview, Preprod, mainnet) **this is the only way to a
  complete UTxO** — see the "from-genesis" caveat below. Measured: ~2.45M Preview UTxOs in **~51 s**.
- **Con — no pre-snapshot history.** The derived projections start *empty* at the snapshot point and
  accrue only forward: per-output `created_at` is anchored at the snapshot (not the true creation
  slot), and asset **supply / first-mint**, the **metadata anchor archive** (pool/DRep/governance
  anchors), and the **handle history** have no pre-snapshot record. *(Follow-up: seed these
  projections from the snapshot's pool/DRep/gov ledger state.)*

### from-genesis (no `--snapshot`; `--immutabledb` backfill and/or live follow from origin)

Folds every **Conway** block from the start of the Conway era, with real provenance.

- **Pro — complete Conway-era history with provenance.** Because DReps, votes, proposals,
  gov-actions and their metadata anchors are **Conway-native**, a Conway fold sees **all** of them,
  with real `created_at` and full history — so governance analytics and the anchor archive are
  complete from Conway genesis. Conway-era mints contribute real supply.
- **Con — pre-Conway state is missed, including the UTxO.** Skipping pre-Conway blocks means
  **outputs created before Conway and still unspent are *not* in the index** — so the UTxO set is
  **incomplete** on any chain with pre-Conway history (i.e. all real networks; on mainnet the vast
  majority of UTxOs predate Conway). Pre-Conway **pool registrations** and pre-Conway **asset mints**
  are likewise missed (partial pool / supply state). It is also slow (a full Conway-era sync + fold).

### Which to use

| You want… | Use |
|---|---|
| Current UTxO / address / asset state, fast (the common case) | **snapshot** — the only route to a *complete* UTxO with pre-Conway history |
| Deep Conway-era history + provenance (governance, `created_at`, anchor archive from Conway genesis) | **from-genesis** — governance is fully covered; the UTxO/pool/supply views miss pre-Conway origins |
| Both complete UTxO **and** complete history | **snapshot** + seed the projections from the snapshot's ledger state *(follow-up)* — the serving index is Conway-only by design; use `cntDexExport` for the separate settled multi-era CNT/DEX export |

## Run

### Production CIP-26 mirror

Production CNT exports must use a local Cardano Token Registry mirror. If `--cip26-dir` is omitted,
the raw exporter still writes `cnt_asset` rows, but registry-backed `ticker` and `name` are empty
and `decimals` falls back to `0`; treat that as degraded output, not a production CNT export. The
staged reload wrapper below is the fail-closed production path: it requires a registry mirror before
promoting rows into ClickHouse.

```sh
REGISTRY_MIRROR=/srv/bean-index/cip26-registry
scripts/cip26-registry-refresh.sh "$REGISTRY_MIRROR"
CIP26_MAPPINGS_DIR="$REGISTRY_MIRROR/mappings"
cat "$REGISTRY_MIRROR/source.properties"
```

Record `source.properties` next to the export artifact path in the operator lode note before loading
ClickHouse rows.

For the recurring production CNT metadata refresh, use the scripted staged replacement:

```sh
BOX_A_CLICKHOUSE_HOST=box-a-clickhouse-host
NETWORK=mainnet \
EXPECTED_CNT_ROWS=10313963 \
scripts/cip26-cnt-reload.sh \
  --registry-mirror=/srv/bean-index/cip26-registry \
  --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
  --out-dir=/home/angerman/cardano-bean/sentry-cnt-mainnet-cip26-$(date -u +%Y%m%dT%H%M%SZ) \
  -- --host "$BOX_A_CLICKHOUSE_HOST" --user sentry_loader
```

After the ClickHouse swap, the script runs `scripts/cip26-public-evidence.sh` against
`https://sentry-api.kalxas.com` to prove the public CNT route has registry-enriched rows and, on
mainnet, that the known HOSKY and PAW/CHICOIN samples are not rendered as raw ids. It also runs
`scripts/cnt-label-audit.sh` and archives `public-route-evidence.txt`, `cnt-label-audit.txt`, and
`cnt-label-audit.json` in the export directory. Use `--export-only` for artifact validation without
the ClickHouse swap. The script is the canonical weekly/urgent-fix operation for CIP-26 CNT metadata
refreshes.

After DEX/CNT export, load, or backfill work, archive the combined operational evidence bundle with
`scripts/dex-cnt-operational-evidence.sh --worker-version=<cloudflare-worker-version>`. It records
ClickHouse row/protocol counts, `cnt_cip26_rows`, public `/v1/dex/*` and `/v1/cnt/tokens` samples,
and the public route-evidence transcript. The bundle also runs `scripts/dex-pair-label-audit.sh`
across pools, pairs, volume, and sampled trades so raw pair-label fragments and naked
pool-NFT/CIP-67 prefixes fail the reload evidence gate, and `scripts/cnt-label-audit.sh` across
`/v1/cnt/tokens` plus sampled `/v1/cnt/token` detail rows so registry-loaded CNT rows cannot regress
to fingerprint or raw-hex primary labels. For a new protocol backfill, pass `--require-dex=<DEX>` to
the DEX audit when archiving explicit per-protocol label evidence.

```sh
# Snapshot bootstrap, then live-follow a relay (recommended):
nix develop -c gradle :bean-index:indexServe \
  -PindexArgs="--snapshot=db/preview/db --network=preview --relay-host=<relay> --relay-port=3001 --relay-magic=2"

# From-genesis over a co-located settled store (Conway-only fold), then follow:
nix develop -c gradle :bean-index:indexServe \
  -PindexArgs="--immutabledb=db/preview/db/immutable --relay-host=<relay>"

# Offline settled-chain CNT/DEX export (multi-era replay, writes ClickHouse JSONEachRow files):
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --immutabledb=/path/to/db/immutable --cip26-dir=${CIP26_MAPPINGS_DIR} --out-dir=sentry-cnt-dex"

# Mainnet export using an already-built off-heap index for the final CNT snapshot:
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --immutabledb=/path/to/db/immutable --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --cip26-dir=${CIP26_MAPPINGS_DIR} --out-dir=sentry-cnt-dex"

# Mainnet CNT-only refresh after DEX rows are already loaded:
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --cnt-only --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --cip26-dir=${CIP26_MAPPINGS_DIR} --out-dir=sentry-cnt-mainnet"

# Experimental Sundae-only DEX export for the staged backfill helper:
nix develop -c gradle :bean-index:cntDexExport \
  -PcntDexExportArgs="--network=mainnet --dex-only --dex=SUNDAESWAP_V3 --immutabledb=/path/to/db/immutable --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx --experimental-sundae-v3-context-trades --sundae-v3-fast-backfill --out-dir=sentry-dex-sundae-v3"
```

Key flags (`BeanIndexMain`): `--snapshot=<dir>`, `--network=preview|preprod|mainnet`,
`--immutabledb=<dir>`, `--relay-host`/`--relay-port`/`--relay-magic`, `--n2c-socket` (proxy tx
submit), the surface ports (`--kupo-port`, `--ogmios-port`, `--ogmios-ws-port`, `--utxorpc-port`,
`--rich-port`; `0` = ephemeral).

Export flags (`CntDexExportMain`): `--network=<net>`, `--immutabledb=<dir>`, `--out-dir=<dir>`,
`--off-heap-index=<dir>`, `--cnt-only`, `--cnt-work-dir=<dir>`, and
`--cip26-dir=<mappings-dir>` for production CNT metadata enrichment. `--dex-only --dex=<DEX>`
writes protocol-specific DEX rows without CNT output, but only for DEXes wired into the selected
network registry; local-only enum values fail closed instead of producing silent empty exports.
`--dex=SUNDAESWAP_V3` additionally requires `--experimental-sundae-v3-context-trades`. For Sundae
production backfills, also use
`--sundae-v3-fast-backfill` with `--off-heap-index=<dir>` so the exporter scans the off-heap pool
policy index for current pool rows and the order-script payment credential for sparse candidate
scoop blocks instead of replaying from genesis.

`--from-block-no=<n>` / `--to-block-no=<n>` are diagnostic only unless a future seeded-range mode is
implemented. They require `--dex-only --dex=<DEX> --range-diagnostic`, never emit CNT rows, and write
`range-diagnostic.properties` with `range_complete=false`,
`range_mode=diagnostic_unseeded`, and `production_load_evidence=false`. Do not use ranged diagnostic
output as public ClickHouse load evidence.

DEX export coverage currently means Minswap V1/V2, SundaeSwap V3, and WingRiders V2
constant-product rows. WingRiders stableswap/variants, MuesliSwap, GeniusYield, Splash/Spectrum,
VyFinance, and Danogo/Dano Finance rows will not appear until their protocol-specific `DexDef`
decoders are researched, golden-tested, exported, and backfilled into ClickHouse.

## Validation & references

- **UTxO correctness:** bean's derived UTxO was diffed per-entry against a stock-node oracle — 0 coin
  mismatches on 3.06M UTxOs ([lode/research/indexer/bean-index.md](../lode/research/indexer/bean-index.md)).
- **Bootstrap timing** (snapshot vs from-genesis): [lode/research/performance/from-genesis-sync-timing.md](../lode/research/performance/from-genesis-sync-timing.md).
- **Roadmap / status:** [lode/plan/bean-index-roadmap.md](../lode/plan/bean-index-roadmap.md).
- **Snapshot format:** [lode/research/ledger/snapshot-format.md](../lode/research/ledger/snapshot-format.md).
