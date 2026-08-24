---
type: Research
title: "Leios prototype-2026w34 adaptation — what bean must (and must not) change"
date: 2026-08-24
---

# prototype-2026w34 — gap analysis against bean's w32 pin

> **Headline first:** the w34 release notes state, verbatim: *"No serialization or
> wire-format change since w32 — update in place, no respin."* There was **no w33
> release** (the tag list goes w32 → w34). Bean is pinned at w32 semantics
> (announcement = era-tagged RB header, w32-only committee from on-chain
> `leios_key`, registered operator BLS key), so **nothing on the wire breaks**.
> The w34 delta is behavioural and operational; the adaptation list below is
> correspondingly short, and every [BREAKS-ON-RESET] candidate examined came up
> empty.

Companion notes: [w30-delta.md](w30-delta.md) (the `leios_key` pool-params delta),
[respin-wire-2026-07.md](respin-wire-2026-07.md) (vote/cert/EB/RB formats — still
authoritative), [w32-respin-desync-rca.md](w32-respin-desync-rca.md) (the announcement-
shape change bean fixed in `7e65ef25a`).

## Source pins — what "w34" is

| release | tag target | released | notes |
|---|---|---|---|
| prototype-2026w32 | `3534e70` | 2026-08-10 07:35 UTC | **respun** the chain — the currently-live musashi (magic 164, `startTime` 1786060800 = 2026-08-07 00:00 UTC, Water phase) |
| *(no w33)* | — | — | tag does not exist |
| prototype-2026w34 | `875a19c` | 2026-08-23 15:47 UTC, signed ch1bo | **update in place, no respin** |

The node-affecting changes live in the pinned `IntersectMBO/ouroboros-consensus`
(`leios-prototype`) and `IntersectMBO/cardano-node` trees, not in the
`ouroboros-leios` repo itself; the `prototype-2026w32...prototype-2026w34` compare
there is 88 files of workflows/site/devnet/trace-verifier plus one
`testnet/config` re-pin (§1g).

---

## 1. What w34 changes (with evidence)

### a) High-throughput mempool: readers/adders decoupled from revalidation — [consensus#2229](https://github.com/IntersectMBO/ouroboros-consensus/pull/2229)

> "Revalidating against a new tip used to hold the mempool state for the whole
> pass. The bulk now runs off the lock against a snapshot, leaving only a bounded
> residual under it — the committed state is byte-identical, and reader stall no
> longer grows with occupancy."

Prototype cut of consensus#2148. Internal performance; **no wire, no semantics
change**. Adds `mempool-state-bench` + QSM regression tests upstream.

### b) Own vote cast no longer waits on inbound vote verification — [consensus#2225](https://github.com/IntersectMBO/ouroboros-consensus/pull/2225)

> "`addVote` ran the BLS pairing inside the STM transaction … a producer's own
> ready vote could sit 5–10s and miss the window. Now: dedup peek → validate in
> plain IO → short insert. A/B on a live musashi producer: p90 5.91s → 2.14s, max
> 10.08s → 3.12s, holds over 5s 114 → 0."

Internal to the Haskell node's vote pipeline. **Network-visible effect:** peers'
votes now arrive ~3× faster, so quorum (and therefore certificates) form earlier
in the vote window.

### c) `LeiosNotify`: stale-OCIN announcements accepted-and-ignored — [consensus#2179](https://github.com/IntersectMBO/ouroboros-consensus/pull/2179), fixes [#1029](https://github.com/input-output-hk/ouroboros-leios/issues/1029)

> "An announcement whose OCIN our immutable tip has revoked is now accepted and
> ignored instead of disconnecting the peer — an honest peer may simply be
> behind. Removes a source of spurious disconnects; **a w32 peer still drops the
> connection.**"

OCIN = operational-certificate issue number carried by the announcing RB header
(the w32 `MsgLeiosBlockAnnouncement` payload). Purely a receive-side validation
policy change in `LeiosDemoLogic` — **no wire change**. The mixed-fleet asymmetry
matters: until relays run w34, a peer that considers an announcement's OCIN
revoked disconnects the *sender*.

### d) `db-analyser` learns Leios chains — [consensus#2181](https://github.com/IntersectMBO/ouroboros-consensus/pull/2181), part of [#1023](https://github.com/input-output-hk/ouroboros-leios/issues/1023)

Opens the LeiosDb via `--leios-db` (or `--stubbed-leios-db`), "applies EB
closures in the ledger-state analyses and verifies certificates on the
full-application path". Tooling only — but it is the first upstream **offline
oracle** for exactly the fold bean implements (EB-closure application + on-chain
cert verification).

### e) `tx-firehose` transaction shaping — [cardano-node#6658](https://github.com/IntersectMBO/cardano-node/pull/6658)

`--outputs-per-tx N` derives input counts so steady-state txs are N-in/N-out at
constant size and constant UTxO-set size — "a way past the tx/s ceiling on byte
throughput". Load-generator only, but it changes the **load profile** bean sees
on musashi: fewer, fatter, constant-size txs; sustained byte throughput up
(Earth-phase peak was already 26.8 TxkB/s vs 4.51 on mainnet, per the
2026-08-20 "MusashiNet Earth phase" blog post; Water is explicitly the
parameter-exploration phase).

### f) Known issue: sync-from-genesis can hang — [#998](https://github.com/input-output-hk/ouroboros-leios/issues/998)

> "Syncing from genesis still may get stuck sometimes. Workaround in #998, or
> sideload from the IOG relays. A caught-up node is unaffected."

The hang is in the *Haskell* node's SQLite LeiosDb (orphaned `ebs` rows with
`missingTxCount ≥ 0` referencing missing txs; the workaround is two `DELETE`s).
Bean's store is its own (`LeiosRelayStore` + sidecar closures) and is not
affected directly — but relays that are themselves re-syncing can serve
degraded EB closures.

### g) `testnet/config` re-pin in the compare — already live, NOT a new respin

The only `testnet/config` commit in the tag range is `91b9a643f` "Re-pin testnet
config", 2026-08-11 — the **w32 respin's** config, committed one day after the
w32 release cut. It describes the chain bean has been following and producing on
since 2026-08-07. For the record (all already in force):

- `byron-genesis.json`: `startTime` 1782864000 → **1786060800**; `k` 432 → **108**.
- `shelley-genesis.json`: `epochLength` 86400 → **21600** (6-hour epochs);
  `genDelegs` replaced by `extraConfig.{initialFunds,stakeCredentials,stakePools}`
  — the genesis stake pool entry carries `"leiosKey": null`.
- `conway-genesis.json`: `govActionLifetime` 30 → 120; `extraConfig.{delegs,initialDReps}`.
- `config.json`: `MinNodeVersion` → `11.1.0-prototype-2026w32` (the Haskell
  node's *self*-check, not a peer check); LedgerDB `Snapshots` schema reshaped;
  new genesis hashes.
- `peer-snapshot.json`: re-pointed at the new chain (`NodeToClientVersion` 23).

**No `systemStart` change lands with w34** — bean's reset-supervisor wipe
trigger will (correctly) not fire.

---

## 2. What bean implements today (the w32 pin)

### Wire (demo/prototype protocols — what musashi actually speaks)

- `DemoLeiosNotify` — mux id **18**, keys 0–5; the key-1 announcement decodes
  **both** shapes (pre-w32 `[ebHash, ebSize]` and w32 `[eraIdx, #6.24(rbHeader)]`):
  `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/DemoLeiosNotify.java:33-70`
  (fixed live in `7e65ef25a`, 2026-08-20, verified against captured magic-164 bytes).
- `DemoLeiosFetch` — mux id **19**:
  `.../demo/DemoLeiosFetch.java:53`.
- Intake loop `.../demo/LeiosEbFollower.java`: offers → hash-verified fetch +
  full-closure pull with escalation ladder; votes → store; **bare announcements
  are ignored** (`default -> { /* bare announcement — nothing to fetch */ }`,
  `LeiosEbFollower.java:477-479`); silence watchdog + reconnect-with-backoff
  (`a5675ae6f`). Resource ceilings: `MAX_TXS_PER_EB = 13_888`,
  `MAX_VOTES_PER_MESSAGE = 65_536`
  (`.../leios/LeiosResourceLimits.java:32,49`).

### Voting / producing

- Bean learns "RB X announced EB Y" from **adopted ChainSync headers**, not from
  the LeiosNotify key-1 message: `node-app/.../node/FullNodeMain.java:2520-2527`
  wires `LeiosAnnouncementBlockSink` into the follow sink, which calls
  `LeiosProducerService.onRbAnnouncement`
  (`node-app/.../node/LeiosAnnouncementBlockSink.java:149`). Adopted headers
  pass the full ChainSync header validation (opcert/OCIN included) first.
- Vote gates (caller policy, `node-app/.../leios/LeiosProducerService.java:60-87`):
  tip == announcer, inside `[announce+3·L_hdr, +L_vote]`
  (`consensus/.../leios/LeiosParams.java:100`), closure held. Certify one-shot
  with `MIN_CERTIFICATION_GAP = 10` (`LeiosParams.java:68`).
- Vote caster is lock-free (concurrent dedup set, local BLS sign, one vote per
  announcing RB): `node-app/.../leios/LeiosVoteCaster.java:101-110`. Bean's own
  vote does **not** queue behind inbound-vote verification — the follow/adoption
  virtual threads, the vote pulse, the forge thread and the committee refresher
  are documented as concurrent with explicit lock-order notes
  (`LeiosProducerService.java:83-87,174-190`).
- Committee: w32-only semantics (pre-w32 path deleted, `ab691be79`); seats from
  `PoolDistr` joined with on-chain `leios_key` (`a231749a3`, `45d8d7370`);
  registered operator BLS key (`LeiosOperatorBlsKey`, `91e1a7076`); failed
  `leios_key` join = bounded retry then stop voting, never a legacy fallback
  (`node-app/.../leios/LeiosCommitteeRefresher.java`, BEAN-ADR-20260817-10);
  quorum denominator = the ledger's `totalActiveStake` (`9aa92c2a0`).

### Genesis / reset handling

- `ShelleyGenesisInjection` parses **both** genesis layouts (top-level and
  `extraConfig.*.data`) and explicitly tolerates the `"leiosKey": null` upstream
  emits on `stakePools` entries
  (`node-app/.../node/genesis/ShelleyGenesisInjection.java:36-57,78`;
  wired at `node-app/.../node/StorageWiring.java:85-94`). The live w32-respin
  genesis is what bean booted from on 2026-08-07.
- The musashi reset supervisor (`db/leios/node-supervisor.sh`, deployment-host
  only, untracked by design) wipes and re-syncs on a `systemStart` change.

### Mempool

- `ledger-conway/.../conway/Mempool.java`: every mutation runs under one
  monitor ("every operation is `synchronized`", `Mempool.java:58,86`); the forge
  path reads via a deliberately non-synchronized `forgeSnapshot`
  (`Mempool.java:392`). Revalidation on tip change rebuilds under the monitor —
  the exact pattern consensus#2229 moved off of upstream.

---

## 3. THE GAP — adaptation tasks, prioritized

### [BREAKS-ON-RESET] — none found

Checked, each against the w34 evidence:

1. **Wire formats** — upstream states none changed since w32; bean's w32 pin
   (announcement/vote/cert/EB/RB shapes, mux 18/19) remains byte-correct. No task.
2. **Respin** — w34 is update-in-place; `systemStart` is unchanged since
   2026-08-07, so the supervisor's wipe trigger correctly stays quiet. No task.
3. **Genesis schema** — the compare's config delta is the *already-live* w32
   respin config (§1g); bean parses it today (§2 genesis). No task.
4. **`MinNodeVersion` bump to `…-2026w32`** — a Haskell-node self-check, not a
   handshake floor; bean is unaffected. No task.
5. **Stale-OCIN disconnects (receive side)** — bean never validated announcement
   OCINs and never disconnects on a key-1 message (it ignores them entirely,
   `LeiosEbFollower.java:477-479`; voting context rides *adopted, fully
   header-validated* RBs instead). Bean already satisfies w34's
   accept-and-ignore, strictly. No task.

### [REQUIRED-TO-PRODUCE] — verification only, no code change identified

- **P1. Mixed-fleet OCIN watch (announce side).** Until the whole relay fleet
  runs w34, "a w32 peer still drops the connection" when it judges an
  announcement's OCIN revoked against *its* immutable tip. Bean's announcements
  are its own freshly-forged RB headers carrying its current opcert, so this is
  reachable only around an opcert rotation (or a peer far ahead of bean).
  *Do:* nothing in code — the reconnect watchdog (`a5675ae6f`) already covers a
  dropped standing link. *Verify:* during/after any bean opcert rotation on
  musashi, watch reconnect churn on the standing EB stream and confirm votes
  keep binding bean's announcing-RB hashes (existing `LeiosVoteAccounting` /
  WP counters `rbAnnounced`, `skipWindowMissed`,
  `LeiosProducerService.java:550-567`).
- **P2. Vote-window health under the faster fleet.** With peers' votes landing
  p90 ≈ 2.1s (§1b), quorum forms earlier; bean's own casting is already
  decoupled (§2 voting), so no structural change. *Verify:* one live day of
  `skipWindowMissed` staying ~0 and bean's certificates continuing to land
  within `certInclusionWindow` (`LeiosParams.java:105-110`); the existing
  `LeiosT2ProductionIT` gate covers the forge→certify path offline.

### [OPTIONAL / LATER]

- **O1. Mempool reader/adder decoupling (parity with consensus#2229).** Bean's
  fully-synchronized mempool (`Mempool.java:58,86`) revalidates under the
  monitor; under Water-phase byte throughput (§1e pushes fatter constant-size
  txs) admit/serve latency could grow with occupancy the same way upstream's
  did. *Do:* measure first — bean has no mempool bench (upstream added
  `mempool-state-bench`); add a small JMH/IT-style bench before touching
  locking, per the prefer-synthetic-soaks directive. *Where:*
  `ledger-conway/.../conway/Mempool.java`. *Verify:* the new bench + existing
  mempool ITs.
- **O2. Closure-budget re-check under shaped load.** N-in/N-out constant-size
  txs raise sustained EB closure bytes. Re-check `LeiosSharedClosureBudget`
  (one budget per certified EB, `2aa919df3`) and the puller-escalation ladder
  against near-`MAX_TXS_PER_EB` EBs. *Verify:* a synthetic soak replaying
  large-EB traffic through `LeiosEbFollower` + `EbFoldingBlockSink` (the
  SyntheticEnforceSoakIT pattern).
- **O3. Adopt `db-analyser --leios-db` as a cross-check oracle (§1d).** First
  upstream tool that applies EB closures and verifies certificates offline —
  a ground-truth diff target for bean's `FromGenesisCertStateReplay` /
  `CertStateTracker` fold (the project's diff-vs-ground-truth doctrine; cf. the
  #98 lesson that spec-only goldens can be self-consistently wrong). *Do:*
  build the w34 `db-analyser`, run both over the same musashi history, diff
  cert-state. *Where:* new `lode`-documented harness, no production code.
- **O4. OCIN check on the notify intake — only if bean ever *uses* key-1.**
  Today bean ignores announcements on the intake, so there is nothing to
  protect. If bean later opens the vote window from the announcement (ahead of
  adoption) to shave latency, it must then validate the announcing header and
  apply w34 semantics: **accept-and-ignore** stale OCINs, never disconnect
  (`LeiosEbFollower` / `LeiosProducerService.onRbAnnouncement` seam).
- **O5. Reset-day ops note.** When the *next* respin does come (Water phase
  promises parameter exploration; w34 shows respins are no longer forced by
  every release), expect freshly-syncing Haskell relays to hit #998 and serve
  degraded EB closures for a while; bean's escalation ladder covers missing
  closures, and the SQLite `DELETE` workaround applies to any co-located
  Haskell relay bean peers with.

---

## 4. Open questions

1. **Exact w34 binary pins.** The release page names PRs, not the
   `ouroboros-consensus`/`cardano-node` revs of the shipped binaries; the pins
   live in `cardano-node@leios-prototype`'s `cabal.project` SRPs (the w30 note's
   method). Worth pinning in a follow-up if bean needs to read the Haskell
   source for any of §1a–c.
2. **Will the next reset even be a respin?** w34 proves in-place updates are now
   possible; the "biweekly reset" cadence may stretch until the next
   wire/genesis change. Bean's exposure is unchanged either way (supervisor
   handles both), but *parameter exploration* in Water could eventually move
   values bean pins as **constants** in `LeiosParams` (vote window, L_hdr/L_vote,
   certification gap) — a respin that changes those WOULD be a
   breaks-on-reset for bean. Watch each week's notes for "respun" + any
   `LeiosDemoTypes.hs`/`LeiosParams`-analogue diff.
3. **Committee coverage targets are still placeholders upstream** (w32 notes:
   "governance-configurable parameters remain unimplemented"). When they become
   ledger-governed, bean's `LeiosCommitteeRefresher`/`FaCommittee` must start
   reading them from the ledger instead of pinned values.
4. **Does the faster vote arrival (§1b) shift the empirical vote-arrival
   distribution enough** to justify tightening any bean-side tally/certify
   timing heuristics? Needs one live-day measurement (P2) before touching
   anything.
