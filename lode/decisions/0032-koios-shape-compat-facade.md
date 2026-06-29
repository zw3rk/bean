---
type: ADR
title: "ADR-0032: Koios-shape compatibility — adopt Koios field names on the Rich routes, decline a drop-in /koios facade"
---

# ADR-0032: Koios-shape compatibility facade — decision

- **Status:** **Proposed** (2026-06-29).
- **Date:** 2026-06-29.
- **Grounding:** the [Koios↔Kalxas parity report](../reports/2026-06-29-koios-kalxas-parity.md)
  (the two-target Worker ∪ bean-index model + the per-surface native shapes) and the
  [Koios parity roadmap](../plan/koios-parity-roadmap.md) **Phase 5 / KP-8.x** (the decision this ADR
  closes).
- **Related:** [ADR-0011](0011-bean-index-component.md) (bean-index serves the chain data under four
  **native** interop shapes — Kupo / Ogmios / UtxoRPC / Rich — the thing a Koios facade would sit in
  front of), the product boundary in `lode/plan/kalxas-taptools-plus-roadmap.md` (Kalxas's committed
  target is **TapTools-plus**, not Koios).

## Context

The Kalxas stack already serves the Koios *data* under **five surfaces, each in its own idiomatic
shape**: Kupo HTTP (Kupo match JSON), Ogmios (JSON-RPC 2.0), UtxoRPC (Connect), the Rich entity HTTP
(bean's own entity JSON: `/address`, `/asset`, `/policy`, `/pool`, `/gov`, `/handle`), and the Worker
(market/observatory JSON). The whole stack already answers a large share of Koios endpoints, but
**none in Koios's wire shape**. Koios has a *specific* contract that is its own surface:

- **Paths** are flat snake-case (`/pool_info`, `/asset_info`, `/address_info`), not entity trees.
- **Bulk reads are `POST` with a `_body` containing arrays** (`{"_pool_bech32":[…]}`), not GET-per-entity.
- **PostgREST query semantics** on every route: `select=col1,col2`, horizontal filters `col=op.val`
  (`eq.`, `gt.`, `in.(…)`), `order=col.desc`, paging via the `Range` header / `limit`/`offset`,
  `Prefer: count=…`.
- **Field shapes**: bech32 ids (`pool1…`, `stake1…`, `drep1…`), **lovelace as decimal strings**,
  asset names as hex, named JSON keys (`pool_id_bech32`, `fixed_cost`, `meta_url`, `total_supply`, …).

So "drop-in Koios compatibility" is a *second contract* — path scheme **plus** a query language
**plus** byte-shaped JSON — layered over surfaces that already exist and are already tested. The
roadmap parked this as **Phase 5 / KP-8.1** because it is a product decision, not a routing gap.

**Who actually consumes Kalxas?** Market-intelligence dashboards, the observatory, and a first-party
explorer / wallet backend — all consuming *our* shapes. The product is **explicitly not advertised as
a Koios replacement** (TapTools-plus is the committed target). There is, today, **no named external
consumer that already integrates a Koios SDK and wants to swap base URLs** — the only class of
consumer a true drop-in facade benefits.

## Options

### (A) Ship a thin `/koios/*` translation facade
A gateway maps Koios paths → the owning bean-index surface, reshapes responses to byte-compatible
Koios JSON, and accepts PostgREST query params. **Pro:** genuinely drop-in — existing Koios SDKs work
unmodified. **Con:** a second full contract to own on top of the four native ones — 102 endpoint
shapes + the PostgREST query language; **PostgREST semantics are large and open-ended** (the cost and
bug surface live in `select=`/`op.val`/`order=`/`Range`/`_body`-bulk emulation); per-request reshape
cost; a golden-vector maintenance treadmill against an upstream that versions independently — **for a
consumer that does not exist yet**.

### (B) Per-surface native shapes only (status quo)
Clients adapt to Kupo / Ogmios / UtxoRPC / Rich shapes. **Pro:** zero translation layer; each surface
is idiomatic, implemented, conformance-tested. **Con:** not drop-in; first-party explorer/wallet
consumers must field-map in N places.

### (C) Hybrid — Koios JSON field NAMES on the Rich routes, no PostgREST
Keep the Rich entity routes (paths, GET-per-entity, our paging), but make their **JSON field names
and value encodings match Koios** where cheap: bech32 ids, lovelace as decimal strings, hex asset
names, Koios key names (`pool_id_bech32`, `fixed_cost`, `meta_url`, `total_supply`, `tx_hash`, …). No
Koios paths, no `POST _body` bulk arrays, no PostgREST grammar. **Pro:** captures most of A's
practical benefit (a consumer that reads Koios docs recognises the fields; a wallet/explorer maps one
shape, not five) at a fraction of the cost — it is field naming on routes we build anyway. **Con:**
still not drop-in for a Koios SDK; it is *shape* familiarity, not *contract* compatibility.

## Decision

**Adopt Option (C): make the Rich entity routes Koios-*field-name*-compatible, and explicitly decline
Option (A) — no drop-in `/koios/*` PostgREST facade — until a named external Koios-client integration
becomes a committed requirement.**

1. **(C) now.** As the Phase-1 Rich routes land (WS-1 pool, WS-2 governance, WS-3/4 asset-mint +
   tx-metadata), serialize their JSON with **Koios field names and value encodings**. This is a
   serialization-time choice, not a new layer.
2. **(A) is deferred, not designed.** We do not build the `/koios/*` gateway or implement PostgREST
   semantics speculatively. If a concrete external Koios-speaking consumer is committed to, we revisit
   A, scoped narrowly to the handful of endpoint families that consumer needs, never all 102 and
   never the full PostgREST grammar up front.
3. **(B) is the substrate** — C is B with disciplined field naming, so the native surfaces stay
   primary and idiomatic.

### Rationale
- **Match the consumer, not the optics.** Every real consumer is first-party and reads our shapes;
  the only beneficiary of A's drop-in property is a hypothetical third party that has *already* paid
  Koios's integration cost — and Kalxas is not sold to them.
- **A duplicates four already-tested surfaces** (ADR-0011) and re-wraps them into a fifth shape we'd
  also have to keep correct against an upstream that versions independently.
- **PostgREST is the expensive, low-yield half.** Path mapping is mechanical; C drops the query-
  language half while keeping the cheap, high-yield field-familiarity half.
- **C is nearly free and forward-compatible.** If A is ever justified, the facade's reshape step
  becomes trivial because the Rich JSON is already in Koios's vocabulary — C is a down-payment on A.

### Minimal scope for (C)
Adopt Koios field names on the Rich routes as they land: **Pool** (`pool_id_bech32`, `fixed_cost`,
`pledge`, `reward_addr`, `owners`, `relays`, `vrf_key_hash`, `meta_url`, `meta_hash`,
`retiring_epoch`); **Governance** (`proposal_id`, `voter_role`, `drep_id` bech32, `meta_url`);
**Asset** (`policy_id`, `asset_name` hex, `fingerprint` `asset1…`, `total_supply` string, `mint_cnt`,
`burn_cnt`); **Address/account** (bech32 ids, balance as decimal string); **Tx** (`tx_hash`,
`block_hash`, `block_height`, metadata keyed by label). Cross-cutting: bech32 ids, lovelace as decimal
strings, hex asset names, arrays-of-objects. **NOT in C:** Koios flat paths, `POST {_body:[…]}` bulk
arrays, the PostgREST grammar.

**Golden-vector testing:** per family, capture a small golden set from a live Koios via
`make koios-parity-live KOIOS_BASE=…` and assert field-name / value-encoding compatibility on the
Rich route (field-subset + shape diff: key present, bech32 where Koios is bech32, amount-as-string
where Koios is a string) — **not** a byte-identical whole-response diff (we do not claim the
path/query contract). Negative vectors: malformed id, absent entity, wrong-network id.

## Consequences
- Native surfaces stay primary and idiomatic (B preserved); no second contract, no PostgREST
  emulation, no per-request reshape layer, no Koios-version coupling treadmill.
- First-party explorer/wallet consumers map one vocabulary, not five.
- **Not drop-in for Koios SDKs, by choice.** Kalxas is documented as *Koios-field-familiar*, not a
  Koios endpoint. A is unblocked by a later ADR if a real integration needs it; C has done the reshape
  groundwork.
- Parity scorecard semantics unchanged: the combined floor ratchets on *data served*, independent of
  shape; C adds a field-shape assertion on top.
- Cost: a per-family field-naming pass during WS-1…WS-4 + a small Koios golden set in CI. Bounded,
  one-time per family; no standing facade to maintain.

## KP-8.x tasks resolved
- **KP-8.1** — **RESOLVED.** Per-surface native shapes (B) + Koios field names on the Rich routes (C);
  a full drop-in `/koios/*` PostgREST facade (A) is declined/deferred behind a named external
  Koios-client requirement.
- **KP-8.2** — **NOT triggered now** (A deferred); re-scoped to C's serialization-time field naming.
- **KP-8.3** — **RE-SCOPED + retained.** Keep capturing live-Koios goldens, asserting field-name /
  encoding compatibility on the Rich routes, pinned in the parity manifest, gated by `make koios-parity`.

## Status / next steps
Proposed. On acceptance: fold the C field-naming convention into the WS-1/WS-2 Rich routes (a
serialization choice, not a separate work item), add per-family Koios golden vectors to the parity
manifest, and update the parity report framing to "Koios-field-familiar, not a drop-in Koios endpoint."
Revisit A only on a committed external Koios-client integration, via a follow-up ADR.
