---
type: Report
title: "Sentry observatory — tx-detail intelligence, our own script registry, deep-validator verdict quality"
---

# Sentry observatory — tx-detail intelligence, our own script registry, deep-validator verdict quality

**Date:** 2026-06-25
**Master at writing:** `98ebc97a` (ff-merged; **not pushed** — push stays gated)
**Worker version deployed:** `ecf0685e` (`make sentry-api-cf-deploy`)
**Scope:** Deepen the bean-sentry observatory beyond "spend / mint / +1 asset": decode the
*real* per-transaction intelligence, build **our own** known-script registry from observation,
stand up the deep dry-run validator (ADR-0025) as a live producer, and make its panel read
honestly. All work in `cloud/sentry-api-cf` (Cloudflare Worker + Durable Object) plus two
ClickHouse tables on Box A (intelligence). Continuation of the observatory `/goal`
(tasks #57–#68 shipped earlier; this report covers #71–#74).

---

## TL;DR — status

| Area | Result | Evidence |
|---|---|---|
| #72a/b tx-detail: real tokens + mint/burn + redeemer action/target | **shipped, live** | tx1 shows NIGHT 7.04T, CIP-68 hex-named tokens, an NFT; redeemers carry index + Constr action |
| #72c script identity (type + size + blake2b-224 hash) | **shipped, live** | pure-JS BLAKE2b verified vs known vectors; tx1 → plutus_v2 `99e5aacf…` |
| #73 our own known-script registry | **shipped, verified end-to-end** | cron auto-populated 7 scripts (mainnet 5, preview 2); `/v1/scripts` serves them; curation join confirmed |
| #71 deep dry-run validator stood up | **live on Box A** | caught up in ~21 min; producing verdicts; `systemctl is-active` = active |
| #74 panel verdict quality | **shipped, live** | panel categorizes by authoritative `reject_class`; reads "✓ 0 flagged" (25 expected, 0 genuine) |
| master integration | **ff-merged** | branch == master == `98ebc97a`, linear, no merge commit |
| tests | **113/113 green** | `node --test --experimental-transform-types test/*.ts` |

---

## #72 — Tx-detail intelligence

`decodeTxDetail` / `block-contents.ts` now decode, for the expanded transaction:

- **Outputs** — the real native tokens: `policy` (hex), `name` (ASCII when every byte is
  printable, else hex — so CIP-68 names like `0014df10…` show as hex), and `amount`. Replaces
  the bare "+N assets" count.
- **Mint / burn** — tx_body key 9, signed (CBOR negative = burn).
- **Redeemers** — beyond the purpose tag: the **target index** (which input/policy) and the
  **action** = the redeemer data's `Constr` index (tags 121+i / 1280+ / 102) — i.e. which
  contract method was invoked.
- **Script identity** — the witness scripts (native key 1, plutus v1/v2/v3 keys 3/6/7) →
  `{type, size, hash}` where `hash = blake2b-224(language_byte ‖ script)`, the on-chain id.

Workers have no native blake2b, so we added a **minimal pure-JS BLAKE2b** (`src/blake2b.ts`,
RFC 7693, BigInt 64-bit; verified byte-exact against the empty / "abc" / multi-block known
vectors). We hash a handful of small scripts per request and the result is edge-cached, so the
BigInt cost is irrelevant.

The SPA `renderTxDetail` shows tokens per output, a mint/burn section, and
`purpose #target · action + budget` for redeemers, plus a `scripts` section. A
`window.__scriptRegistry` lookup names recognized contracts (see #73).

## #73 — Our own known-script registry

Built **from observation, not an external API** (the explicit ask). Two ClickHouse tables
(`schema/script-registry.sql`):

- `script_registry` — **auto**. The Worker cron (every 5 min, in `scheduled()`) decodes the
  most-recent block bodies per network from the coordinator (R2, edge-cached) and upserts each
  observed witness script's `(network, hash, type)`. ReplacingMergeTree dedupes re-observation
  across ticks; bounded to 6 blocks/network/tick.
- `script_label` — **curated by us** (empty until labeled; a place to maintain human names —
  e.g. `INSERT … VALUES ('<hash>','Minswap V2 pool','dex')`).

`/v1/scripts` LEFT JOINs them (sub-aggregate first → ClickHouse 24.3 accepts it, no
argMax-in-join); the SPA loads it into `window.__scriptRegistry` so the tx-detail panel names
recognized contracts. The cron **writes** as `sentry_anchor` through a dedicated `insert()`
path so the read path stays read-only.

### Gotchas (write path)

- The Worker's `CLICKHOUSE_URL` ends with a **trailing slash** (`…/clickhouse/`). Without it
  caddy returns `404 No context found` — the read path already relied on this; the write path
  must too.
- caddy passes `X-ClickHouse-User`/`-Key` through, so the user is chosen per-request:
  `sentry_ro` (HOST LOCAL, read) for queries, `sentry_anchor` (**no HOST restriction**) for the
  cron INSERT.
- `sentry_anchor`'s password is the agenix secret `bean-index-anchor-password`, decrypted on
  **idx** (`159.69.57.53`), **not** intelligence; set as the wrangler secret
  `CLICKHOUSE_WRITE_PASSWORD`. Granted `INSERT, SELECT ON sentry.script_registry`.

### Verification

The cron ran on first deploy: 7 scripts auto-observed (mainnet 5, preview 2), `/v1/scripts`
returns them with empty labels. Inserting a test label flowed through the join into
`/v1/scripts` (then cleaned) — the full auto-observe → curate → surface path works.

## #71 / #74 — Deep dry-run validator: stood up, and made honest

The deep dry-run validator (ADR-0025, the `sentry-validator` app — now in `SENTRY_APPS`, heap
`-Xmx8g`; `2g` OOMs during evolve) is live on Box A. It caught up in ~21 min and produces
verdicts.

**Finding:** it validates *captured* txs against the **later evolved tip**, so the verdicts are
~100% rejects — but all `reject_class='unresolved_input'` **noise**: an already-included tx's
inputs are spent (`input not found`), and old ones are `tx expired` / `tx not yet valid`
against the later tip. This is **not** misalignment (the TTL checks prove the validator reads
slots correctly) — it is the nature of validating a stale capture set against a moving tip.

The validator already emits an **authoritative classification** (`reject_class` = 'genuine' iff
all inputs resolved + a rule failed; plus `settled`). The Telegram alert pages only on
`genuine AND settled`. We made the **panel** match: it categorizes rejects by `reject_class`
(genuine → flagged; else → expected), **not** by parsing the reason text. An interim text-parse
shipped first but missed `tx not yet valid` and would have wrongly flagged it — the class never
does. The panel now reads **"25 expected · ✓ 0 flagged"**, which is the correct, honest state
of a healthy network.

**Optional follow-up (tracked, non-blocking):** have the validator *skip* already-resolved txs
to cut DB noise. The panel filtering already solves the UX, so this is purely an optimization.

---

## State & integration

- 6 commits, rebased cleanly onto the moved master (a teammate's phase-2 cost-model work) and
  **fast-forwarded** — linear, no merge commit. Master tip `98ebc97a`.
- **Not pushed** (push stays gated). The infra side (the deep-validator systemd unit on Box A)
  was pushed to `new-master` earlier.
- Worker deployed live; ClickHouse tables created on Box A.

## Follow-ups

- **#74 (optional):** validator-side skip of already-resolved captured txs.
- **Curation:** `script_label` is empty — populate human names for recurring contracts over
  time (our own curation, no external API).
