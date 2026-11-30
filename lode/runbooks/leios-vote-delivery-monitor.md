# Leios vote-delivery monitor

Off-box watcher, live on darwin-1 since 2026-11-25, SSHing read-only to
darwin-2/darwin-5 and tailing the local relay log. Never writes to either
host. Checks live in `tools/leios-oracle/vote_inclusion_watch.py`
(`--self-test`, 66 fixture checks green); the 5-minute driver is
`vote_watch_driver.py` + `serve.py votewatch_loop` (in-serve daemon thread —
there is no cron job) on the dashboard host, snapshot at
`app/data/vote-watch.json` served by `/api/votewatch` and panel "0.
Vote-delivery watchdog".

## What it checks (all marginal rates between samples, never cumulative counters)

1. OUR vote-inclusion proxy at the second observer (darwin-5):
   our-seat `VoteAcquired` share of all `VoteAcquired` per clock hour, read
   from the dashboard 48 h `data/d5.tsv` `V` rows when present (fallback: the
   bounded `LeiosVoteAcquired` tail). Healthy (2026-11-25/26): 11–18%.
   WARN one bad hour (< 8%), ALERT two CONSECUTIVE bad hours (< 5%,
   volume ≥ 100 votes/h). Non-consecutive bad hours stay WARN. Chain truth
   remains KleioScan/on-chain certificates; this proxy is the early
   tripwire, calibrated: d5 saw 16.7% IOG-style-absent while leios1-rel-a-1
   saw 37% — the proxy under-reads a far-downstream loss, so thresholds
   stay loose. Our seat set is derived per tick from the producer's
   `own-vote-in-cert(seat:..)` trailer (WARN when fewer than 19 of our
   seats are found); a missing trailer keeps the default set with a note.
2. EB certification rate on d5: `LeiosCertified` flow vs chain motion
   (`check_eb_cert`). WARN when the chain moves but no cert was seen for
   ≥ 30 min of tail; INFO when the chain itself is quiet (overlay stall).
3. Leios stall ("chain moves but no EBs"): EB announcements vs chain tips
   (`check_leios_stall`, block-based — tip *slots* advance on wall clock
   even during a freeze, so slots alone cannot see one). ALERT when blocks
   are fresh (< 300 s) but no EB was announced for > 600 s (the 11-24 23.7 h
   freeze class; live-caught again 2026-11-25 ~22:05Z, resolved before
   01:04Z 11-26). WARN when neither blocks nor EBs move (overlay-stall
   signature, self-resolving).
   (`check_freeze_window` remains as a tip-slot primitive with the same
   overlay downgrade; the 11-24 replay and the 22:05 stall replay are
   positive fixtures in `--self-test`.)
4. Relay amplification per Fly relay (`check_relay_amplification`, marginal
   admitted/s vs the NETWORK vote rate — d5 `VoteAcquired`/s over the same
   window, never our own cast rate: the landing relay admits the whole
   committee, ~8x our seats even when healthy, and the old our-cast
   denominator false-ALERTed every tick 00:12–01:09Z 11-26 on fra):
   ALERT when admitted/network > 3 sustained over ≥ 10 min AND the 48 h
   post-fix baseline is recorded (`app/data/relay-baseline.json`
   `ready:true`); before that a would-fire ratio is INFO while lagged/drop
   floors fire immediately (the storm signature is ~10^3x, so 3x with a
   recorded baseline has headroom both ways). WARN on drop/s > 0.5
   sustained (ring pressure); ALERT on lagged/s > 0.5 (subscribers
   skipping whole batches — the storm's delivery-killer shape). Zero/unknown
   network rate skips the ratio (never divides); a counter reset (restart)
   skips marginals with a note. Both sides are marginals; spans derive from
   first/last log timestamps. The pre-21:07Z storm window (admitted ~6k/s
   vs network ~5/s, lagged ~60/s) is a positive fixture; the healthy fra
   00:12–01:09Z window, a flat post-fix window, the trickle window and a
   restart window are negative fixtures.
   PLUS the baseline-independent storm signature (round 3 — this is what
   pages the 01:17–01:43Z canary re-ignition shape that the gated tier
   missed; extended round 6): per relay/tick, ALERT when ANY of
   (a) `leios-guard unrec` marginal > 0 on a guard-image (gossip-capable)
   relay — or `sib_refused` marginal > 0, or `early_rot` advancing inside
   a 10 min window; (b) admitted/s ≥ 20 with admitted/network ≥ 20;
   (c) admitted/s and drop/s both > 50/s within 25% (echo); (d) marginal
   admitted/new > 2 (re-admission running ahead of first-seen votes;
   healthy relays admit ~= new) — holds on 2 CONSECUTIVE driver ticks
   (`update_storm_streak`; per-relay streaks persist in
   `app/data/vote-watch-state.json`, reset by any clean tick or counter
   reset) with NO 48 h baseline gating. On round-7+ images
   (`prod_bloom_admit` present) `unrec` is producer-seam exact-full
   overflow (linear re-carry), not fail-open re-admission: a LONE unrec
   advance holds at WARN (`storm_warn_only`), while (b), (c), (d) and
   `sib_refused`/`early_rot` still page. The 3x gentle tier above keeps
   its gate. Fixtures: 01:21–01:22Z onset (rules (a)+(b)+(c) fire) and the
   01:41–01:42Z saturated tail (unrec rule only) ALERT on the second tick;
   the healthy canary 01:03–01:17Z window stays ok; the round-7 05:49Z
   kill-switch window (adm==new ~16/s, lone unrec, `prod_bloom_admit`
   present) holds at WARN; an admitted/new 3x re-admit shape ALERTs.
5. Producer vote-buffer wipes (`check_vote_buffer` over `vote-buffer:`
   lines from the d2 status tail and/or the relay tail): ALERT on any
   `reclaimed`/`laggedOut` advance (a wipe or a snap-forward at 300+
   votes/s retention is whole-batch death — the 2026-11-25 shape); WARN on
   sustained drop. No `vote-buffer:` lines means the check reports off.
6. On-chain ground truth (`check_onchain_inclusion` over Part A decode rows
   `hour rb n_voters n_ours`): share is the fraction of OUR seats present
   (avg `n_ours` per cert / 20; healthy ~1.0). WARN below 0.85, ALERT on
   two CONSECUTIVE hours below 0.70 (≥10 certs/h); a single bad hour stays
   WARN. The 11-25 shape (12–13 of 20 present) fires. The TSV feed
   (KleioScan/on-chain cert decode cron) is action item A5 in the postmortem.
7. Relay presence: the expected set
   (fra, iad, gru, sjc, sin, nrt) must appear in the tail and be fresh
   (< 5 min); missing or stale machines are WARN, never silently skipped.
8. EB tx store (`ebtx-store`, `check_ebtx_store`): one ssh trip per tick to
   darwin-2 records the store size (`eb-txs.dat` + `eb-txs.dat.drain`, so a
   mid-drain sample is not a false minimum), drain presence and free kB of
   the store's own volume into `data/ebtx-store.tsv` (14 days). Survivor
   size = minimum store size over a 3-day window (compaction triggers at 25%
   garbage, not daily; a 3-day window holds a post-compaction low only for
   cycles up to ~3 days, ~4 with the two-evaluation rule; at 5 days it
   falsely WARNs. Count the real cycle from the TSV: at ~7 GB/day gross over
   ~70 GB survivors the 25% trigger implies ~3.3 days).
   WARN if that grew > 1 GB/day versus the preceding 3-day window on two
   consecutive daily evaluations; a past day counts only with >= 20 h of
   samples; needs ~6 days of history, else `note: collecting`. Free space
   (latest sample): WARN < 12 GiB, ALERT < 8 GiB. The store is effectively
   stuck below ~10 GiB free (no collection can start), so ALERT at 8 GiB
   gives only ~15 h of lead at 13 GB/day; the WARN at 12 GiB is the early
   signal. If the pre-compaction low point normally dips under 12 GiB the
   WARN will fire each cycle: count that from the TSV before relying on it.
   A single failed ssh is silent until the last good sample is 30 min old.
   Optional config key `ebtx_path` (relative to the ssh user's home).

Spans are derived from first/last log timestamps (a hardcoded 7 min span
overstated cast 1.57x and understated relay marginals ~20% before the fix).

## Where it runs

darwin-1 dashboard host (standing owner authorization covers the dashboard
host): the in-serve daemon thread ticks every 5 min (liveness/freeze/
amplification/presence/buffer/certs); the inclusion proxy rides the same
tick off the 48 h `d5.tsv` history. Public pages and the snapshot show
only aggregate rates, never LAN IPs/hostnames/paths. First 48 h after the
2026-11-26 redeploy are calibration (baseline `ready:false`:
admitted/network ratios above threshold are INFO; lagged/drop fire
immediately).

Dashboard panels (aggregates only, DEPLOYED): watchdog summary + per-check
lines (panel 0, "0. Vote-delivery watchdog"); the rest of the dashboard is
unchanged.

## Relay counters (guarded image sha256:26d2c703…, fleet-wide, gossip OFF)

The guarded image (fix/relay-vote-storm rounds 5–7, rolled out 05:25–05:32Z
11-26; kill switch tripped 05:49:44Z on ring-capacity lag-outs with no
amplification) appends a `leios-guard sib_admitted new seen_hit stale_drop
seen_size unrec` suffix plus, on round-7+ images, `prod_bloom_admit
exact_hit bloom_hit bloom_fill bloom_fp_est`, and optionally `sib_refused`
(sibling-seam fail-closed refusals) and `early_rot` (generation rotations);
the watcher parses all of them when present (missing = rule off, never an
error). `seen_size` is the tier-1 exact size only. Watch `seen_hit`
(siblings re-offered, remembered, dropped before re-admit — the storm's
fuel), `new` (first-seen votes; should track the committee vote rate, and
`admitted` should track `new` — adm==new at the 05:49Z trip), `unrec`
(pre-round-7: admitted but unremembered while the per-generation cap holds;
round-7+: producer-seam exact-full overflow with linear re-carry), and
`drop`/`lagged` marginals. The 01:17–01:43Z canary re-ignition is the
reference shape: `unrec` climbing past 150k by 01:22Z to ~630k by 01:42Z
with `lagged` 0 throughout.

## Alert routing

ntfy.sh, owner-held topic (file `~/.config/leios-alert/ntfy-topic`, mode
600, on darwin-1 only — never in git, logs, JSON, panel, or reports).
POST `https://ntfy.sh/<topic>` ONLY on level transitions (OK→WARN,
→ALERT, ALERT→OK recovery), per-check cooldown 30 min, hard cap 6
messages/hour total; Title `Leios watchdog: <LEVEL> <check>`, body
aggregate numbers only (no IPs, hostnames, paths, pool keys); priority
ALERT=high, WARN=default, recovery=low. In-process urllib POST (20 s
timeout, no curl subprocess — curl from the launchd context died with
SIGABRT); failures are logged, never block the tick. A failed or throttled
(cooldown/rate-cap) send holds the transition pending in
`app/data/vote-watch-state.json` (`notify_pending`) and raises the
panel-only `alert-route` check to WARN until a retry succeeds; a level that
returns to its pre-transition value before any send succeeds pops the hold
(logged as "resolved before send"). `app/data/vote-watch-alerts.log`
records transitions only (rotated past 1 MB) — the pre-r2 every-tick dumps
are in `vote-watch-alerts.log.1`. Force one test notice with
`python3 vote_watch_driver.py --test-notify` (respects the hourly cap), or
drop a one-shot `touch data/ntfy-test.flag` for the daemon-context test
(next tick sends one forced notice and removes the flag).
No auto-restart: darwin-2 restarts are owned (closure-defer A/B) and relay
deploys need jar-hash matching + coordinator approval.

## Restart path

The launchd service `org.leios.dashboard` (system domain,
`/Library/LaunchDaemons/org.leios.dashboard.plist`, KeepAlive) owns
`:8787`. `launchctl kickstart -k system/org.leios.dashboard` needs root,
which this automation does not have — so `serve.py`/panel changes are
staged in place and the watch driver/modules go live through the daemon
thread's mtime reload; ask the owner for the kickstart to pick up route
changes (the panel JS and the client-side stale banner are already live:
`agg.page` reads `template.html` per request). `run.sh` refuses when the
port is owned; `stop.sh` never kills the launchd daemon (it refuses when
the pid is the launchd-owned `/usr/bin/python3 serve.py`).

## Read-only live queries (copy-paste)

Producer (bounded tail, never the whole 5 GB log):

    ssh -o BatchMode=yes -J <jump-host> <producer-host> \
      "tail -c 4000000 ~/bean/leios/node.log | grep -a -F -e 'votes cast=' -e 'vote-buffer:'" \
      | tail -14

Observer (darwin-5, Haskell reference; tip from `AddedToCurrentChain`
newtip lines — never `cardano-cli`, which cannot query a Dijkstra ledger):

    ssh -o BatchMode=yes -J <jump-host> <observer-host> \
      "tail -c 4000000 ~/leios-ref/node.log | grep -a -F -e 'LeiosVoteAcquired' -e 'LeiosCertified' -e 'AddedToCurrentChain'" \
      | tail -40

Relay heartbeats (read-only; Fly machines are never touched):

    fly logs -a bean-relays --since 15m 2>&1 | grep -a -F 'leios votes' | tail -40

Leios stall check (EB announcements vs chain tips in the recent window;
the watcher runs the same comparison every tick — no hardcoded date):

    ssh -o BatchMode=yes -J <jump-host> <observer-host> \
      "tail -c 60000000 ~/leios-ref/node.log | grep -a -F 'LeiosBlockAnnouncement' | tail -12000 | grep -a -o -E '[0-9]{4}-[0-9-]+T[0-9:.]+Z' | tail -5"

(run `flyctl`/`fly` via `nix develop` in the bean-ops checkout; never update
machines, env, or images from here.)
