---
type: Review
title: "Ogmios endpoint conformance review — bean-index HTTP + WebSocket vs ogmios.dev v7.0"
---

# Ogmios endpoint conformance review

- **Status:** **remediated** (2026-06-23) — all findings in the [ogmios-conformance
  plan](../../plan/ogmios-conformance.md) are implemented behind a schema-conformance gate
  (`make conformance-ogmios`). Follow-up progress:
  - **Block rendering (T1.10) — DONE.** `nextBlock` RollForward now streams a fully-decoded Ogmios
    `Block<Praos>` (`OgmiosBlock.render` re-parses the Conway header_body), with a conformant
    `Tip{slot,id,height}` (`OgmiosBlock.tipOf`). `transactions` is omitted (Ogmios marks it
    non-required). Verified: a real Conway block → schema-valid `NextBlockResponse`.
  - **ApplyTxErr decoder (T1.9) — 26 variants typed (whole UTXO+UTXOW tree + GOV deposit + both output-list failures) + a proven scope
    boundary.** `decodeFirst` branches the full Conway predicate-failure tree (LEDGER → UTXOW → UTXO,
    plus the GOV sub-branch). Typed + round-trip + schema-verified (24): the entire UTXO+UTXOW
    surface — `FeeTooSmall`/3122, `BadInputsUtxo`/3117, `InputSetEmpty`/3121, `MaxTxSize`/3119,
    `OutsideValidityInterval`/3118, `InsufficientCollateral`/3128, `IncorrectTotalCollateral`/3135,
    `OutsideForecast`/3130, `ValueNotConserved`/3123, `NonAdaCollateral`/3133, `NoCollateralInputs`/
    3132, `ExecutionUnitsTooLarge`/3134, `WrongNetwork`/3124, `InvalidWitnesses`/3100,
    `MissingSignatories`/3101, `MissingScripts`/3102, `FailingNativeScripts`/3103,
    `ExtraneousScripts`/3104, `MissingMetadataHash`/3105, `MissingMetadata`/3106,
    `ConflictingMetadataHash`/3107, `InvalidMetadata`/3108, `MalformedScripts`/3116 — plus the GOV
    `GovernanceProposalDepositMismatch`/3155. A real **`MaxTxSize` wire-order bug** was caught + fixed
    (`Regression_ogmios60_maxtxsize_mismatch_order`).
    **Proven architectural boundary (by ledger-source inspection):** the full ~74-variant set is
    **not** reconstructable from the raw `ApplyTxErr` — Ogmios enriches its `data` from the tx +
    ledger state that a reject-reason decoder does not have. Confirmed: `ProposalCantFollow` carries a
    `GovPurposeId` but 3162 wants two `ProtocolVersion`s; `InvalidGuardrailsScriptHash` carries one
    `StrictMaybe ScriptHash` but 3163 wants two; `IncorrectDepositDELEG` carries a single `Coin` but
    3151 wants `{expected, provided}`. Only failures whose ledger data equals the Ogmios data map
    cleanly (e.g. `ProposalDepositIncorrect = Mismatch Coin`). The common-rejection surface is
    complete; the remaining cert/gov surface is largely architecturally blocked, with a few
    cleanly-mappable entity/output-list variants left. Unmodelled shapes fall back to `-32000` + raw.
- **Date:** 2026-06-23
- **Scope:** `bean-index`'s Ogmios-compatible JSON-RPC endpoint — `OgmiosRpc`,
  `OgmiosServer` (HTTP), `OgmiosWebSocketServer` + `WebSocketFraming` (WS). Backs
  [ADR-0011](../../decisions/0011-bean-index-component.md).
- **Method:** two parallel reviewers (one HTTP/JSON-RPC, one WebSocket/streaming),
  each reconciled against the **real Ogmios v7.0 JSON schema**
  (`CardanoSolutions/ogmios@master:docs/static/api/v7.0/{ogmios,cardano}.json`) and
  the ogmios.dev docs; every headline finding re-validated live by the author.

## TL;DR (verdict)

- **HTTP/WS request→response RPC works** for the happy path: handshake, ping/pong,
  dispatch of the four implemented methods, and `queryNetwork/tip` + `submitTransaction`
  *success* are byte-for-byte conformant.
- **Chain-sync streaming is broken** — *validated live*: against a real mainnet bean
  deployment the firehose streams **zero blocks**. `findIntersection` ignores the
  client's points, `nextBlock` returns a blockless `direction:"forward"`, and there is
  no `RollBackward`. A real chain-sync client never syncs a block.
- **`submitTransaction` rejection and `queryLedgerState/governanceProposals` are
  non-conformant** (wrong shape) — a schema-validating Ogmios client rejects them.
- The WS framing is **not RFC-6455-robust** (accepts unmasked client frames, drops
  fragmented messages, skips control-frame/UTF-8/RSV checks) — a real hardening gap,
  but it does not block well-behaved Ogmios clients.

## Critical discovery: `mainnet.idx.kalxas.com/ogmios` is bean, not Ogmios

The endpoint suggested as a validation oracle **is itself running cardano-bean**, so it
cannot validate bean against Ogmios (circular). Verified:

- `queryLedgerState/{epoch,protocolParameters}`, `queryNetwork/{blockHeight,startTime}`
  — all return `-32601 method not found`. Real Ogmios implements every one; this endpoint
  serves *only* bean's exact four-method set (`queryNetwork/tip`, `queryLedgerState/utxo`,
  `queryLedgerState/governanceProposals`, `submitTransaction`).
- `governanceProposals` → `{"proposalCount":0}` — bean's custom shape (real Ogmios returns
  an array of `GovernanceProposalState`).
- `GET /health` → bean's `-32700` JSON-RPC parse error (real Ogmios serves a health JSON).
- the invalid-address error wording is bean's `Bech32.decode` message.

Consequence: kalxas is a **live bean instance** — excellent for exercising bean's real
https/wss/streaming transport, **useless as a conformance oracle**. Conformance here is
judged against the published Ogmios schema; kalxas supplies bean's actual emitted bytes.

## Live validation evidence (author-reproduced)

**HTTP (curl, POST JSON-RPC):**

```
queryNetwork/tip                → {"result":{"slot":190610598,"id":"a323…a179"},…}   ✓ matches PointOrOrigin
queryNetwork/bogus              → {"error":{"code":-32601,"message":"method not found: …"},…}
queryLedgerState/governanceProposals → {"result":{"proposalCount":0},…}              ✗ object, not array
queryLedgerState/utxo (no params)    → {"result":[],…}                               ✗ unsupported variant → []
queryLedgerState/epoch          → {"error":{"code":-32601,…}}                        (kalxas == bean)
```

**WebSocket (websocat, wss): chain-sync — zero blocks streamed.**

```
findIntersection(["origin"])    → intersection = CURRENT TIP (slot 190611479), not origin
findIntersection([bogus point]) → intersection = CURRENT TIP (slot 190611494), not IntersectionNotFound
nextBlock ×4                    → {"direction":"forward","tip":{…}}   (no "block" field, every time)
```

The bogus-point test is decisive: a non-existent point still returns the tip, proving
`findIntersection` ignores `params.points`; `nextBlock` then forward-rolls from an empty
cursor and yields no block. Handshake, ping/pong, and sequential RPC on one socket all work.

## Findings — HTTP / JSON-RPC

| # | Area / method | Bean behavior (file) | Real Ogmios v7.0 | Severity | Fix |
|---|---|---|---|---|---|
| H1 | submitTransaction reject — missing `data` | `{code:3122,message:"transaction rejected: <ApplyTxErr hex>"}`, no `data` (`OgmiosRpc.java:194`) | every `SubmitTransactionFailure` requires `{code,message,data}`; `data` is a typed object; `message` is human text | **BLOCKER** | decode `ApplyTxErr` → typed `{code,message,data}` |
| H2 | submitTransaction reject — wrong code | hardcoded `3122` for *all* rejections (`:194`) | `3122` is specifically `TransactionFeeTooSmall` (one of ~69 typed codes) | **MAJOR** | map each ledger error to its code, or use a non-colliding generic |
| H3 | governanceProposals — wrong type | `{proposalCount:n}` (`:171-174`) | array of `GovernanceProposalState` `{proposal,action,deposit,returnAccount,metadata,since,until,votes}` | **BLOCKER** | build the array, or return an explicit "unsupported" error |
| H4 | utxo — unsupported variants lie | only `params.addresses`; `outputReferences` + whole-set → `[]` (`:137`) | `params` is `oneOf` `UtxoByOutputReferences \| UtxoByAddresses \| WholeUtxo` | **MAJOR** | implement `outputReferences`; error (not `[]`) for unsupported |
| H5 | utxo — omits datum/script | entry only `{transaction,index,address,value}` (`:150-157`) | optional `datumHash`,`datum`,`script` when present | **MAJOR** | populate, or document the subset |
| H6 | `method` on generic error | error envelope echoes `method` (`:208-211`) | `RpcError` is `{jsonrpc,error}` with `additionalProperties:false` — no `method` on *generic* errors (success/method-errors may) | **MINOR** | drop `method` from generic errors |
| H7 | batch body crashes | JSON array body → ClassCast leaked in `message` (`:69`) | batch = array→array of responses | **MINOR** | clean `-32600`, or support batch |
| H8 | `-32700` for shape errors | empty/wrong-shape body → `-32700 parse error` (`OgmiosServer.java:74-77`) | `-32700` = invalid JSON only; `-32600` = invalid request | **MINOR** | split parse vs shape |
| H9 | no `/health`, no dashboard | every path → JSON-RPC parser (`OgmiosServer.java:62`) | `GET /health` (status JSON) + `/` dashboard | **MAJOR** | add a real `/health` |
| H10 | content-type ignored, always 200 | dispatch regardless; errors are HTTP 200 (`:74-82`) | lenient; 200-for-RPC-error acceptable | OK | optional 405 on non-POST |

## Findings — WebSocket / chain-sync streaming

| # | Area | Bean behavior (file, live) | Spec | Severity | Fix |
|---|---|---|---|---|---|
| W1 | streaming — zero blocks | cursor starts at height `0`, `blockByHeight(0)`; `InMemoryBlockStore` keyed by absolute height, bounded recent window (`OgmiosWebSocketServer.java:169-171`) → 0 retained at height 0. *Live: 0 blocks.* | `nextBlock` streams RollForward blocks | **BLOCKER** | seed cursor from the intersection / lowest retained height; back the firehose with the persistent block store for historical reads |
| W2 | findIntersection ignores points | no `points`/`params` read; always returns tip (`:159-163`). *Live: bogus point → tip.* | intersect client points; return point or `IntersectionNotFound` | **BLOCKER** | parse `params.points`, resolve to a height, seed cursor; emit `IntersectionNotFound` |
| W3 | no RollBackward | forward-only from cursor 0 (`:144-151`) | first `nextBlock` after intersect = RollBackward to it; RollBackward on reorg | **MAJOR** | emit RollBackward `{direction:"backward",point,tip}` (store has `rollbackToHeight`) |
| W4 | no wait at tip; blockless forward | returns `{direction:forward,tip}` with no block at tip (`:182-185`). *Live-confirmed.* | `nextBlock` blocks until a new block; RollForward always carries `block` | **MAJOR** | await on ingest; never emit a blockless forward |
| W5 | accepts unmasked client frames | `masked` read but never enforced (`WebSocketFraming.java:78`) | RFC 6455 §5.1: server MUST close (1002) on unmasked client frame | **MAJOR** | reject/close 1002 if `!masked` |
| W6 | fragmentation dropped | FIN ignored (`opcode = b0 & 0x0F`); continuation (0x0) silently skipped (`OgmiosWebSocketServer.java:118-120`) | RFC 6455 §5.4: reassemble 0x1/0x0 by FIN | **MAJOR** | track FIN; reassemble fragments |
| W7 | no control-frame validation | PING/PONG/CLOSE >125 bytes or FIN=0 accepted (`:114-117`) | RFC 6455 §5.5: control ≤125 bytes, never fragmented | **MAJOR** | reject >125 / FIN=0 with 1002 |
| W8 | no UTF-8 validation | `new String(payload, UTF_8)` replaces invalid bytes (`:121`) | RFC 6455 §8.1: invalid UTF-8 → close 1007 | **MINOR** | strict decode; close 1007 |
| W9 | close frame: empty, ignores peer code | `closeFrame()` empty payload (`WebSocketFraming.java:110-111`) | RFC 6455 §5.5.1: echo 2-byte status (1000) | **MINOR** | echo close status/reason |
| W10 | no RSV check | RSV1-3 never inspected (`:73`) | RFC 6455 §5.2: non-zero RSV → fail (1002) | **MINOR** | reject non-zero RSV |
| W11 | concurrency — OK | per-connection local `cursor`, one virtual thread/socket; `OgmiosRpc` syncs on `index`; store fully `synchronized` | — | OK | keep single-reader cursor |
| W12 | handshake — OK | `Sec-WebSocket-Accept = base64(SHA1(key+GUID))`, 101 well-formed; server frames unmasked | RFC 6455 §1.3, §4.2.2 | OK | — |

## What is conformant (verified byte-for-byte)

`queryNetwork/tip` (`PointOrOrigin`); `submitTransaction` *success* (`{transaction:{id}}`);
the UTxO value/multi-asset encoding (56-hex policy, 0–64-hex asset name, `ada.lovelace`,
integer quantities); the success-envelope `method` echo; the WS opening handshake;
ping/pong; and per-connection cursor isolation.

## Critical-review caveats (where the raw findings are tempered)

- **W5–W10 (framing robustness)** are real RFC gaps but do **not** break well-behaved
  Ogmios clients (which always mask and rarely fragment small JSON). They are
  adversarial-input / hardening defects, not happy-path blockers — fix, but after the
  functional blockers.
- **H6 (`method` on generic errors)** is a strict-schema nicety; most clients parse
  leniently. Low impact.
- The genuine **functional blockers** are streaming (W1–W4), submit-reject (H1/H2), and
  governanceProposals (H3) — these make a conformant client actually fail.
- **W1 has a design dependency**, not just a bug: the firehose is backed by a *bounded
  in-memory recent window*, so it physically cannot serve chain-sync from origin/genesis.
  Lifting it requires deciding whether chain-sync reads from the persistent block store
  (historical) or is explicitly scoped to a recent point (with honest `IntersectionNotFound`).
  See the plan.

## Links

- Remediation plan + step-by-step todo: [ogmios-conformance plan](../../plan/ogmios-conformance.md)
- Component decision: [ADR-0011 bean-index](../../decisions/0011-bean-index-component.md)
- Source: `bean-index/src/main/java/com/zw3rk/bean/index/http/{OgmiosRpc,OgmiosServer,OgmiosWebSocketServer,WebSocketFraming}.java`
- Oracle: ogmios.dev/api · `CardanoSolutions/ogmios` `docs/static/api/v7.0/{ogmios,cardano}.json`
