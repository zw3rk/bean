# ops/darwin-2 — the block-producer box (preview + preprod + leios)

darwin-2 runs **three cardano-bean block producers** as separate JVMs on one 16 GB box.
These scripts are the **single source of truth** for how they launch and stay up.

> ## ⚠ Process rules (do not violate)
> 1. **Never hand-edit scripts on darwin-2.** Edit here (git), commit, then `deploy.sh`. The copies on
>    the box are deployment artifacts, not editable files.
> 2. **Every deploy makes a git tag** (`deploy.sh` does this: `darwin2-ops-<UTC>`), so the box's state
>    maps to a commit.
> 3. **Deploy ships scripts; it never restarts a node.** Restarts are manual + verified (they cost
>    forges and can wedge — see the resume/refold note).
> 4. **Process markers are UNIQUE per net.** Never `pkill -f FullNodeMain` (kills all three). Use:
>    preview `cardano-bean-.*--network preview` · preprod `cardano-bean-.*--network preprod` ·
>    leios `--target leios-node…:164`.

## Files
- **`bean-node.sh <preview|preprod|leios>`** — the UNIFORM launcher (replaces the ~40 ad-hoc
  `restart-*.sh`). Foreground `exec`; the supervisor owns lifecycle. Uniform `-Xmx5g` + G1 tuning +
  forge-decision log for all; per-net config (bundle/keys/snapshot/db/ports/relay/envs) in the `case`.
  **Resumes** from the existing db — never clears (that Hazard-1 cold-refold is a *manual*-only choice).
- **`bean-supervise.sh`** — crash-supervisor **nohup while-loop** (preview + preprod), singleton via a
  pidfile. ADOPTS running nodes (never restarts a live one); relaunches a DOWN node via `bean-node.sh`
  (resume). Same pattern as leios's own `leios-supervisor.sh` (which keeps running leios — it has Musashi
  genesis-reset logic the uniform launcher doesn't replicate yet).
  > ⚠ **NOT launchd.** macOS LaunchAgents need an Aqua (GUI) session to load, which **SSH does not have**
  > (`launchctl load` → rc 134; `bootstrap gui/$UID` → "Domain does not support specified action"). So the
  > supervisor is started as a `nohup` background loop over SSH, matching leios.
- **`com.bean.producer-supervisor.plist`** — best-effort **reboot hook only**: at the next GUI login it
  `RunAtLoad`-starts the loop (the singleton prevents a double). Can't be loaded over SSH. Installs to
  `~/Library/LaunchAgents/`. (Reboot-survival without a GUI login is an open gap — shared with leios.)
- **`deploy.sh [host]`** — rsync the committed scripts to the box + create the deploy tag.

## Per-net config (authoritative)
| net | bundle | cwd → db | keys | ports | hidden env |
|---|---|---|---|---|---|
| preview | `c3c35289e` | `~/bean` → `~/bean/db/preview` | `keys/` | listen 3001, relay :4001 | `JAVA_TOOL_OPTIONS=-Dcardano.bean.peer.leadership.off=true` (#158) |
| preprod | `c3c35289e` | `/Users/angerman` → `/Users/angerman/db/preprod` | `keys-preprod/` | listen 3002, relay :4002 | — |
| leios | `47979af07` (leios-m8) | `~/bean/leios` → `~/bean/leios/db/leios` | `keys-leios/` | listen 3003, relay :4003 | — |

Bundles legitimately differ (leios needs leios-m8 for Dijkstra). leios has 2 fully-staked pools.
Leios still dials the relay upstream on `:4003`; the former producer-side relay-health gate is
intentionally absent because the known relay-carry limitation made it a daily restart trigger.

## Deploy
```bash
# 1. edit a script HERE, commit it
git add ops/darwin-2 && git commit -m "ops/darwin-2: …"
# 2. ship it (rsync + tag) — does NOT restart nodes
bash ops/darwin-2/deploy.sh darwin-2
# 3. start the crash-supervisor loop over SSH (nohup; singleton — safe to re-run; adopts, no restart)
ssh darwin-2 'nohup bash ~/bean/bean-supervise.sh >/dev/null 2>&1 & disown'
# 4. verify it adopted (loop running, PIDs unchanged, no duplicates)
ssh darwin-2 'tail ~/bean/supervise.log; pgrep -fl -- "--network preview"; pgrep -fl -- "--network preprod"'
```
A restart onto the harmonized launcher (e.g. giving preview its `-Xmx`) is a **separate, deliberate,
owner-gated** step: `ssh darwin-2 'kill <pid>'` and the supervisor relaunches it via `bean-node.sh`
within 30 s — do it in a low-leader-slot window.
