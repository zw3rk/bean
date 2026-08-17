# ops/darwin-2 — the block-producer box

`aarch64-darwin-2` runs **three cardano-bean block producers** as separate JVMs on one 16 GB box:
preview (`:3001`), preprod (`:3002`) and the magic-164 Leios producer (`:3003`).

This directory holds the **source of truth** for the Leios producer's launcher.
`leios-supervisor.sh` here is the file you edit. The copy at `~/bean/leios/leios-supervisor.sh` on
the box is a **deployed artifact** — a build output, not an editable file.

> ## ⚠ Process rules (do not violate)
> 1. **Never hand-edit the script on darwin-2.** Edit here, commit, then copy. Every hand-edit on the
>    box is drift that only exists on one machine with no git repo — which is exactly how this script
>    accumulated a year of incident history that nearly got lost.
> 2. **Never `pkill -f FullNodeMain`** — that kills all three producers. The Leios supervisor never
>    calls `pkill` at all: `marked_pids` selects only processes whose command line carries
>    `$MARK` = `leios-node.play.dev.cardano.org:3001:164` (the unique magic-164 `--target`;
>    preview/preprod pass no `--target`, so they can never match) **and** `FullNodeMain`, so an
>    operator's own `grep <marker> node.log` is neither killed nor mistaken for a db owner.
>    `reap_marked` then SIGTERMs, waits, escalates to SIGKILL and verifies. **Never widen `$MARK`**,
>    and never narrow the second test to `$MAIN_CLASS` — an orphan from an older bundle runs under
>    `io.iohk`, and missing it is the multi-writer db corruption of RCA a09faa6f.
> 3. **Deploying the script does not restart the node.** The supervisor re-reads it only when the
>    process next starts. Restarts are manual, deliberate, and cost forges.
> 4. **One supervisor per box.** It claims `~/bean/leios/supervisor.pid` with `O_EXCL` and refuses to
>    start behind a live holder, because two supervisors reap each other's JVM and neither producer
>    survives. A `supervisor.pid` naming a dead pid is taken over automatically — do not delete it by
>    reflex. If you must, first confirm no live supervisor owns it.

## Deploy

There is **no deploy automation in this repo.** (A `deploy.sh` that rsynced these scripts and cut a
`darwin2-ops-<UTC>` tag existed before `refactor(split): retain only zw3rk node source`, which removed
all of `ops/darwin-2/`.) Today it is a manual copy:

```bash
# from the repo root, with the change COMMITTED (never ship a dirty tree — that is live drift)
scp ops/darwin-2/leios-supervisor.sh aarch64-darwin-2:bean/leios/leios-supervisor.sh
ssh aarch64-darwin-2 'chmod +x ~/bean/leios/leios-supervisor.sh'
# tag the deployed commit so the box's state maps to a commit
git tag -a "darwin2-ops-$(date -u +%Y%m%dT%H%M%SZ)" -m "deploy leios-supervisor.sh to aarch64-darwin-2"
```

Verify the box has what you think it has — compare hashes, do not eyeball:

```bash
shasum -a 256 ops/darwin-2/leios-supervisor.sh
ssh aarch64-darwin-2 'shasum -a 256 ~/bean/leios/leios-supervisor.sh'
```

The new script takes effect at the next supervisor start. Picking that moment (a low-leader-slot
window) is an owner decision.

### Outstanding tag debt — the running Leios deploy is untagged

Two tag families map this box to commits, and **both stop at 2026-08-02** while the box has moved on:

| family | newest tag | points at | what it records |
|---|---|---|---|
| `deploy/darwin2-leios/<UTC>` | `20260802T010416Z` | `b10d18f08` | the **node bundle** running on `:3003` |
| `darwin2-ops-<UTC>` | `20260802T005432Z` | `a54005cf0` | the **ops scripts** copied to the box |

The supervisor has pinned `BUNDLE=…cardano-bean-9816c8b1a-darwin-arm64` since `0edb1e68c`
(2026-08-13). `git tag --points-at` is empty for both `9816c8b1a` and `0edb1e68c`, so the bundle that
is currently forging — and every defect found in it — has no deploy tag, and neither does the script
supervising it. That is the traceability gap `deploy/darwin2-leios/*` exists to close.

**Tag creation is owner-gated and has deliberately NOT been run.** Both commits are already ancestors
of `master`, so the tags can be cut at any time without touching the box. The precedent set by
`20260802T010416Z` is that the tag names the **bundle commit**, with the bundle path in the message:

```bash
# 1. the running node bundle (annotated, on the bundle commit)
git tag -a "deploy/darwin2-leios/$(date -u +%Y%m%dT%H%M%SZ)" 9816c8b1a \
  -m "leios (Musashi magic-164) → darwin-2 :3003 · bundle cardano-bean-9816c8b1a-darwin-arm64 · #55 genesis shape (extraConfig.*.data) + #53 tx-ingest wedge + #49/#48 watchdog gating + #204 withdrawal drain · Gate B MONITOR · retroactive tag: deployed 2026-08-13, untagged until now"

# 2. the supervisor copied to the box for that bundle
git tag -a "darwin2-ops-$(date -u +%Y%m%dT%H%M%SZ)" 0edb1e68c \
  -m "deploy darwin-2 ops scripts (0edb1e68c) to darwin-2 · leios-supervisor.sh pinned to bundle 9816c8b1a"
```

Before cutting tag 2, confirm which script the box actually runs — compare hashes as above. If it
differs from `0edb1e68c`, tag what is really deployed, not what should be.

## What the box does and does not have

`leios-supervisor.sh` must run on the box's **stock BSD userland under `/bin/bash` 3.2**. Two traps
have already cost outages:

- **`python3` is BROKEN.** `/usr/bin/python3` is the Xcode stub; in a GUI-less SSH session it exits
  non-zero with `xcode-select: error: No developer tools were found`. The script used to shell out to
  it to validate and parse the downloaded genesis, so **every** genesis refresh from at least
  2026-08-01 failed — into a message that read like a transient network blip. Never reintroduce a
  `python3` dependency here. `shasum`, `sed`, `grep`, `awk`, `curl`, `unzip`, `zip`, `pgrep` and
  `ps -ww` are available and are what the script uses (`ps` needs `-ww`: it truncates a command line
  otherwise, which would hide the `--target` marker the reap selects on). (`jq` currently exists on
  the box; the script deliberately does not use it, to keep the dependency set to
  guaranteed-present base tools.)
- **`timeout(1)` does not exist on macOS** (no `gtimeout` either). The only download timeout available
  is curl's own `-m` / `--retry`, which is why they are on the curl call.

## Genesis and network resets

The magic-164 Leios network (`prototype-2026w32`) is re-spun every few weeks. The supervisor refreshes
`~/bean/leios/shelley-genesis.json` from the **ouroboros-leios repo that authors the testnet config**,
not from a deployment mirror — `book.play.dev.cardano.org/environments-pre/leios/` kept serving the
*previous* network's genesis after the 2026-08-07 respin, and the node folded that dead chain for days.
Upstream's own `testnet/pin-config.sh` pins the whole config set out of the same tree.

A reset is detected by **hashing the genesis bytes**, never by comparing `systemStart`. η₀ =
`Blake2b256(raw shelley-genesis file bytes)` (see `TPraosVrf.initialNonce`), so *any* byte change means
a different initial nonce, a different chain, and a mandatory wipe of `db/leios`. A respin that reuses a
`systemStart` — or that only moves `epochLength` / `securityParam` / `genDelegs` — is invisible to a
`systemStart` comparison, which is how a stale chain survived indefinitely. Two marker files live next
to the genesis:

| file | role |
|---|---|
| `.genesis-sha256` | **the gate.** Differs ⇒ wipe `db/leios` and re-sync. |
| `.genesis-systemstart` | logging only. Never decides anything. |

If `.genesis-sha256` is absent (first run after this fix, or someone hand-placed a genesis), the
comparison seeds from the genesis **on disk**, not from the download — otherwise the first refresh
would swap a stale genesis out silently without wiping.

The refresh runs at the **top of the supervise loop**, and the JVM runs in the foreground — so on its
own it cannot fire while the node is up, which is how a two-week-old genesis went unnoticed. A
background watcher (`genesis_reset_watcher`, every 30 min) closes that window: on a *verified* upstream
change, confirmed by two consecutive polls, it only SIGTERMs the producer so the loop top can do the
wipe. It never writes the genesis or the markers itself. `GEN_WATCH_INTERVAL=0` in the environment
disables it without a redeploy.

A refresh that fails is logged **loudly** (`!!! GENESIS REFRESH FAILED`) and states that the node is
continuing on an unverified local genesis. That is not the same as "no change": a failed refresh means
we do not know whether the network moved. A rejected download is kept as
`shelley-genesis.json.rejected` for the postmortem. Do not soften this wording.

The supervisor also refuses any downloaded genesis whose `networkMagic` is not 164 — this launcher's
`--target` and `$MARK` are hardcoded to `:164`, so another network's genesis is wrong by construction.

## Repo boundary

`CLAUDE.md` scopes this repository to the public node and asks that owner-infrastructure not be
introduced; the split commit removed `ops/darwin-2/` for that reason. This file is back because the
alternative — the only copy of a production launcher living untracked on one machine — already caused a
multi-day outage. `make policy-check` passes with it present. If the boundary is to be enforced
strictly, move this directory to an owner-side repo; do **not** simply delete it and go back to
hand-editing on the box.
