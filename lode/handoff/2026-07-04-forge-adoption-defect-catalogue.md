---
type: Handoff
title: "Forge adoption defect catalogue handoff"
date: 2026-07-04
status: Ready for implementation planning
---

# Forge adoption defect catalogue handoff

## Landing state

Created the review-only catalogue:

- `lode/reports/2026-07-04-forge-adoption-defect-catalogue.md`

No runtime code was changed. The review was done in worktree:

- `/Users/angerman/Projects/iohk/bean-relay-review`
- branch `review/relay-forge-adoption`
- first-pass base `5d5b1f56d docs(forge): WP0 provenance snapshot of the 3 darwin-2 producers`
- follow-up source pass through `89d729dda docs(forge): catalogue relay adoption defects`

## Read-first links

1. `lode/reports/2026-07-04-forge-adoption-defect-catalogue.md`
2. `lode/reports/2026-07-03-relay-sentry-code-security-audit.md`
3. `lode/reports/2026-07-03-relay-4002-backhaul-stall-rca.md`
4. `lode/plan/adoption-latency.md`
5. `lode/plan/relay-outbound-peering.md`
6. `lode/reports/2026-07-03-leios-adoption-session.md`

## Accepted state

- Darwin preview/preprod launch wrapper already uses `--ledger-peers 20 --follow-pipeline-depth 16`,
  relay dial-out, and 25 ms spin.
- Tip-delivery measurement/ranking code exists, but live Darwin config remains `--peer-rank adoption`.
- Producer-relay backhaul keepalive/read-timeout fixes are present in `RelayUpstreamClient` and
  `RelayUpstreamListener`.
- Fly relays have public advertisement, bootstrap outbound peering, PROXY protocol on preview/preprod
  fan-out, disk body store, and a fixed scale script.
- The amended catalogue includes four additional producer-side defects: unbounded block packing
  (FAD-17), fixed protocol-major stamping (FAD-18), fail-open/insecure snapshot trust (FAD-19), and
  snapshot-less relaxed mempool validation (FAD-20).

## Blockers / pickup points

Highest-priority implementation pickup:

1. Implement shared fetched-block verifier and wire it into all block-fetch storage/cache paths.
2. Add forge-time block packing against `maxBlockBodySize` and, before Plutus packing, block
   `maxBlockExUnits`.
3. Fix `BlockFetchServer` to never emit non-contiguous successful batches.
4. Fix `WindowedChainReader.reanchorAhead` gap/cursor behavior.
5. Add upstream-listen pre-auth protocol gating and connection caps.
6. Copy the close-on-keepalive-failure invariant to `FollowSession`, `MultiPeerFollower`, and
   `LeiosFollowMain`.
7. Make public-network snapshot verification fail closed in producer mode and remove tracked
   `--insecure-snapshot` producer launches once local artifacts satisfy the policy.
8. Upgrade snapshot-less producer mempools to full validation, or force empty/local-trusted blocks until
   pparams and UTxO are available.

Adoption measurement pickup:

1. Add led-slot outcome taxonomy and CSV/JFR event.
2. Flip one producer to `--peer-rank tip-delivery` only with one-epoch measurement and rollback plan.
3. Keep `--forge-veto monitor` until recalibrated from tip-delivery, not wall-clock gap.
4. Gate relay deployment on external pull/parked-peer trend, not only bootstrap connection success.
5. Resolve the enacted protocol major from live pparams at forge time and record the header major,
   enacted major, and source/override in forge telemetry.

## Verification

Review commands already run before writing the report:

- `make` in the integration tree and this review worktree
- targeted `rg`/`nl` source reads across producer, relay, mux, Leios, Fly config, and LODE reports

After adding this report/handoff, run:

```sh
bash scripts/lode-index.sh
bash scripts/lode-index.sh --check
```

## Next safe move

Start with FAD-01 and FAD-17. Add a shared verifier with tests first, then wire it into
`N2nFollowEngine`, `SwarmBodyFetcher`, `WindowedChainReader`, and `LeiosFollowMain` before any fetched
body is stored or served. In parallel or immediately next, add a minimal forge block-packer that reads
`maxBlockBodySize` from live pparams and refuses to pack Plutus transactions until block ex-unit limits
are represented. These two changes make later relay reach and adoption measurements trustworthy and
prevent locally-successful but network-invalid blocks under mempool pressure.
