# Certified endorser blocks carry phase-1-invalid transactions on magic-164

**To:** ouroboros-leios / ouroboros-consensus-leios maintainers
**From:** Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd. (cardano-bean node)
**Date:** 2026-08-29
**Network:** magic-164 "musashi" (Leios testnet, Dijkstra era, 1 s slots)
**Severity:** high (protocol safety on the deployed prototype; testnet only, no production exposure)

## Summary

On magic-164, endorser blocks (EBs) are being **certified and adopted on-chain while carrying
transactions that fail phase-1 (Shelley `UTXOW`) validation** — specifically transactions that
spend a key-locked UTxO without a witness from that key. An independent Cardano node
implementation (cardano-bean) rejects these transactions and enters a standing Gate-B
disagreement; the rest of the network certifies them via a ~3/4-weight vote quorum.

The mechanism is in the prototype's design, not an implementation slip: **no phase-1 validation
exists on the vote path or the apply path.** A vote attests that a closure is *available*, not
that it is *valid*, and CertRB application folds the closure with `ValidateNone`. The only
phase-1 gate in the pipeline is mempool admission on whichever node first accepted the tx; a tx
that bypasses or predates that gate is never re-checked.

## Update — 2026-08-30 (prototype-2026w35)

w35 shipped the day after this disclosure. Per the compatibility assessment
(`lode/reports/2026-08-30-leios-prototype-2026w35-compat-assessment.md`, read against the exact
pinned `ouroboros-consensus` revision `1820edf5e`), it addresses **one** of the two recommended
gates below and leaves the other open:

- **Recommendation 1 (vote-time validation) — implemented, verbatim in spirit.** New
  `validateEbClosure` (`ouroboros-consensus/src/ouroboros-consensus/LeiosVoting.hs`, at the pinned
  revision) loads the closure from LeiosDb, resolves its input UTxO, ticks the announcing RB's
  ledger state to the EB's slot, and applies **every tx with full validation** before signing a
  vote; any failure yields `EbTxsInvalid` and no vote. This is consensus#2235, closing
  [leios#1016]. It closes the vote-path gap this disclosure describes: an *upstream, w35* voter
  can no longer certify a closure it has not itself phase-1-validated.
- **Recommendation 2 (apply-time validation) — NOT implemented, anywhere, still.**
  `applyLeiosClosure` (`ouroboros-consensus-cardano/.../Shelley/Ledger/Leios.hs`) still folds a
  certified closure with `STS.ValidateNone` at the w35 pin — the exact code this disclosure's
  "Mechanism" section quotes is unchanged. The comment upstream now reads "TODO: Ask ledger for an
  'applyTxNoValidation'" — acknowledged, not closed. **A certified-but-invalid EB is still applied
  unvalidated by every node, w35 included.** w35 makes it harder to *certify* one (recommendation
  1); it does not make it safe to *apply* one if it is certified anyway. The residual trust anchor
  described below ("the network's own quorum") is now the *only* gate, not a belt-and-suspenders
  one.

**New live evidence (today, magic-164 producer, a chain rebuilt from genesis) materially
strengthens this disclosure** — the phase-1-invalid-closure class recurs, is not rare, and is not
limited to missing witnesses:

```
LEIOS GATE-B DISAGREEMENT (#1): cert block 5cca1806fb8c (slot 1798479) / EB fb2ba66ee36d —
  Gate B rejected it [certified EB carries a tx that fails phase-1: missing required vkey
  witness(es) 3182…]
cert block cd59d107c9f7 (slot 1128543) / EB 2f71f279d96c — … IncompleteWithdrawals: declared
  7427210964 …
```

233 such `DISAGREEMENT` log lines total. bean's own Gate B (`LeiosEbValidatingGate`, wired into
`EbFoldingBlockSink`) is in **MONITOR** mode (`-Dcardano.bean.leios.eb.enforce=false`) on this
producer, so it logs each rejection and applies the EB anyway — the same `ValidateNone` posture as
every other node on the chain, by deliberate posture choice, not a bean-side bug (the enforce-flip
precondition for turning MONITOR into a hard reject is written up separately; see
`lode/reports/2026-08-30-leios-eb-gateb-enforce-precondition.md`).

**bean's own votes are part of the problem, not just an observer of it.** Read from
`vote-ledger-leios.csv`: of bean's 216 most recent cast votes, **165 (76%) carry
`closure_path=NONE`** — i.e. bean voted for an EB's certification **without holding its closure at
all**, let alone validating it. bean does not (yet) run anything resembling upstream's
`validateEbClosure` on its own vote path (that gap is tracked separately — Part C action 1 of the
compat assessment — and is **explicitly out of scope for the change that produced this update**;
another workstream owns `LeiosProducerService`). Until it does, bean's stake is presently
*helping certify* the exact class of closure this disclosure is about, on both sides of the w35
line: pre-w35 by construction (no vote-time check existed anywhere), and post-w35 because bean's
vote path never adopted the norm w35 just established upstream.

**Bottom line after w35:** the vote-time gap this disclosure led with is closed **upstream**
(not in bean); the apply-time gap (recommendation 2) is open **everywhere**, bean included; and
bean's own non-validating votes remain a live contribution to the risk regardless of what upstream
ships. The guarantee the network relies on today is exactly what the original "Impact" section
below says: quorum certifies availability, not validity, and nothing revalidates before applying.

[leios#1016]: https://github.com/input-output-hk/ouroboros-leios/issues/1016

## Evidence — one worked transaction

Transaction `beba64bbec6daeab97b7c6bad00b3cdf8ca1e95688e24b95176646b2cde87caf`, certified in EB
`c8f3cbb3169f…` (announce slot 1850602), on-chain in the certifying ranking block at index 0.
Extracted read-only from the producer's closure store; txid recomputed from body bytes.

```
body
  input     9e80470113…c1256310 #1        -> parent output #1, locked by key 318277a2…
  output #0 base 00|ea47f1e3…|6bc0a694…            1_000_000_000   (to the signing key)
  output #1 enterprise 60|318277a2…       28_717_892_717_017_240   (change, to the input's owner)
  fee       250_000
  value conservation: exact (out0 + out1 + fee == parent out#1)
witness set — ONE vkey witness
  vkey    c6f8c10edf70…debeebb1
  keyhash ea47f1e3…   (= blake2b-224 of that vkey)   != 318277a2…
  sig     30fb5c74…   valid Ed25519 over the txid (independent RFC-8032 check)
```

The signature is genuine — the transaction is signed correctly by the **wrong** key. The spent
input resolves to parent transaction `9e80…6310` output #1, an enterprise address key-locked by
`318277a2…`. Spending it requires a witness from `318277a2…`; the tx supplies only `ea47f1e3…`.
Cross-checked independently via KleioScan: the input address bech32-decodes to `60|318277a2…`,
byte-identical to bean's view. The same defect recurs in the parent step (`b4e18a7e…#1`), so two
recorded disagreements share one root cause.

`318277a2…` **holds its own key** — vkey `6b09a7b2…` (hashing to `318277a2…`) signs other
transactions already on this chain, including a pool registration. The invalid transactions read
as a funding/load-generator tool signing a self-move with the *destination* key instead of the
*input* key. They surface roughly once every few hours, i.e. systematically, not opportunistically.

## Mechanism (source references)

Verified twice: against a locally pinned `ouroboros-consensus-leios` revision `6dc84b8`
(2026-08-09) and against `origin/leios-prototype` at `6a9999d` (2026-08-28). The cited code is
identical in both; the two revisions are on diverged lineages, so the mechanism spans the window
in which these disagreements occurred. **Not established:** which revision the magic-164 nodes
actually run.

- **Vote path** — a voter votes once the closure is *acquired* (downloaded, tip matches the
  announcing block, inside the window). No phase-1 validation anywhere in the vote path.
- **Apply path** — `Forker.hs`: CertRB application folds the closure onto an unticked ledger
  state *without validation* (`ValidateNone`), with the comment: "The closure has already been
  individually validated when each tx was inserted into the LeiosDb, so we trust it here."
- **Consequence** — the "validated when inserted into the LeiosDb" assumption is the sole gate,
  and it is bypassable/pre-dateable. When it is missed, every honest node certifies *availability*
  and an invalid transaction rides the quorum onto the chain.

## Impact — theft vector analysis

The shape is a textbook unauthorized spend: a transaction consuming a UTxO whose key the author
does not hold, paying value to a key the author *does* hold, certified and applied. The apply
path (`ValidateNone`) would not stop a deliberately crafted version that directs the *entire*
input to an attacker rather than skimming and returning change.

**What is proven:** the network certifies phase-1-invalid (missing-witness) transactions, and the
apply path does not revalidate. **What is not proven:** an actual adversarial theft. The observed
instances are the funding generator's own wrong-key self-moves within one operator's control, not
an external party spending a victim's funds. The vector is real and would be exploitable by a
genuine adversary; the demonstrated instance is a bug, not an attack.

This is testnet ada with no economic value, and Leios is not on mainnet — so there is no
production exposure today. The finding is about the prototype's safety model before any such
deployment.

## Recommendation

Re-establish a phase-1 gate that a transaction cannot bypass on its way into a certified closure.
Candidate points, in increasing cost:

1. **Vote-time validation** — a voter validates the acquired closure against the ledger state it
   would extend before voting. Closes the gap at the quorum, where trust is actually conferred.
   **STATUS (2026-08-30): implemented upstream in prototype-2026w35** (`validateEbClosure`, pin
   `1820edf5e`, closes [leios#1016]) — see the Update section above. Not yet mirrored in bean's own
   vote path.
2. **Apply-time validation** — replace `ValidateNone` on the CertRB fold with real validation,
   failing closed on an invalid closure. Safest, most expensive; also changes the "certificate
   wins" contract and needs a defined behaviour when a *certified* closure is invalid.
   **STATUS (2026-08-30): still open upstream** (`applyLeiosClosure` unchanged at the w35 pin) —
   this remains the live gap; see the Update section above.
3. **Insertion-time hardening** — ensure every path that inserts a tx into the LeiosDb (not only
   mempool admission) runs phase-1, so the existing `ValidateNone` assumption actually holds.
   **STATUS (2026-08-30): not addressed by w35** (out of scope for the consensus#2235 change).

cardano-bean already performs phase-1 on the closure (Gate B) and detects these; it runs in
MONITOR on magic-164 so it follows the chain rather than parking. We are happy to supply the raw
closure bytes, the extraction tooling, and additional instances on request.

## What we did NOT do

No exploit was constructed or submitted. No transaction was crafted to spend any address we do
not control. This is analysis of observed on-chain data only.
