# Leios / darwin-2 operations runbook

Operational knowledge for the magic-164 "Musashi" Leios testnet producer on `aarch64-darwin-2.lan`,
and for the wallets and pools that live with it. Written 2026-09-14 after a disk-exhaustion outage
cost a day of measurement and several hours were lost re-deriving facts recorded nowhere.

Everything here is verified against the running system on the date given. Re-verify before acting:
paths, bundle names and pool state all drift.

---

## 1. Querying balances: `cardano-cli` DOES NOT WORK on this network

`cardano-cli` **cannot query a Dijkstra-era ledger**. Every `query utxo`, `query
stake-address-info` and similar call dies with:

```
cardano-cli: shelleyBasedEraConstraints: Dijkstra is not yet supported
CallStack (from HasCallStack):
  error, called at src/Cardano/Api/Era/Internal/Eon/ShelleyBasedEra.hs:264:38
    in cardano-api-10.25.0.0
```

(observed with `cardano-cli 10.15.1.0 - darwin-aarch64 - ghc-9.6` at
`~/cardano-tools/cardano-cli`). `query tip` still answers, but **reports the wrong epoch** — it
assumes an 86400-slot epoch, while magic-164 uses 21600, so it showed `epoch 7` when the chain was
at epoch 28. Do not trust it for epoch.

**This failure is silent if you redirect stderr.** A shell pipeline of the shape
`cli query utxo … 2>/dev/null | grep -oE '"lovelace": *[0-9]+' | awk '{s+=$1} END {print s+0}'`
turns the error into a clean `0`. That produced a plausible-looking table of zero balances for all
41 wallets, RESERVE included. **Never sum a query you have not error-checked.**

### Use `bean-wallet` instead — it is era-agnostic

bean answers a `QueryIfCurrent` only in its ledger's era, as upstream does
(`cardano.bean.n2c.strictEraMatch` default on since hc/strict-era, HC4b). bean-wallet asks
`GetCurrentEra` first since bean-ops `fix/wallet-current-era` (22011e16). An older flood jar asks
every query in Conway (era 6) and gets era-mismatch replies from the Dijkstra node; it needs
`-Dcardano.bean.n2c.strictEraMatch=false` on the node until the new jar is deployed.

```
kr.co.bitgongjakso.cardano.wallet.cli.WalletCliMain
```

Classpath is the flood-tool jars plus a bean bundle's jars:

```bash
CP=$(ls ~/bean/leios-flood/lib/*.jar ~/bean/cardano-bean-98545dfe5-darwin-arm64/lib/*.jar | tr '\n' ':')
JAVA=~/bean/cardano-bean-6a0f4c3ac-darwin-arm64/jdk/bin/java
SOCK=~/bean/leios/db/leios/node.socket

"$JAVA" --enable-native-access=ALL-UNNAMED -cp "$CP" \
  kr.co.bitgongjakso.cardano.wallet.cli.WalletCliMain \
  balance --socket "$SOCK" --magic 164 --addr-file /tmp/addrs.txt
```

Subcommands (`<subcommand> --help` for detail):

| subcommand | purpose |
|---|---|
| `balance` | `--addr <bech32>` (repeatable) or `--addr-file <p>`, `[--utxos]` |
| `rewards` | `--stake-addr`, `--stake-addr-file`, or `--stake-vkey` |
| `send` | `--skey --from --to --amount [--fee] [--dry-run]` |
| `braid` | self-braid `--addr --count --amount` |
| `flood` | `--rate --duration [--pattern shawl\|weave --wallets-file]` |
| `pool reregister` | metadata / relay re-registration, no new deposit |
| `pool registration-plan` | plan a pool registration |

Exit codes: `0` ok, `1` usage/build error, `2` rejected. This is the same tool the flood generator
drives (`~/bean/leios-flood/leios-diffuse.sh`), so it is always Dijkstra-current.

### Wallet directory layout

Under `~/bean/keys-leios/<NAME>/`, the payment address file is **`payment.addr`**, not
`base.addr`. `RESERVE` additionally has `enterprise.addr`. Stake address is `stake.addr` (files
have **no trailing newline**). Pool dirs also carry `pool.id` (bech32), `cold.vkey`, `vrf.*`,
`kes.*`, `opcert.cert`, and — importantly — `leios-bls.skey`, `leios-reg.signed`,
`leios-deleg.signed`.

Wallet families: `BEAN1`–`BEAN10`, `JAVA0`–`JAVA9`, `KALX0`–`KALX9`, `LISP0`–`LISP9`, `RESERVE`.

---

## 2. Pool state (verified 2026-09-14)

Live stake comes from the node's own `σ-watch` log lines, which do **not** go through
`cardano-cli` and are therefore reliable:

```bash
tail -c 30000000 ~/bean/leios/node.log | grep -a 'σ-watch' | grep -a "<poolid-prefix>" | tail -1
```

All 10 BEAN pools are registered. Stake splits cleanly into two groups:

| pools | live stake | delegators |
|---|---|---|
| BEAN1, 3, 4, 5, 6 | ~1,028,000–1,039,000 ADA | 3 |
| BEAN2, 7, 8, 9, 10 | ~18,400–28,300 ADA | 2 |

The second group never received its 1M delegation. Total across pools ≈ **5,255,422 ADA**.

Committee seat stake has a hard cliff: bottom seats near 9,497 ADA, then nothing until a dense
cluster at exactly 1,000,000 (median ~1,011,629). Exactly 1,000,000 outranks only 5 of 110;
2,000,000 outranks 96.

### A registration certificate is a FULL REPLACEMENT — this is the recurring trap

`pool_registration` replaces the whole record. **Anything the certificate omits is erased.**
Omit `metadata_url`/`metadata_hash` and the ticker stops resolving; omit `leios_key` and the
seat silently goes KEYLESS — seated, counted, unable to cast, with no error anywhere. A
Musashi respin wipes both, which is why the tickers "went missing again".

Two live hazards followed from that:

* `ops-darwin2/rereg-leios-metadata.sh` restores metadata but carries **no** Leios key. Run
  today it would un-key all 10 pools. It is now disarmed — it exits 2 unless
  `I_KNOW_THIS_WIPES_LEIOS_KEYS=1`. Backup at `.bak-preguard-20260914`.
* The reverse is just as easy: a leios-key re-registration that forgets metadata drops the
  tickers. That is exactly what happened at 03:0x on 2026-09-14 and had to be redone at 04:2x.

**Always re-register carrying BOTH.** `~/bean/pool-registration-guard.sh` does this:

```bash
bash ~/bean/pool-registration-guard.sh        # report only (exit 1 if any pool incomplete)
FIX=1 bash ~/bean/pool-registration-guard.sh  # rebuild + submit for incomplete pools
```

It is driven hourly by `~/bean/pool-guard-loop.sh` (started by `bean-boot.sh`). Its detection
was proven both ways against real ledger dumps: 10/10 flagged on the pre-fix dump, 0/10 on the
repaired one — not merely observed to say "OK".

Metadata anchors live in `ops-darwin2/leios-pool-metadata.tsv`; all 19 fetch 200 and hash-match.
Quirk: **BEAN10 uses `BEAN0.json`** (ticker BEAN0) because `BEAN10.json` 404s.

### Registering a Leios voting key (tag 19 / `leios_key`)

The PoP domain-separation tag is decided by the wire generation — `W35 -> SIGNING_SUITE`,
`W36 -> POP_SUITE`, and W42 keeps `POP_SUITE` (`LeiosPopDst`). The 2026-10-18 chain is **W42**.
The boot line is `🌿 leios wire: W42 pop_dst=POP_SUITE (rc-2026w42 · …)`. The abandoned 2026-09-07
chain was W36, with the same tag, and its boot line was `🌿 leios wire: W36 (prototype-2026w36 …)`.
There is **no wire signal and no error** when this is wrong: a mismatched proof seats the pool
KEYLESS forever.

Generate the key material with the node-operations tool (needs the native lib paths):

```bash
com.zw3rk.bean.node.leios.LeiosKeyRegistrationMain --pool-keys ~/bean/keys-leios/<POOL> \
    --dijkstra-genesis <the network's dijkstra-genesis.json>
# prints pop_dst, bls_pubkey (96B) and bls_possession_proof (48B). The genesis decides the tag
# (W36 -> POP_SUITE); one naming no known generation is refused. --prototype w36 also works.
```

**If the pool holds a rotation pair, the tool refuses rather than choosing** (since L-KEYREG1ST,
2026-09-25). It prints both keys as `leios_bls_key[0]` / `leios_bls_key[1]` and exits **3**. The
array is written previous-first, so the key to register is the **last** one. Re-run naming it:

```bash
com.zw3rk.bean.node.leios.LeiosKeyRegistrationMain --pool-keys ~/bean/keys-leios/<POOL> \
    --pubkey <the current leios_bls_key value>
# or: make leios-key-cert POOL_KEYS=~/bean/keys-leios/<POOL> PUBKEY=<hex96>
```

Registering the other half is a **full replacement** of `leios_key`: the pool is rolled back onto
the key it is rotating away from and goes mute, with no error anywhere. Before this change the tool
silently took the first envelope — the previous key — which is exactly that failure.

**The wallet must run on the SAME bean jars as the node.** Paired with the older
`cardano-bean-98545dfe5` jars it cannot verify POP_SUITE proofs at all and rejects a correct
key; with `6a0f4c3ac` it accepts. Falling back to SIGNING_SUITE to "fix" that rejection would
have registered keys the network rejects, silently.

Fund from **RESERVE** — every BEAN/JAVA/KALX/LISP wallet is in the flood set and the generator
will spend the input between build and submit (`BadInputsUTxO`; it happened on the first
attempt). RESERVE holds one spendable input at a time, so submit sequentially and wait for the
change to reappear before building the next.

### Two blockers keep our pools contributing nothing

1. **KEYLESS seats.** The node logs, per pool: *"holds seat N but that seat is KEYLESS — it
   registers no usable `leios_key` on-chain, so it CANNOT cast"*. Result: `votes cast=0` against a
   four-figure `votable` count. Not diffusion, not timing, not a node defect — ingest timings are
   healthy (noticed and applied inside ~2 slots) and we relay others' votes fine. The pools were
   registered without a Leios key. `LeiosKeyRegistrationMain` exists in the tree and the per-pool
   `leios-bls.skey` / `leios-reg.signed` artifacts are already on disk.
2. **Stale opcerts.** `[forge] pool=… LED but skipped: KES keyPeriod=-2 outside [0,62)`. Issued
   16 Aug against the pre-respin timeline; the 2026-09-07 chain (systemStart 2026-09-07) put those
   certs two KES periods before the valid range. The 2026-10-18 respin moves `systemStart` again,
   so a cert counted from 2026-09-07 is not valid on the new chain. KES periods are counted from
   `2026-10-18T00:00:00Z`.

Also: all 10 pools registered with `pool_metadata = null`, so the roll-call's `our seats []`
under-reports regardless of actual on-chain seats — it matches "ours" by ticker prefix from the
explorer. **The node's KEYLESS lines are authoritative; the artifact's "our" column is not.**
Fixable with `pool reregister` / `REREG=1` (no new deposit).

---

## 3. Network parameters

### Current respin, 2026-12-04/05 (W49, rc-2026w49) - supersedes W42 above

Post-mortem: `lode/postmortem/2026-12-05-musashi-w49-respin.md`. The live chain is NOT the
`testnet/config` set we staged. Source: the book, `environments-pre/leios`, as published 2026-12-04
20:46Z (copy in `bean-agent-work/leios-w49-upstream/config-live-20261204/`).

| parameter | value |
|---|---|
| systemStart | `2026-12-03T00:00:00Z` (early epochs synthesised; epoch 9 starts 2026-12-05 06:00Z) |
| epochLength / slot / k | 21600 / 1 s / 108. Epoch 12 starts 2026-12-06T00:00Z |
| first era | Conway PV 11. Dijkstra arrives through a governance HF (enacted epoch 9). No `TestDijkstraHardForkAtEpoch` |
| shelley / dijkstra genesis | shelley hash `a0aac062...`; dijkstra `62db904f...` (369 V4 params, 24 keys, `maxRefScriptSizePerEndorserBlock` 4000000). `DijkstraGenesisHash` of the re-tagged node: `cd9ee531...` on the staged config only |
| genesis pools | one, under `extraConfig.stakePools`; retired in epoch 0 |
| node | `MinNodeVersion` 11.3.0.164-rc-2026w49; darwin-5 runs `2d43d1c5` (tag `f29ddfb0e`) |
| wire / BLS | N2N V17, Leios Notify 18 / Fetch 19 (`--leios-wire demo`); BLS keys are uncompressed 192-byte public key + 96-byte PoP |
| faucet | `faucet.leios.play.dev.cardano.org`, `/send-money` and `/delegate`; the API key is a file under `~/.config/bean/`, never pasted into logs |

#### Topology (current)

- darwin-2 is behind NAT with no IPv6 and has no public port. Since 2026-12-06 05:07Z it reaches the
  network through two netcup hosts, P1 (`x.zw3rkpool.com`) and P2 (`y.zw3rkpool.com`), which run the
  W49 bean light relay (`bean-relay-leios`, NixOS/colmena, bean-ops `cloud/relay-netcup/`, Leios
  fan-out on `:3003`, P1<->P2 swarm on). The producer dials them over the authenticated backhaul:
  the supervisor passes `--relay x.zw3rkpool.com:4003,y.zw3rkpool.com:4003` (ONE comma list; a
  repeated `--relay` replaces the previous value) and sets `-Djava.net.preferIPv4Stack=true`.
  Fly is gone (`bean-relays` destroyed 2026-12-06). The Hetzner relay-4 serves preview and preprod only.
- The reverse ssh tunnels to `darwin-2:3003` (`~/bean/leios-netcup-tunnel.sh <ip>`) are retired.
  The script stays on darwin-2 as the fallback: if the relays fail, stop `bean-relay-leios` on the
  host (it owns `:3003`) and start the script for that host's IP.
- Each pool registers a DISTINCT relay port, because ledger-peer promotion is about one per 3 h
  per address per node: BEAN1..BEAN10 on `3003..3012`, JAVA0..JAVA9 on `3013..3022`, host
  `x.zw3rkpool.com`/`y.zw3rkpool.com`. P1 and P2 redirect `tcp 3004-3022` to `:3003` through the
  nft table `inet zw3rk-relay-ports`, declared in the NixOS config.
- Verify reachability with `cardano-cli ping` from darwin-5 against both hosts. A successful V17
  handshake proves the relay; it does not prove anyone pulls from us. The producer's own `[relay]`
  self-check (every ~10 min) lists all 40 pool/relay pairs and whether each carries our tip.
  The ping reports PeerSharing `Disabled` because that is the probe's own proposal.

#### darwin-5 local-root probe (orphan storms)

When our blocks are forged but not adopted, ask the Haskell reference node directly instead of
reasoning about diffusion. Point darwin-5 at darwin-2 as a local root with
`topology-d2probe.json` (kept in darwin-5's config dir), restart the node, and read its log:
`HardForkEnvelopeErrWrongEra` means we forged the wrong era; `AddedToCurrentChain` with our hash
means adoption. 0 lines of `is pulling our chain` on our side means nobody dials us. A block that
appears only on darwin-2 and never in darwin-5's chain is an orphan; compare tip hash at equal
slot.

#### ssh to darwin-2 when the agent fails

The ssh agent sometimes answers "communication with agent failed" (id_rsa is not authorised on
darwin-2; a locked laptop screen also refuses new logins). Use the key files and no agent:

```bash
ssh -o BatchMode=yes -o IdentityAgent=none -i ~/.ssh/id_ed25519 \
    -o ProxyCommand='ssh -o BatchMode=yes -i ~/.ssh/id_rsa -W %h:%p aarch64-darwin-1.lan' \
    <user>@aarch64-darwin-2.lan
```

Plain `-J` can time out in the banner exchange. Always wrap in `timeout`.

#### W49 BLS seating: key registered in epoch R seats from R+3

SNAP runs before POOLUPDATE at the boundary, the stamp is `succ e`, and the committee reads the
set snapshot. A key registered in epoch R is therefore keyless in epochs R+1 and R+2 and keyed
from R+3. All 20 pools registered W49 BLS keys in epoch 9, so they were KEYLESS in epoch 11 (84
seats, tau 3/4, a correct log line) and seat in epoch 12. A same-key relay re-registration keeps
the stamp; a changed key does not. The warning text still says "two boundaries" (it is three).
Check at an epoch start: `KEYLESS` lines in the producer log, then own votes in certificates.

#### Respin checklist (W49 lessons)

1. Verify the LIVE config against the repo before preparing anything: fetch the book's
   `environments-pre/leios` and compare `systemStart`, shelley/dijkstra hashes, first era and
   `MinNodeVersion`. Do not trust the release note or `testnet/config`. Re-check on any upstream
   tag move (`rc-2026w49` moved once).
2. Start a keyless follower (darwin-3) on the live config to tip and compare stake distribution and
   UTxO with darwin-5 BEFORE respinning the producer.
3. Respin darwin-2: stop pool-guard, auto-delegate, supervisor and the Leios JVM by exact PID; move
   `db/leios` aside as `leios-abandoned-<gen>-<UTC>` (the pruner and disk guard skip that name);
   deploy the bundle; fresh sync; check `leios wire: W49`.
4. Registration order: Conway-era registration without BLS first, then the W49 BLS re-registration
   via `bean-wallet pool-registration-transaction` once the chain is Dijkstra. Read-back of
   Dijkstra pool state is unavailable: verify with `cardano-cli debug transaction view` on darwin-5.
5. After the governance HF, confirm darwin-5 reports `AddedToCurrentChain` for our hashes, with 0
   `WrongEra`, before treating the producer as healthy.
6. Do not restart darwin-2 in a leader slot. Deploy in a leader gap.

### Previous respin, 2026-10-18 (W42)

Source: iohk-nix `d68984be9f18e8a17afed32adf43a0e7cf7ecd70`, `cardano-lib/leios/`. The files are
taken as published. `book.play` `environments-pre/leios` still serves the abandoned 2026-09-07 set.
A supervisor whose genesis watcher fetches that URL will reinstall it over this set. Pin the
verified files in bean-ops, or point `CFG_URL_BASE` at a source that serves them, before starting
the producer.

| parameter | value |
|---|---|
| systemStart | `2026-10-18T00:00:00Z` (`1_792_281_600_000` ms). Named fallback `SlotTime.forNetwork("leios")` |
| epochLength | 21600 slots (6 h), slotLength 1 s. Unchanged from 2026-09-07. Named fallback `EpochSchedule.forNetwork("leios")` |
| securityParam k | 108 |
| activeSlotsCoeff f | 0.05, so `3k/f = 6480`. `ForecastHorizon.EraParams.LEIOS` is unchanged |
| shelley blake2b-256 (η0) | `d1b19e006c1198fb7ac9d53073c1a9f77acb1a9474c92310006ae4418290cda3` |
| network magic | 164. Relay `leios-node.play.dev.cardano.org:3001` (`NetworkTarget`) |
| TestDijkstraHardForkAtEpoch | 0 |
| dijkstra genesis | 24 top-level keys, generation W42. Boot banner `rc-2026w42` |
| genesis pool | `6f1b0794…` under `extraConfig.stakePools` |
| keyDeposit / poolDeposit / minPoolCost | 2,000,000 / 500,000,000 / 170,000,000 |
| maxBlockBodySize | 90,112 |
| slotsPerKESPeriod / maxKESEvolutions | 129600 / 62 |
| protocol tau | 0.2. Leios quorum `leiosQuorumStakeThreshold` is 0.75, not this tau |
| leios periods | announcement 1000 ms, vote 4000 ms, diffusion 7000 ms, committee 900 |
| EB limits | references 40,000 B; txs 260,000 B; ref scripts per EB 1,048,576 B |
| LeiosMinOfferLead | 1200 in the published config (`ouroboros-leios` `07e857b1` `testnet/config/config.json:30`, the same file `book.play` `environments-pre/leios` served when fetched 2026-10-26T08:18Z; iohk-nix PR #621). `d68984be` did not set it. bean's `--leios-min-offer-lead` default is 3600, which the darwin-2 immutable lag (2116 to 3345 slots) never reaches, so every offer was held. The darwin-2 supervisor passes 1200 since the 2026-10-27 reload. The proto-devnet uses 30 |
| assertion flag | `-Dcardano.bean.leios.prototype=w42` asserts the 24-key file. It does not select the generation. `-Dcardano.bean.leios.w42.allowIncomplete` is ignored |

A boot that loaded a shelley genesis derives `systemStart` and `epochLength` from that file. The
named fallbacks above are what a genesis-absent `--network leios` path uses. A proto-devnet with a
different `systemStart` or `epochLength` keeps its own. On this respin `S_EB-tx` is 260,000, so
`2·(90,112 + 260,000) = 700,224`, still below the 24,090,112 mempool floor. The budget sized at
boot stays that floor unless governance raises `maxEndorserBlockTxsSize` above about 11.95 MB.

### Previous respin, 2026-09-07 (W36, abandoned)

| parameter | value |
|---|---|
| systemStart | `2026-09-07T00:00:00Z` |
| epochLength | 21600 slots (6 h), slotLength 1 s |
| keyDeposit | 2,000,000 |
| poolDeposit | 500,000,000 |
| minPoolCost | 170,000,000 |
| slotsPerKESPeriod | 129600, maxKESEvolutions 62 |
| tau | 75% stake |

Stake snapshot lag is **2 epoch boundaries** (a delegation at 01:30Z in epoch 20 first counted in
the epoch 22 committee).

### Endorser-block limits on the abandoned chain (from `dijkstra-genesis.json`, read 2026-09-21)

| parameter | value |
|---|---|
| `maxEndorserBlockTxsSize` | 1,000,000 |
| `maxEndorserBlockReferencesSize` | 100,000 |
| `maxRefScriptSizePerEndorserBlock` | 4,000,000 |
| `leiosCommitteeSize` | 900 |
| `leiosQuorumStakeThreshold` | 0.75 |
| `maxBlockBodySize` (shelley) | 90,112 |

These are **governed** since w36, so they can change without a node release. bean's Leios mempool
budget is derived from them — `2·(S_RB + S_EB-tx)` = 2,180,224 B on that chain, floored at the pinned
24,090,112 B (`FullNodeMain.leiosMempoolBytes`). Nothing to do unless `maxEndorserBlockTxsSize`
rises above ~11.95 MB — and then a **restart**: the mempool budget is sized once at boot. The other
governed values (committee size, τ, the EB limits, the three period lengths) are followed at runtime
since L-GOVPARAM: an enacted change is in force from the first slot of the epoch it is enacted into,
and the node logs `enacted parameter change in force from epoch N`. That tracking needs the RATIFY
monitor (a from-genesis boot with `conway-genesis.json`, or a snapshot). It is held in memory: a
restart that does not re-cross the enacting boundary (a checkpoint resume) starts again from the
genesis values — the same limitation as the RATIFY seed's own candidate pparams.

### prototype-2026w38 (released 2026-09-20, build succeeded 23:03Z)

**bean needs NO state wipe for w38.** The release requires one for `cardano-node` because its
`LeiosDb` split into `leios.vol.db` / `leios.imm.db` under new names, and an existing chain with
certified blocks then dies on `resolveAndApplyLeiosClosure: failed to resolve closure
LeiosClosureMissing`. bean has no `LeiosDb` at all (its Leios store is `db/<net>/eb-txs`), and the
changelog states there is **no serialization or wire-format change** — so this is not a respin and
w37/w38 peers stay interoperable. Do not wipe darwin-2 for this release.

**`eb-txs` retention follows the same split (S-EBTX-GROW).** bean keeps the closures of certified
EBs (upstream's `leios.imm.db`) and collects every other EB once it is below `min(settled tip,
UTxO fold point)` (upstream's `leios.vol.db` GC). This runs under the archival default. The
certified marks are in memory, so after each restart nothing is collected until the from-genesis
boot re-fold finishes (log line `eb-txs: uncertified-EB collection waits ...` until then). The file
was 2.05 GB on 2026-08-28 and 3.0 GB on 2026-09-16 before this change.

Expect **Leios lulls while the network upgrades**: every `cardano-node` operator who takes w38 must
wipe and re-sync, which removes them from the announcing/voting set for the duration. A lull with
`eb_announcement_hash: null` across the recent chain is the network, not bean — see §6.

The three w38 changes were reviewed against bean on 2026-09-21: the LeiosDb work needs nothing;
mempool-from-parameters landed as `dd4ea74a0`; multi-BLS-key voting landed as `d479294ce`.

### Rotating a pool's Leios BLS key without going dark

A registered `leios_key` expires after
`ceil(maxKESEvolutions × slotsPerKESPeriod / epochLength) + 2` = **374 epochs ≈ 93 days** on this
network, and a lapsed key does **not** free the seat — the pool keeps its committee weight and
simply cannot use it. Since `d479294ce`, `leios-bls.skey` may hold a **JSON array** of key
envelopes as well as a single one:

```json
[
  { "type": "...", "description": "", "cborHex": "5820<previous>" },
  { "type": "...", "description": "", "cborHex": "5820<current>" }
]
```

bean votes with whichever key the seat names, so keeping the previous key alongside the new one
carries the pool across the rotation. The seat names the key frozen into the stake snapshot, not
the live registration (VOTE-COMMITTEE-LIVE-KEYS, the same rule the network and bean's certificate
check use): a key registered in epoch N is seated from **N+2**. Until then the seat keeps the
previous key (or stays keyless, if the pool had none), so keep the previous key in the file for at
least two epoch boundaries after the registration. A node holding only the new key does not vote
for the pool in that window, by design: its votes would not verify for anyone else. A single-envelope file is
unchanged and still loads as exactly one key. Every envelope must be valid — one malformed member
fails the load rather than half-configuring the pool.

Because the array is previous-first, **the registration tool refuses to pick for you** — pass the
current key with `--pubkey` (see "Registering a Leios voting key" above).

(The "every envelope must be valid" guarantee above only became true with L-ENVREGEX on
2026-09-25. Before that the loader matched envelopes with a regex and silently SKIPPED a member
whose `cborHex` held a non-hex character, was empty, or had a misspelled key — dropping a key with
no error while this runbook said otherwise.)

---

## 4. What runs on darwin-2, and what does not survive a reboot

`crontab` is blocked from ssh sessions by macOS TCC. The house pattern is **detached bash loops
reparented to PID 1**. None of them survive a reboot — after any restart, relaunch by hand:

```bash
cd ~/bean/leios      && nohup ./leios-supervisor.sh      >> supervisor.log          2>&1 &
cd ~/bean/leios-flood && nohup ./leios-flood-forever.sh  >> flood-forever-loop.log  2>&1 &
cd ~/bean            && nohup ./auto-delegate-loop.sh    >> auto-delegate-loop.log  2>&1 &
cd ~/bean            && nohup ./disk-guard-loop.sh       >> disk-guard-loop.log     2>&1 &
```

Ports: Leios node `:3003`, preview `:3001`, preprod `:3002` — all three co-located on the 16 GB
box, all three killed together when the volume filled.

`pgrep -f leios-supervisor` **matches the ssh command string itself** and will over-count. Use
`pgrep -f "leios-supervisor.sh"` with the extension.

The supervisor's prose header names a bundle (`cardano-bean-030498a47`) that is **not** the live
`BUNDLE=` assignment. Read the assignment, never the comment.

A supervisor restart adopts a live producer and waits for it to exit. Re-pointing `BUNDLE` and
restarting the supervisor does not start the new bundle. deploy = stop the producer by its marker
(never `pkill -f FullNodeMain`), and the adopting supervisor launches `$BUNDLE`. When the adopted
pid's binary is not `$BUNDLE`, the supervisor logs that path next to `$BUNDLE`.

---

## 5. Disk — what actually fills the volume

The volume is 228 GiB. It reached 99.5% on 2026-09-13 and took down all three nodes at ~01:00Z;
sshd then could not allocate sessions, which presents as `Permission denied (publickey…)` and looks
exactly like a key/agent problem. **A sudden total ssh lockout on this box is a full-disk symptom
until proven otherwise.**

Measured breakdown of `~/bean` (137 GB at the time):

| source | size | note |
|---|---|---|
| stale chain DBs | 16.2 GB | `db/leios-oldchain-*`, `-staleGenesis-*`, `-stale2-*` |
| diverged chain kept for RCA | 5.1 GB | `leios-db-diverged-2026-08-30` |
| old heap dump | 5.2 GB | `preview-oom-heapdump-20260803*.hprof` |
| unrotated diagnostic logs | 9.5 GB | `forge-adoption*.log`, `node.log` |
| all 91 bundles | **28.4 GB** | ~320 MB each — **not** the main consumer |

**`du -sg` rounds every directory up to a whole GB** and will wildly overstate a set of many small
directories; use `du -sm` and divide. This produced a false "138 GB of bundles" reading.

Bundles are mostly **not** disposable: the supervisor carries a documented `ROLLBACK: BUNDLE→…
(retained)` ladder, 32 entries in the current file and 60 more named only by superseded `.bak-*`
supervisors. Only 5 bundles (1.6 GB) were referenced by nothing. Do not mass-prune bundles.

`~/bean/disk-guard.sh` + `disk-guard-loop.sh` now prune at 80% and harder at 90%, every 15 min.
The guard reads the live bundle from `ps`, honours the rollback ladder, never touches `db/leios`,
and rotates logs by copy-then-truncate so the writer's fd stays valid.

### The guard, as actually installed (2026-09-14)

`~/bean/disk-guard.sh` driven by `~/bean/disk-guard-loop.sh` (detached, PPID 1, every 900 s).
The guard runs on **every** tick, not only when the disk is high: log growth is the dominant
driver and waiting for 80% is waiting until the problem is large. Above 90% it escalates to
`KEEP_BUNDLES=3 LOG_MAX_MB=128`.

Four defects were found and fixed only after it had been "installed" for 19 hours without ever
executing for real — it would have failed at the first line that mattered:

1. `mapfile` does not exist in macOS bash 3.2, so the bundle loop aborted immediately. The guard
   was inert the whole time and its log showed nothing but an old dry run.
2. Rotation by `cp` + truncate **reclaims nothing** (same bytes, twice) until an old copy ages
   out. It now writes `gzip -c … > …1.gz`, which frees space on the spot.
3. Extracted bundles carry the tarball's **1980 timestamps**, so "keep the newest 8 by mtime"
   does not protect a freshly staged bundle — the guard proposed deleting `fc8450095`, the
   staged deployment candidate. `~/bean/disk-guard.keep` is an explicit never-prune list.
4. Bundle JDKs contain read-only conf trees; `rm -rf` alone leaves a half-deleted directory.
   The guard now does `chmod -R u+w` first.

Verify a change to it with `DRY_RUN=1 bash ~/bean/disk-guard.sh`, then run it twice: the second
run must be a clean no-op.

### Boot persistence is NOT achievable from ssh

`launchctl bootstrap gui/$UID` fails with **`125: Domain does not support specified action`** —
the box has **no Aqua login session** (`who` is empty), and there is no passwordless sudo for a
LaunchDaemon. The pre-existing `com.bean.producer-supervisor.plist` documents the same finding.
`~/Library/LaunchAgents/com.zw3rk.diskguard.plist` is installed and will load at the next GUI
login, but must not be relied on.

**After every reboot, run `~/bean/bean-boot.sh`.** It is idempotent and starts only what is down:
the Leios supervisor, the flood supervisor, the auto-delegate loop and the disk guard. It
deliberately does NOT start preview or preprod, which sit outside the Leios standing authority.

The disk filling once already took down all three nodes *and* sshd; the guard only helps if it is
running, so this one command is the thing that must not be forgotten.

**Truncating `~/bean/leios/node.log` destroys history other tools mine.** The Flood Throughput
Watch rebuilds its mempool series from `REVALIDATE` lines in that log; truncating to the last 50 MB
cut its samples from 7,932 to 848. Archive the matched lines before truncating if the series
matters.

---

## 5b. flyctl IS available — via nix

> HISTORICAL: the Fly app `bean-relays` was destroyed on 2026-12-06; only the suspended
> `bean-sentry-preview` remains. Keep this section for that app.

`flyctl` is not on `PATH` on either host. That is **not** a dead end and must not be reported as
"relay status unavailable": per the standing ground rules, one-off tools come from nix.

```bash
TOK=$(grep -E 'access_token' ~/.fly/config.yml | sed -E 's/.*access_token: *//; s/^"//; s/"$//')
FLY_API_TOKEN="$TOK" nix run nixpkgs#flyctl -- status -a bean-relays
```

Two gotchas: `nix run nixpkgs#flyctl` alone reports **"no access token available"** even though
`~/.fly/config.yml` holds one — the nix-run binary does not pick the config up, so pass
`FLY_API_TOKEN` explicitly. And the first invocation downloads the derivation, so give it a
generous timeout.

Verified 2026-09-15: 6 relay machines (sin, sjc, fra, iad, nrt, gru), all `started`, version 52.

## 6. Log reading discipline

`~/bean/leios/node.log` exceeds 5 GB. **Never full-file grep.** Copy a bounded tail first:

```bash
tail -c 40000000 ~/bean/leios/node.log > /tmp/l.log   # then grep the copy
awk '/🫘/{f=1} f' /tmp/l.log > /tmp/boot.log          # slice at the last boot banner
```

Under load a 20 MB tail can exceed a 300 s ssh timeout; drop to 6 MB.

**The canary is `grep -ac UNOBTAINABLE` and `grep -ac closure-gap` — both MUST be 0.**

Cumulative counters must be read as **marginal rates between samples**, never as a rate.

### Overlay stalls are normal and self-resolving

The Leios overlay stalls repeatedly while Praos keeps advancing. Signature: `RBs announced`,
`votes received` and `EBs received` all frozen across consecutive 1-minute status lines, with
`certs ready` decaying to 0. Twenty observed; every one self-resolved in **~44–90 min** with no
intervention. Start times are irregular (intervals from 1h38m to 2h27m) — **do not forecast them**;
a two-hour cadence appeared to hold twice and then broke.

Confirm with several timestamped samples before calling a stall; two identical readings a minute
apart are not evidence.

---

## 7. Shell gotchas on this box

- No `python3`, no `timeout`, no `strings`. `perl` works.
- macOS ships **bash 3.2** — no `mapfile` / `readarray`.
- `ps -eo rss` requires an entitlement and fails.
- **Do not patch remote files through nested ssh quoting.** A heredoc sent that way silently did
  not apply, and the failure was only caught by a follow-up `grep -c`. `scp` the file down, edit it
  locally with asserted anchors, `scp` it back.
- Unix socket paths over ~104 bytes fail to bind; deep worktree paths trip this.
- Pool ids: `pool.id` holds **bech32**, while ledger/log output is **hex**. Convert with
  `cardano-cli conway stake-pool id --output-format hex --cold-verification-key-file cold.vkey`
  before comparing, or you will conclude zero pools are registered when all ten are.

---

## 8. Balances snapshot (2026-09-14, via `bean-wallet balance`)

41 addresses, 27 UTxOs, **239,926.71 ADA** total.

| wallet | ADA | | wallet | ADA |
|---|---:|---|---|---:|
| BEAN1 | 7,580.97 | | JAVA0 | 9,266.35 |
| BEAN2 | 19,058.81 | | JAVA1 | 9,259.90 |
| BEAN3 | 19,047.24 | | JAVA2 | 9,253.29 |
| BEAN4 | 19,036.01 | | JAVA3 | 9,245.53 |
| BEAN5 | 19,026.09 | | JAVA4 | 9,239.74 |
| BEAN6 | 18,893.74 | | JAVA5 | 9,494.54 |
| BEAN7 | 9,170.51 | | JAVA6 | 9,489.75 |
| BEAN8 | 9,163.57 | | JAVA7 | 9,484.46 |
| BEAN9 | 9,156.30 | | JAVA8 | 9,479.01 |
| BEAN10 | 9,150.19 | | JAVA9 | 9,472.73 |
| RESERVE | 6,954.51 | | KALX0–9, LISP0–9 | **0.00** (all 20 unfunded) |

BEAN1 is the flood funder and is drained relative to its siblings. Fund pool registrations from
`RESERVE` (`FUNDER=RESERVE` in `~/bean/reg-leios-pool.sh`) — BEAN1 is one of the 40 flood wallets
and the generator will spend the UTxO mid-build, producing `BadInputsUTxO`.

---

## 9. Deploying the 2026-09-28 σ fixes to a snapshot-booted node

Two defects survive in a node that was booted from a snapshot **before** those fixes. Deploying the
new build does not, by itself, repair either one. This check is read-only. It does not submit, and
it does not re-seed. Run it only against a node whose socket you started. Do not point it at a
producer you did not boot for the test.

`cardano-cli` still cannot query a Dijkstra ledger (section 1). The check speaks Node-to-Client
itself (`LocalStateQuery`: epoch, `GetFilteredDelegationsAndRewardAccounts`, `GetUTxOByTxIn`). It
compares those answers with public Koios. Magic-164 has no public Koios. Use the check on preview,
preprod, or mainnet. On darwin-2 the re-seed and the kill-switch below still apply; there is no
Koios oracle.

Build the classpath once, from a bean checkout:

```bash
nix develop -c gradle :node-app:leiosClasspath
```

Then, with at least one stake address and one datum-hash input that the node still holds:

```bash
scripts/deploy-gate-check.sh check \
  --socket /path/to/node.socket \
  --network preview \
  --era 6 \
  --stake-address stake_test1... \
  --tx-in <txid>#<ix>
```

The operator command is `check` only. The script rejects `serve`, `scan`, and `rebuild`. Those modes
bind a socket or write a store, so they are not this tool. They live in the bench harness
`DeployGateHarnessMain`. That harness refuses a socket path that already exists, and it refuses an
`--out` that exists and is non-empty. Do not point either one at a live socket or a live store.

`--network` selects the magic and the Koios host (`preview`, `preprod`, `mainnet`). Pass `--era 7`
on a Dijkstra tip. Conway is era 6. Exit 0 means both lines are NOT AFFECTED. Exit 1 means at least
one is AFFECTED. Exit 2 is usage.

Pick a stake address that still has a reward at the node's epoch. The Koios figure is the sum of
`account_reward_history` rows whose `spendable_epoch` is that epoch (the credit the boundary
applied). An account that has already withdrawn that credit is 0 on a correct node too — do not
use it. Pick a `--tx-in` whose output carries a datum hash (not an inline datum). Koios `tx_info`
is the expected hash. The input must still be unspent at the node's tip, or the node has nothing
to serve.

### FEE-POT-UNDERCREDIT

The node under-credited the fee pot, so reward balances stay low. The first full withdrawal is then
rejected (`IncompleteWithdrawals`, issue #204) because validation is enforced by default.

- **AFFECTED.** `node` is below `koios` for that account and epoch. The evidence line says
  `node is low (re-seed)`. Restarting the same db does not fix it. Re-seed (below).
- **NOT AFFECTED.** The balance equals Koios. No re-seed for this bug.

### SNAPSHOT-DATAHASH32

Tag-3 (ada-only plus a datum hash) outputs were stored with each 8-byte word reversed. A script
that needs that datum fails phase-2. A fixed build rebuilds the store on boot when the generation
manifest is missing or is not `tables-v2`. A node still serving the old `utxo.idx` / `utxo.dat`
pair, with no `tables-v2` manifest, is still affected.

- **AFFECTED.** The hash from `GetUTxOByTxIn` differs from Koios. The evidence line says
  `tag-3 word swap` when the difference is exactly those four reversed words. Boot the fixed build
  so it rebuilds the store. Do not keep serving the old pair.
- **NOT AFFECTED.** The hashes match. The store was built, or rebuilt, by the fixed reader.

### Re-seed

Do this when FEE-POT-UNDERCREDIT is AFFECTED, and whenever you are about to trust a db that was
folded by the unfixed build.

1. Stop the node.
2. Move the whole db directory aside. Do not resume it. The ledger checkpoint in that directory
   holds the low balances. The fixed code does not rewrite them.
3. Fetch a fresh Mithril snapshot (a new `state` plus its immutable chunks). Point the fixed build
   at that state with `--snapshot`, and at an empty db directory. Rewards and the live fee pot are
   seeded from that snapshot (`utxosFees`, not the old checkpoint).
4. Let the fixed build open the UTxO store. A legacy pair with no `tables-v2` manifest is rebuilt
   on that boot. That is what clears SNAPSHOT-DATAHASH32. Keep the moved-aside db until the check
   below is NOT AFFECTED, then delete it only when you no longer need the rollback copy.
5. Run the check again against the new socket. Both lines must say NOT AFFECTED before you follow
   with enforcement left on.

### Kill-switch

`BEAN_ENFORCE_VALIDATION=0`, or the flag `--monitor`, puts validation back in monitor mode. The
node logs a withdrawal it would have rejected, and it does not halt the follow. This is a stop-gap
while you re-seed. It does not repair reward balances, and it does not repair datum hashes. Leave
enforcement on once the check says NOT AFFECTED for both.

## 10. Diagnosing a block-path rejection (WS64 wedge forensics)

Before WS64, a block bean wrongly rejected (the #156 class: a tightened rule disagrees with the
network on one real block) reached the follow loop's generic reconnect catch. The log said only
"connection ended ... reconnecting", identical to an ordinary network blip, while the follower
reconnected and re-fetched the SAME point forever — a silent, permanent wedge. Since WS64 a
rejection on the single-peer (`--target`) follow path logs one line like this, once per block hash:

```
⛔ REJECT cause=TREASURY_VALUE block=5a5a...5a5a slot=123456789 era=CONWAY kill-switch=-Dcardano.bean.treasuryValue.blockEnforce=true, or the general BEAN_ENFORCE_VALIDATION=0 or --monitor detail="[rejection] cause=TREASURY_VALUE block=5a5a...5a5a slot=123456789 era=CONWAY switch=-Dcardano.bean.treasuryValue.blockEnforce=true, or the general BEAN_ENFORCE_VALIDATION=0 or --monitor: 5a5a...5a5a: current_treasury_value 1499999999999999 != the ledger treasury 1500000000000000 (ConwayTreasuryValueMismatch) in tx 5a5a...5a5a"
```

The `block`/`slot`/`era`/`kill-switch` fields appear twice — once in the outer forensics line, once
inside the rejecting rule's own exception message (`detail`). That is deliberate, not a bug: the
inner copy is what reaches an operator through the OLD generic "connection ended" fallback too, for
any path WS64 did not wrap. Read it once; the duplication costs nothing.

Read it left to right:

- **`cause`** — which rule rejected the block: a `MonitoredRule` name (`TREASURY_VALUE`,
  `WITHDRAWALS_DELEGATED`, `INVALID_TX_RULES`, `REF_SCRIPT_BLOCK_CAP`, `OUTPUT_ADDRESS`,
  `POOL_VRF_DUPLICATE`), `SCRIPT_INTEGRITY` (L-SDH), `PHASE2` (an `is_valid` disagreement), `HEADER`
  (CONS-1 Praos validation), or `PHASE1_BASELINE` (an always-on phase-1 rule — inputs exist,
  witnesses, value conservation, fee, size — with no opt-in switch of its own).
- **`block` / `slot` / `era`** — the rejected block's identity. This is what you hand to a Koios
  cross-check (below) or to the owner.
- **`kill-switch`** — the exact lever that would have let this block through. When `cause` names a
  `MonitoredRule` or `SCRIPT_INTEGRITY`, that property is named explicitly (it defaults OFF; it was
  only rejecting because an owner opted it in for a soak). The GENERAL switch
  (`BEAN_ENFORCE_VALIDATION=0` / `--monitor`) is always named too — it overrides every individual
  switch, including a `PHASE1_BASELINE` or `PHASE2` or `HEADER` rejection, which have no switch of
  their own.
- **`detail`** — the rule's own message: the offending tx id and the declared-vs-computed values
  (e.g. the declared `current_treasury_value` vs bean's ledger treasury above). A
  `REF_SCRIPT_BLOCK_CAP` rejection has no tx id — it is a whole-block measurement.

A wedge retries the same block on every reconnect. Only the FIRST sighting of a given block hash
logs the full line above; every later sighting logs a short repeat instead:

```
⛔ REJECT block=5a5a...5a5a slot=123456789 cause=TREASURY_VALUE repeated 41 time(s) — see the first REJECT line above for the full detail
```

Seeing the counter climb without the box recovering on its own is itself the signal to act — do
not wait for it to stop.

### Saved evidence

The first sighting also saves the raw block bytes and a small JSON sidecar — `cause`, `slot`,
`era`, `blockHash`, and (when the rule has one) the structured ledger error that fired, as PUBLIC
chain-derived values only (a treasury amount, a pool id, a VRF key hash, stake-key hashes, a tx
id — never a key) — under:

```
<db-dir>/rejected-blocks/<slot>-<blockHashHex>.block
<db-dir>/rejected-blocks/<slot>-<blockHashHex>.json
```

`<db-dir>` is `db/<net>` by default, or whatever `--db-dir` named. The directory is bounded (50
captures, 256 MiB total, oldest evicted first) and is already covered by the repo-root `/db/`
gitignore — it is node state, never commit it. A repeated rejection of the same block is NOT
re-saved (the bytes do not change on a retry); the `.block`/`.json` pair from the first sighting is
what you want.

### /metrics

`bean_block_rejections_total{rule="<cause>"}` is a per-cause cumulative counter, next to the
multi-peer gate counters (`bean_multipeer_gate_*`). Unlike the log line, it is NOT rate-limited —
every sighting counts, so a wedge keeps this climbing for as long as it is stuck. As with every
cumulative counter (section 6), read it as the MARGINAL rate between two scrapes, never as a raw
value: a non-zero rate sustained for more than a few minutes is a wedge, not a one-off divergence.

### Deciding whether to flip a kill-switch

1. **Cross-check the block against Koios first** (preview/preprod/mainnet; magic-164 has no public
   Koios — see section 9's caveat). `cardano-cli` cannot query a Dijkstra ledger (section 1); use
   `scripts/deploy-gate-check.sh` (section 9) or a direct N2C `LocalStateQuery` for the account/
   input the `detail` names, and confirm the chain's value against the `detail` line's "computed"
   side.
2. **If the network's value matches `detail`'s declared side** (bean is wrong, the network is
   right): this is a real false-reject. Flip the NAMED kill-switch (the specific `-D` property when
   one is named; `BEAN_ENFORCE_VALIDATION=0` / `--monitor` otherwise) to unwedge the node now, and
   open an owner issue citing the saved `.block`/`.json` — do not leave enforcement flipped off
   silently; this is a soak-gate regression, not routine operation (see
   `lode/reports/2026-09-24-master-remediation-checklist.md`, ISVALID-GAPS).
3. **If bean's computed side matches Koios** (the declared/network side is itself wrong, or the
   block is actually malicious): do NOT flip the switch. The rejection is correct; investigate the
   peer instead (a stale/malicious upstream), not bean's rule.
4. Prefer the NAMED per-rule switch over the general one when one exists — it unwedges this one
   rule while every other rule (including baseline phase-1 and phase-2) keeps enforcing.
   `BEAN_ENFORCE_VALIDATION=0` / `--monitor` is the blunt instrument: it disables ALL block-path
   enforcement, including the baseline rules that have protected every mainnet block so far.

## Ratify gap — a skipped boundary enacts nothing

This sits with section 9 (deploying the σ fixes to a snapshot-booted node) once that section is on
the tree. A boundary that throws inside `applyBlock` before the pulser freeze is stored leaves
every later epoch with no freeze for the previous epoch. The monitor then enacts nothing. That is
fail-closed. It is not quiet.

Each such epoch logs one WARNING, and adds one to `missingPulserEpochs` (the same kind of counter
as `skippedEnactments`):

```
RATIFY-monitor epoch E: no pulser frozen for E-1; enacting nothing; restart from a checkpoint with a sidecar or refold to recover
```

A second block in the same epoch does not log again. The next epoch does. Missed enactments miss
deposit returns, so reward balances drift, and the drain rule can then wedge the node. Do not keep
following on that process.

Recovery:

1. Stop the node.
2. If the db has a pulser-freeze sidecar for the settled tip, resume from that checkpoint. A TRUST
   resume without the sidecar is refused.
3. If there is no sidecar, do not resume that db. Move it aside and refold: boot from a fresh
   snapshot, or from genesis, so the monitor freezes a pulser at the next boundary it completes.
4. Confirm the WARNING has stopped. Restarting the same process without a sidecar or a refold logs
   the same WARNING on every later epoch.

## Empty bodies — the forge signed empty bodies because the ledger did not advance (NDC-B22)

A forge signs an EMPTY body and announces no EB when the ledger has not crossed into the forging
slot's epoch, or when a wired epoch source reports no epoch. One is normal at the first forge of an
epoch. A run of them is a stalled ledger fold (sigma-fold stall). Grep a bounded tail (section 6)
for `[forge-empty-body]` (WARNING from the second consecutive boundary one; for epoch-unknown, the
first and every 10th consecutive), the `boundaryEmpty=N epochUnknownEmpty=M` fields on the
`🌿 forge tick` line, or the `/metrics` counters `bean_forge_empty_body_boundary_total` and
`bean_forge_empty_body_epoch_unknown_total`; read a rising counter as a marginal rate between
samples. The counters tick only while the mempool holds transactions. The same strings serve a
mainnet node-1 producer (there is no separate mainnet runbook under `lode/runbooks/`).
## Committee rules after the pulser sidecar format 5 (NDC-B11)

The pulser-freeze sidecar is format 5 (additive; `PulserFreezeSidecarStore` 4 to 5, arity 7: a null
hot key marks a resigned member, plus a trailing `markersKnown` flag). A format 4 sidecar still
loads, but it cannot say which members had resigned. The first TRUST resume from one therefore
reads the committee as UNKNOWN: the committee rules (tag-14/15 certificates, committee voters) are
skipped, not refused, and the node logs one WARNING `NDC-B11 TRUST resume from a pre-marker (format
4) sidecar`. The next checkpoint stores `markersKnown=false`, so every later TRUST resume stays
UNKNOWN too.

After rolling this build out, do one fresh fold or snapshot boot per producer so the committee rules
arm. W42-7: if that work changes the sidecar again, it must bump to format 6.
