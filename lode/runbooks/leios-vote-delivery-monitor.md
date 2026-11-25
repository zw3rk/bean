# Leios vote-delivery monitor (Phase 3 — impossible to miss again)

Off-box watcher (runs on darwin-1, SSHes read-only to darwin-2/darwin-5).
Never writes to either host. See `tools/leios-oracle/vote_inclusion_watch.py`
(`--self-test` for fixture checks).

## What it checks (all marginal rates between samples, never cumulative counters)

1. OUR vote-inclusion proxy at the second observer (darwin-5):
   query = our-seat `VoteAcquired` share of all `VoteAcquired` per clock hour.
   Healthy (2026-11-25): 11–15%. WARN < 8%, ALERT < 5% for 2 consecutive hours.
   Chain truth remains KleioScan/on-chain certificates; this proxy is the early
   tripwire, calibrated: d5 saw 16.7% IOG-style-absent while leios1-rel-a-1 saw
   37% — the proxy under-reads a far-downstream loss, so thresholds stay loose.
2. EB certification for our EBs: `LeiosCertified` per hour on d5 vs EBs we
   voted (producer `vote cast` distinct RBs). Diverging down while (1) holds
   means network-wide misses, not our delivery.
3. Leios stall ("chain moves but no EBs"): EB announcements vs chain tips
   (`check_leios_stall`, block-based — tip *slots* advance on wall clock even
   during a freeze, so slots alone cannot see one). ALERT when blocks are
   fresh (< 300 s) but no EB was announced for > 600 s (the 11-24 23.7 h
   freeze class; live-caught again 2026-11-25 ~22:05Z). WARN when neither
   blocks nor EBs move (overlay-stall signature, self-resolving).
   (`check_freeze_window` remains as a tip-slot primitive with the same
   overlay downgrade; the 11-24 replay and the 22:05 stall replay are
   positive fixtures in `--self-test`.)
4. Relay amplification per Fly relay (`check_relay_amplification`, marginal
   admitted/s vs producer served/s over the same ≥10 min window):
   ALERT when admitted/served > 3, or when lagged/s > 0.5 sustained
   (subscribers skipping whole batches — the storm's delivery-killer shape;
   the 0.5/s floor keeps the benign post-fix trickle of ~1 lag-out per
   10 min green); WARN on drop/s > 0.5 sustained (ring pressure).
   Both sides are marginals; never divide cumulative counters.
   The pre-21:07Z storm window (admitted ~6k/s vs served ~1/s, lagged ~60/s)
   is a positive fixture; a flat post-fix-shaped window and the trickle
   window are negative fixtures.
   Status-line formats: newer producer builds omit the vote-skips/pulse-age
   trailer — the watcher rates casts from `votes cast=` marginals and says
   which sub-checks are off, instead of going blind (fix verified live on
   darwin-2's post-restart format 2026-11-25 ~22:21Z).
5. On-chain ground truth (`check_onchain_inclusion` over Part A decode rows
   `hour rb n_voters n_ours`): WARN on one hour with our-cert seat share
   < 8%, ALERT on two consecutive hours < 5% (≥10 certs/h). The TSV feed
   (KleioScan/on-chain cert decode cron) is action item A5 in the postmortem.

## Where it runs

darwin-1 cron next to the leios.zw3rkpool.com dashboard (standing owner
authorization covers the dashboard host): hourly on-chain/inclusion pass,
5-minute liveness/freeze/amplification pass. Public pages and the TSV show
only aggregate rates, never LAN IPs/hostnames. First 48 h after install are
calibration (record baselines, especially the landing-relay admitted/served
ratio with gossip off — producer re-offers inflate `in`; do not page on the
ratio alone until the baseline is set; lagged/drop fire immediately).

Dashboard panels (aggregates only, PROPOSAL for the dashboard owner):
(1) ours inclusion proxy vs network per 1 h window (watcher TSV);
(2) EB cert rate for our EBs (`LeiosCertified`/h on d5 vs voted RBs/h);
(3) freeze (tip-slot age + pulse-age);
(4) relay amplification ratio + lagged/s per relay (marginals).

## Relay counters (after coordinator-gated relay rebuild)

Log `LeiosVoteBuffer.status()` (`vote-buffer: received= admitted= dropped=
laggedOut= reclaimed= served= …`) on the Fly relay once per minute.
ALERT when `reclaimed` or `laggedOut` advance minute-over-minute: a wipe or a
snap-forward at 300+ votes/s retention is whole-batch death (2026-11-25 shape).

## Alert routing

WARN → operations-log TODO line. ALERT → owner ping + freeze playbook
(runbook `leios-darwin2-operations.md` §freeze). No existing channel reaches
the owner out-of-band today: no new credentials or sign-ups are created here;
the report proposes reusing the owner's existing ping path (same one used for
the 21:07Z gossip-off decision) and, if none is wired to darwin-1 mail/cron
output, adding a plain cron-MAILTO to the owner as action item A6.
No auto-restart: darwin-2 restarts are owned (closure-defer A/B) and relay
deploys need jar-hash matching + coordinator approval.

## Read-only live queries (copy-paste)

Producer (bounded tail, never the whole 5 GB log):

    ssh -o BatchMode=yes -J aarch64-darwin-1.lan aarch64-darwin-2.lan \
      "tail -c 20000000 ~/bean/leios/node.log | grep -a -F -e 'votes cast=' -e 'vote-buffer:'" \
      | tail -40

Observer (darwin-5, Haskell reference; tip from `AddedToCurrentChain`
newtip lines — never `cardano-cli`, which cannot query a Dijkstra ledger):

    ssh -o BatchMode=yes -J aarch64-darwin-1.lan aarch64-darwin-5.lan \
      "tail -c 20000000 ~/leios-ref/node.log | grep -a -F -e 'LeiosVoteAcquired' -e 'LeiosCertified' -e 'AddedToCurrentChain'" \
      | tail -40

Relay heartbeats (read-only; Fly machines are never touched):

    fly logs -a bean-relays --since 15m 2>&1 | grep -a -F 'leios votes' | tail -40

Leios stall check (EB announcements vs chain tips; the check the watcher runs):

    ssh -o BatchMode=yes -J aarch64-darwin-1.lan aarch64-darwin-5.lan \
      "grep -a -E '2026-11-25T22:' ~/leios-ref/node.log | grep -a -c LeiosBlockAnnouncement"

(run `flyctl`/`fly` via `nix develop` in the bean-ops checkout; never update
machines, env, or images from here.)
