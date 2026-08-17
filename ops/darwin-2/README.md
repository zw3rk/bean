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
> 4. **One supervisor per box.** It claims the directory `~/bean/leios/supervisor.lock` with `mkdir`
>    (atomic, and — unlike a file — it cannot be unlinked and recreated under a concurrent claimant)
>    and records its pid in `supervisor.lock/pid`. It refuses to start behind a live holder, because
>    two supervisors reap each other's JVM and neither producer survives. A claim is taken over
>    automatically when the recorded pid is not live **or is not itself a `leios-supervisor`** — the
>    lock outlives a reboot and macOS recycles low pids hard, so `kill -0` alone would let an
>    unrelated process wedge the launcher permanently. So: **do not delete the lock by reflex**; a
>    stale one is handled for you. If you must, first confirm no live supervisor owns it
>    (`cat ~/bean/leios/supervisor.lock/pid`, then `ps -ww -o command= -p <pid>`).
>    That also means **never rename the deployed script**: the liveness test matches
>    `leios-supervisor` in the holder's command line, and a renamed copy would look stale to the
>    next start — two supervisors, which is the failure this rule exists to prevent.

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

> **One-time changeover:** the single-instance claim moved from the file `~/bean/leios/supervisor.pid`
> to the directory `~/bean/leios/supervisor.lock`. A supervisor started from this script can still see
> the old file (it reads it, refuses behind a live holder, and retires it otherwise), but a supervisor
> started from the *previous* script cannot see the new lock. So on the changeover restart, **stop the
> running supervisor before starting the new one** and confirm neither claim is held:
> `ls -d ~/bean/leios/supervisor.pid ~/bean/leios/supervisor.lock 2>/dev/null`. The compatibility read
> is marked in the script and can be deleted once no old-format supervisor can be alive.

### Outstanding tag debt — the bundle is tagged, the ops script is not

Two tag families map this box to commits. **Verify both with `git tag --points-at <commit>` before
believing any statement here** — an earlier revision of this section asserted a gap that had already
been closed, and a recipe that named a bundle the supervisor no longer pins.

| family | newest tag | points at | what it records |
|---|---|---|---|
| `deploy/darwin2-leios/<UTC>` | `20260817T073327Z` | `9816c8b1a` | the **node bundle** running on `:3003` |
| `darwin2-ops-<UTC>` | `20260802T005432Z` | `a54005cf0` | the **ops scripts** copied to the box |

**The running bundle IS tagged.** `deploy/darwin2-leios/20260817T073327Z` is an annotated, retroactive
tag on `9816c8b1a` — the bundle the supervisor pinned from `0edb1e68c` (2026-08-13) and the one the
box has been forging with. Its message records that it was cut on 2026-08-17 before the pin was
replaced, so the bundle that ran, and every defect found in it, maps to a commit.

What is still missing is **one tag: the ops-script deploy.** `git tag --points-at 0edb1e68c` is empty,
and the `darwin2-ops-*` family still stops at `20260802T005432Z` (`a54005cf0`), so the *script* that
supervised `9816c8b1a` has no deploy tag even though the bundle it launched does.

**Tag creation is owner-gated and has deliberately NOT been run here.** `0edb1e68c` is already an
ancestor of `master`, so the tag can be cut at any time without touching the box — but first confirm
**which script the box actually runs**, by comparing hashes as above. Tag what is really deployed, not
what should be:

```bash
# the supervisor copied to the box for bundle 9816c8b1a — ONLY if the hash comparison says so
git tag -a "darwin2-ops-$(date -u +%Y%m%dT%H%M%SZ)" 0edb1e68c \
  -m "deploy darwin-2 ops scripts (0edb1e68c) to darwin-2 · leios-supervisor.sh pinned to bundle 9816c8b1a"
```

#### The pin in this file is ahead of the box

`leios-supervisor.sh` now pins `BUNDLE=…cardano-bean-549411804-darwin-arm64`. That is **not** a
deployed state and must not be tagged as one:

- `549411804` is a real commit (`fix(txsubmission2): give the capture path its own policy and a real
  label`), but it is an ancestor only of the integration branch, **not of `master`**.
- No tag points at it, and none should yet: `deploy/darwin2-leios/*` records what is *running*, and
  copying this script to the box does not restart the node (process rule 3) — the new pin takes effect
  at the next supervisor start.

So the next `deploy/darwin2-leios/*` tag is owed **after** that restart, on the bundle commit that the
box is then actually running. Until then the box runs `9816c8b1a`, which is tagged.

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
| `.genesis-reset-pending` | **the handoff.** Present ⇒ a verified respin is waiting to be applied. |

If `.genesis-sha256` is absent (first run after this fix, or someone hand-placed a genesis), the
comparison seeds from the genesis **on disk**, not from the download — otherwise the first refresh
would swap a stale genesis out silently without wiping.

The refresh runs at the **top of the supervise loop**, and the JVM runs in the foreground — so on its
own it cannot fire while the node is up, which is how a two-week-old genesis went unnoticed. A
background watcher (`genesis_reset_watcher`, every 30 min) closes that window: on a *verified* upstream
change, confirmed by two consecutive polls, it only SIGTERMs the producer so the loop top can do the
wipe. It never writes the genesis or the markers itself. `GEN_WATCH_INTERVAL=0` in the environment
disables it without a redeploy.

The two halves are joined by `.genesis-reset-pending`, and the reason is worth knowing before you
delete that file by hand. The loop-top refresh normally skips a genesis younger than 30 minutes, so a
node that has just restarted would throw the watcher's detection away; and the watcher must not
SIGTERM the producer again on every poll while a wipe is already on its way. **Both** are handled by
the same flag: while it exists the loop top ignores its own 30-minute gate, and the watcher stays
quiet. It is cleared only by a refresh that actually completed — the new genesis *and* its
`.genesis-sha256` on disk. If the reap fails (the producer survives `SIGTERM`+`SIGKILL`) the flag is
dropped again, because nothing would ever consume it: the loop top cannot run while the JVM is alive,
so the watcher re-arms and retries on the next poll.

**Named residual:** if the loop-top refresh cannot download at all while the flag is pending, the flag
stays (keeping the bypass armed) and the watcher stays quiet, so the retry waits for the next producer
exit rather than the next poll. That state is not silent — two `!!!` lines in the log plus the flag on
disk — but it does mean *`.genesis-reset-pending` present together with `!!! GENESIS REFRESH FAILED`
is an operator signal*, not something to wait out.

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
