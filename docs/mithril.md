# Mithril: snapshots and the signer

Bean uses [Mithril](https://mithril.network) in two ways:

1. **Client.** A new node starts from a Mithril snapshot of the ledger state instead of replaying
   the chain. Bean downloads the snapshot itself (no `mithril-client` binary) and verifies it at
   every start.
2. **Signer.** A stake pool's block producer can also sign Mithril certificates, inside the node
   process, with the pool's KES key (no separate `mithril-signer` binary).

Status: both work on the networks where they run today, but verifying the client and the signer
end to end on mainnet, preprod and preview is an open release item. Snapshots exist for mainnet,
preprod and preview only; the Leios testnet (magic 164) has no Mithril aggregator.

## Download a snapshot

From the unpacked distribution directory:

```sh
bin/cardano-bean mithril-download --network preprod --db snapshots/preprod
```

[`notebooks/mithril-sync.nb`](../notebooks/mithril-sync.nb/) is the runnable walkthrough: it
downloads and verifies the snapshot, boots a node from it, catches up, follows the chain and checks
the tip over the node socket, on preprod, preview or mainnet. CI runs it against every release
build.

From a source checkout (use an absolute `--db`; the task runs in `node-app/`):

```sh
nix develop -c gradle :node-app:downloadSnapshot -PsnapshotArgs="--network preprod --db $PWD/snapshots/preprod"
```

`--network` is `mainnet`, `preprod` or `preview` (default `preview`). Without `--db` the files go to
`db/<network>/db`. The tool takes the latest certified CardanoDatabase snapshot from the network's
public aggregator:

| Network | Aggregator |
|---|---|
| mainnet | `https://aggregator.release-mainnet.api.mithril.network/aggregator` |
| preprod | `https://aggregator.release-preprod.api.mithril.network/aggregator` |
| preview | `https://aggregator.pre-release-preview.api.mithril.network/aggregator` |

It downloads only the **ancillary** archive (the ledger `state` and `tables`, its manifest, and
the newest immutable files), the digest list, and the certificate chain. It does not download the
whole immutable chain. Before it exits it checks the ancillary manifest's signature (by the bundled
`ancillary.vkey`) and that the digests reproduce the snapshot's Merkle root, and it exits non-zero
on any failure. It does not verify the certificate chain: the node does that at start (next
section), so a snapshot is only trusted once a node has booted from it. A rerun overwrites a partial
download.

The result:

```
snapshots/preprod/
  ledger/<slot>/                    ledger state: pass this directory to --snapshot
  immutable/                        the newest immutable files
  ancillary_manifest.json
  cardano-database-digests.json
  certificate-chain.json
  genesis.vkey  ancillary.vkey      the trust roots (copied from Bean's bundled keys)
```

## Start from the snapshot

```sh
bin/cardano-bean --network preprod \
  --shelley-genesis config/preprod/shelley-genesis.json \
  --snapshot snapshots/preprod/ledger/<slot> \
  --db-dir /var/lib/bean/preprod ...
```

At every start Bean checks, before it loads the snapshot:

- the ancillary manifest's signature (by `ancillary.vkey`) over `state` and `tables`;
- the certificate chain back to its genesis certificate (signed by `genesis.vkey`);
- that the chain's beacon matches the manifest;
- the digests against the Merkle root the certificate signs.

The boot banner's `snapshot :` row names the policy, whether the snapshot was verified, and whether
the trust roots were pinned.

### Watch the first sync

Every 30 s the node logs one `📶 sync:` line: its tip, how far that is behind wall-clock, the best
peer's tip, the peer counts, and, when nothing was adopted, why. If no block is adopted in the first
five minutes, it logs one `⛔ sync: NO BLOCK ADOPTED …` line that names the dominant reason.

```sh
journalctl -u <unit> | grep -E "📶 sync:|⛔ sync:" | tail
```

### If the first sync does not start (v0.1.0-alpha.1)

`v0.1.0-alpha.1` cannot start from a fresh snapshot in multi-peer mode (`--peers` and/or
`--ledger-peers`, the documented relay command). The node adopts nothing and logs, for every peer:

```
[multipeer] peer … stopped — anchor Point(slot=…) has no authoritative block number/slot (hash-only anchor refused, M3); peer is not blamed
```

Restarting with the same flags does not help while the store under `--db-dir` is empty. It is fixed
after alpha.1 (branch `fix/mithril-boot-stall`): the store positions the snapshot point from the
verified snapshot tip, and the ledger gate judges the first blocks against the snapshot's state.

Workaround on alpha.1:

1. Start once **without** `--peers` and `--ledger-peers`. The node follows the network's default
   peer on the single-peer path. Wait for `⛓  followed block …` lines.
2. Stop it, and start again with your relay flags and the same `--snapshot` and `--db-dir`. With a
   block in the store, the multi-peer follower anchors on it and follows the tip.

Do not set `BEAN_ENFORCE_VALIDATION=0` for this; it turns off validation. Setting
`-Dcardano.bean.chain-extension.enforce=true` alone is not enough on alpha.1: it clears the first
refusal, and the ledger gate then holds every first branch (`multi-peer branch NOT ledger-validated
… the ledger state at ancestor slot … is not retained`).

### Trust roots

On mainnet, preprod and preview, `genesis.vkey` and `ancillary.vkey` are **pinned**: they must equal
the keys bundled with Bean (`node-app/src/main/resources/mithril/vkeys/<network>/`). A node there
refuses a snapshot directory that lacks any of the files above, and the refusal names the missing
files. This applies to producers and to relays.

`--mithril-ancillary-vkey <file>` names a different ancillary key file. On a public network the key
must still equal the bundled one while the pin is on.

### When Mithril changes its keys

If Mithril rotates its genesis or ancillary key, every new snapshot is refused with
`Mithril genesis.vkey does not equal Bean's bundled <net> trust root` (or `ancillary.vkey`) until a
Bean release ships the new key. Until then:

- Start with `-Dcardano.bean.snapshot-roots.enforce=false`. This turns the pin off. Bean then checks
  the chain and the manifest against the `genesis.vkey` and `ancillary.vkey` in the snapshot
  directory, so put Mithril's new keys there yourself. Take them from
  `mithril-infra/configuration/<release-mainnet|release-preprod|pre-release-preview>/` in the
  Mithril repository, and check them against Mithril's announcement. Remove the property once Bean
  ships the new key.
- With the pin off, a relay on a public network only logs missing files (`WARN_ONLY`); a producer
  still refuses them (`STRICT`).
- Do not use `BEAN_ENFORCE_VALIDATION=0` (or `--monitor`) for this: it also turns off block
  validation on the follow path.

### `--insecure-snapshot`

`--insecure-snapshot` (or `BEAN_INSECURE_SNAPSHOT=1`) loads a snapshot without verifying it. It is
for devnets and hand-built snapshots. On mainnet, preprod and preview Bean refuses it, for relays
and producers alike, unless you also set `BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1`. That
combination is a development and test override only: it logs a `DEV/TEST OVERRIDE` warning, and a
production node must never use it.

| Policy | When |
|---|---|
| `STRICT` | public network with the pin on (the default), and every public producer |
| `WARN_ONLY` | a network with no pinned roots, or a public relay with the pin off: missing files are logged |
| `INSECURE_DEV_OVERRIDE` | `--insecure-snapshot`, accepted as described above |

## Run the Mithril signer

The signer runs inside a block producer. It registers the pool's per-epoch signing key with the
aggregator and signs the beacons the aggregator asks for. It reuses the pool's forge KES key; there
is no separate signer key to manage. A signer error never stops forging or following.

```sh
bin/cardano-bean --network preprod ... \
  --producer --pool-keys /var/lib/bean/keys/pool1 \
  --mithril-sign \
  --mithril-aggregator https://aggregator.release-preprod.api.mithril.network/aggregator \
  --mithril-party-id pool1<your pool id>
```

- `--mithril-sign` turns the signer on. It is off by default.
- `--mithril-aggregator` is the aggregator base URL (see the table above).
- `--mithril-party-id` is the pool's bech32 `pool1…` id. One `--pool-keys` directory must hold the
  cold key of that pool, or the signer does not start.
- The signer does not start (and says why in one log line, while the node runs on) when a flag is
  missing, the party id is not a valid `pool1…` id, there is no live stake distribution, or the
  network has no Mithril chunk layout (the Leios testnet).

The signer keeps its key store in `<db-dir>/mithril-signer` and its state in `<db-dir>/mithril`.

### Entities

Mithril signs several kinds of data. The MithrilStakeDistribution (MSD) is always signed. The
others are optional and off by default. Each is a JVM system property, read once at start:

```
-Dcardano.bean.mithril.msd.mode=sign|shadow         # MithrilStakeDistribution, default sign, never off
-Dcardano.bean.mithril.csd.mode=off|shadow|sign     # CardanoStakeDistribution, default off
-Dcardano.bean.mithril.ctx.mode=off|shadow|sign     # CardanoTransactions, default off
-Dcardano.bean.mithril.cdb.mode=off|shadow|sign     # CardanoDatabase, default off
```

- `off`: nothing is computed.
- `shadow`: compute the value and compare it with the sealed certificate, but never post a
  signature. Use it to build confidence before you sign.
- `sign`: compute, post, then compare with the sealed certificate.

`ctx` and `cdb` need history stores under `<db-dir>/mithril` (`ctx-ranges.*`, `cdb-digests.bin*`).
They are built off the producer with the backfill tool, then copied in. A store that fails its
checks disables only its own entity.

The backfill tool, the store verifier, re-enabling a disabled entity, the metrics and the rollout
gates are in the operator runbook:

- [lode/runbooks/mithril-full-signer.md](../lode/runbooks/mithril-full-signer.md)
- [USAGE.md, Mithril full signer](../USAGE.md#mithril-full-signer-optional-entities)
- [USAGE.md, snapshot trust](../USAGE.md#snapshot-trust-pinned-mithril-roots-fullnodemain---snapshot)

### Metrics

With `--metrics-port`, `/metrics` carries `bean_mithril_shadow_total`,
`bean_mithril_responses_total`, `bean_mithril_entity_enabled`, `bean_mithril_timer_seconds` and
`bean_mithril_entity_events_total`. Add `-Dcardano.bean.mithril.metrics.timers.enabled=true` for the
phase timers.
