# Upstream Pins — Reference Family Resolution

Fill-per-run record for SKILL.md Step 0 of a default (`cardano-node family ↔
bean`) run. **Resolution order:** (1) local upstream checkouts on this machine
— verify with `ls ~/Projects/iohk/` and record `git rev-parse HEAD` per repo;
(2) the revs recorded here; (3) ask the user. Nothing found ⇒ stop and ask;
never audit against remembered upstream.

**Warning: on-disk checkouts drift.** The revs below are what was on disk on
2026-11-21; nothing keeps them at those commits. Each run must re-verify with
`git rev-parse HEAD` and then either (a) check out the pinned/needed rev (the
checkouts carry working `origin`s; HTTPS if SSH is blocked) or (b) audit at
the on-disk rev and label every finding "audited at `<rev>`". Never silently
mix. Record which happened in the run's table below.

## Reference family — seeded 2026-11-21 (ls + git rev-parse verified)

| Repo | Role | Path | Rev on disk (2026-11-21) | Context |
|---|---|---|---|---|
| cardano-node | node entrypoint, config, releases | `~/Projects/iohk/cardano-node` | `875ce5c93f` (`11.2.1-57-g…`) | release 11.2.1 + 57; master-only behaviour = "upcoming upstream" |
| cardano-ledger | ledger rules, codecs, addresses, governance, rewards | `~/Projects/iohk/cardano-ledger` | `a8202cd7f3` | **matches the rev bean's conformance reviews pin** (`reviews/review-01-cbor.md` `<L>` = `a8202cd7f36e7be1029a581c21c75ed85ecabc55`) |
| ouroboros-consensus | chain selection, HFC, ChainDB, mempool, Praos | `~/Projects/iohk/ouroboros-consensus` | `0ce94ef215` | **matches the reviews' `<C>` pin** (`0ce94ef215312633d44d049ea1a7e30eb4b3deb6`) |
| ouroboros-network | mux, mini-protocols, diffusion | `~/Projects/iohk/ouroboros-network` | `34831d62d6` (`cardano-diffusion-1.3.0.1-23-g…`) | |
| cardano-base | cardano-crypto-class (VRF/KES/DSIGN) | `~/Projects/iohk/cardano-base` | `5d20803c13` | used as `cb/` by `reviews/review-09` |
| cardano-api | off-chain encodings when a surface touches them | `~/Projects/iohk/cardano-api` | `09756e6934` | |
| plutus | script semantics, cost models, UPLC | `~/Projects/iohk/plutus` | `d42f3e6897` | corpus drift is checked by `make conformance-upstream` (IntersectMBO/plutus) |
| ouroboros-leios | Leios protocol specs/simulation | `~/Projects/iohk/ouroboros-leios` | `5592a6b398` | pin all three Leios repos when auditing Dijkstra/Leios surfaces |
| ouroboros-consensus-leios | Leios consensus integration | `~/Projects/iohk/ouroboros-consensus-leios` | `6dc84b8fea` | |
| cardano-ledger-leios | Dijkstra-era ledger rules | `~/Projects/iohk/cardano-ledger-leios` | `f3104f00f9` | |

Cross-check candidates: **amaru** at `~/Projects/iohk/amaru` (`33d62a6f1c`,
2026-11-21) — usable as a third implementation for Step 4b triangulation.
**dingo: no checkout on this machine** (verified absent); a dingo findings
report must come from the user.

Shipped-version discipline: the cardano-node checkout sits past the 11.2.1
tag; before treating any reference behaviour as the bar, confirm whether the
networks bean follows (mainnet/Preview/Leios testnet) run it, and label
master-only behaviour "upcoming upstream" in findings.

## Dataset pins already recorded by the repo (cross-reference, do not duplicate)

These are bean's own tooling pins, not source pins — cite them, don't re-pin:

- `conformance/cbor-dataset/pin` — corpus commit id fetched (gitignored) by
  `make cbor-dataset-fetch`.
- `conformance/ndc/pins.env` — pragma-org/node-diversity-conformance and
  amaru-scenarios commit ids, plus SHA-256-pinned uplc/turbo corpora, fetched
  by `make ndc-fetch`.
- `conformance/reviews/*.md` headers — each per-area review records the exact
  reference revs it was read against (the `<L>`/`<C>` convention above);
  re-use those pins when re-verifying a catalogue claim.

## Per-run fill-in (copy per audit tag)

| Repo | Rev audited | How verified (rev-parse / checked out / fetched) | Shipped-version check done? |
|---|---|---|---|
| cardano-node |  |  |  |
| cardano-ledger |  |  |  |
| ouroboros-consensus |  |  |  |
| ouroboros-network |  |  |  |
| cardano-base |  |  |  |
| plutus |  |  |  |
| (leios repos, if in scope) |  |  |  |
| bean (candidate) |  | `git rev-parse HEAD` in the worktree | — |
