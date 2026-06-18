# LocalTxSubmission: reject-reason encoding + a UTxO-view mismatch (#42)

> Found 2026-06-18/19 trying to submit a pool re-registration through bean's N2C socket (the
> "bean to submit" path). M4.2 proved *simple* txs submit; a **cert-carrying** tx surfaced two
> distinct bugs. Two parts: **(B)** the reject-reason wire encoding, **(A)** why bean rejects.

## Symptom

```
$ cardano-cli conway transaction submit --tx-file rereg.signed --socket-path <bean>
Error: … LocalTxSubmission … ServerHasAgency (SingBusy) (DeserialiseFailure 2 "expected list len")
```

cardano-cli dies decoding bean's **reply**, at byte 2 (the reject reason). With the new diagnostic
(`6d6d4a54`, `NodeToClientServer.admit`) bean now logs its verdict:

```
📥 [n2c-submit] REJECTED: input not found in UTxO: 1a809ff9…#0
```

## (B) Reject-reason encoding — confirmed bug

`LocalTxSubmission` (mini-protocol 6): `msgRejectTx = [2, rejectReason]`, where `rejectReason` is the
era's `ApplyTxErr`. bean encodes it as a **CBOR text string** (`NodeToClientServer.admit`:
`new CborWriter().writeText(reason)`, a documented shortcut). But cardano-cli decodes the reason as a
**`HardForkApplyTxErr`**, which the consensus reference encodes via `encodeNS` (an N-ary sum) as a
**list** `[eraIndex, eraApplyTxErr]` (`ouroboros-consensus/.../HardFork/Combinator/Serialisation/`,
`HardForkApplyTxErrFromEra`/`WrongEra`). A text string where a list is expected ⇒ `expected list len`
at byte 2. So **every rejection breaks the client** (the accept path `[1]` is fine — M4.2).

**Fix:** encode the reject reason as a decodable era-wrapped `HardForkApplyTxErr` — minimally a
list `[conwayEraIndex, <Conway ApplyTxErr>]`. cardano-cli decodes the full structure, so the inner
Conway error must be structurally valid (the deep ledger-error sum); a faithful subset that
round-trips through the cardano-cli decoder is the goal.

## (A) Why bean rejected — `input not found in UTxO`

bean rejected because the tx input `1a809ff9…#0` was "not found in UTxO" — yet that is the exact
input bean's **own** `query utxo` served when the tx was built. Caveat: the capture above was while
the node was **mid-catch-up / wedged** (see [[restart-stuck-on-fork]]), so its UTxO view was behind
the tip and legitimately lacked the recent wallet change output. **The at-tip reason is not yet
confirmed** — the producer is currently stuck on a fork and cannot reach the tip for a clean re-test.

Two hypotheses to disambiguate once the node is at the tip:
1. **Benign:** at the tip bean *does* have the input → it accepts (the original failure was the
   transient catch-up state). Then (A) is "don't submit against a not-caught-up node".
2. **Real bug:** at the tip bean still says "input not found" → the **mempool's validation UTxO ≠ the
   `query utxo` view** (`Mempool` full-validation `tipUtxo` vs the `SnapshotUtxo` that LocalStateQuery
   serves). A client that builds against `query utxo` then can never submit. Then fix = keep the two
   UTxO views consistent (the mempool must validate against the same live UTxO the query reports).

## Build/submit path that works (bean-only)

`transaction build` and `query stake-pools` against bean **hang** (bean doesn't serve the
deposit-sizing query, tag 10). The working bean-only flow: **`build-raw`** + bean's `query utxo` +
`query protocol-parameters` (both served) → sign → **`transaction submit` via bean**. The build
succeeds; the *submit* is what hits (A)/(B) above.

## Test plan (+/- + regression)

- **(B) encoding** — *positive:* a rejection encodes to a CBOR list that re-decodes as a
  `HardForkApplyTxErr` (era index + an ApplyTxErr); assert structure/round-trip. *negative:* a null /
  empty reason still produces a well-formed reject. *regression:* the "text string" reply must never
  recur (assert the reason's CBOR major type is array, not text).
- **(A) UTxO view** — *positive:* a valid tx whose input is in the live UTxO is **accepted**.
  *negative:* a tx spending a genuinely-absent input is rejected `input not found`. *regression:* a
  tx whose input is present in `query utxo` is **not** rejected `input not found` by the mempool
  (pins the two-views-consistent invariant) — only meaningful once confirmed against an at-tip node.

Diagnostic groundwork landed: `6d6d4a54` (log the verdict). The encoding + at-tip diagnosis remain.
