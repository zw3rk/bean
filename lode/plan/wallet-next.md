---
type: Plan
title: "bean-wallet — checkpoint & next design"
---

# bean-wallet — checkpoint & next design

Pinned 2026-06-11. The bean-wallet feature line is paused here in a known-good
state; this records exactly where it stands and the next two design items.

## Exact state (paused, known-good)

- **Branch:** `worktree-golden-spinning-simon` (the bean-wallet line), to be
  rebased onto `master`.
- **Build/tests:** `nix develop -c gradle :bean-wallet:test` green; everything
  committed (clean tree at the pin).
- **Proven live on Preview** (the session's verifications):
  - Send pipeline end-to-end (wallet → bean → network), min-fee correct.
  - **Double-send while a tx is in flight works** (mempool-aware coin selection +
    optimistic insert + forced reconcile).
  - Chain follower builds a tx history; live confirmation depth shown; history
    persists across restarts (`WalletTxIndex`).

### What shipped this session (newest first)
- `reflect a submitted tx in the mempool immediately` — on `AcceptTx`,
  `SendPanel.pendingEntry` optimistically inserts the tx into the mempool view
  (inputs; recipient `#0`, change `#1`; net `−(sent+fee)`) and `triggerSync(true)`
  reconciles it. Closes the submit→poll window.
- `mempool-aware coin selection + spendable balance` —
  `state/MempoolUtxos.spendable(confirmed, ourPending)` = confirmed − pending
  spends + pending change. `SendPanel` selects + shows balance from it.
- `persist the followed tx history` — `WalletTxIndex` (our CBOR codec) at
  `~/.cardano-bean/wallet-index/<network>-<paymentKeyHash(0,0,0)>.cbor`;
  `ChainHistory` resume ctor.
- `stop dropping consumed UTxOs and old transactions` — keep only wallet-active
  blocks; own history across reconnects; draw consumed inputs via
  `TxHistory.knownValues` + `UtxoGraphView.valuesSeen`.
- `multi-hop graph` + `Sankey mode` + earlier graph work — `GraphLayout` (pure,
  tested) DAG, longest-path columns; `UtxoGraphView` renderer.
- `LocalChainSync follower` — `ChainFollower` + `ChainHistory` (pure, tested).
- ADR-0011 scoping a separate `bean-index` (history is an indexer's job, not the
  node's). See `lode/decisions/0011-bean-index-component.md`.

### Runtime (worktree-local)
Everything is relative to this worktree (never the main repo or a shared path):
- snapshot `db/preview/db/ledger/<slot>` (fetched via `make snapshot NETWORK=preview
  START=<latest-immutable>`, ~1.3 GB tail); mithril-client `.cache/`.
- chaindb/overlay/socket `node-app/db/preview/`.
- wallet vault `~/.cardano-bean/wallet.bnv`; wallet index `~/.cardano-bean/wallet-index/`.

**Resume:** `nix develop -c make node NETWORK=preview` (snapshot load ~2 min),
then `nix develop -c make wallet WALLET_SOCKET=node-app/db/preview/node.socket`.
**Hard rule:** never run any `gradle` build/test while `make node`/`make wallet`
are live — it SIGTERMs them. Build first, launch last.

---

## Design item 1 — graph: anchor on the current UTxO column, collapse history — DONE

**Implemented (commit `057a25e`).** `GraphLayout` now pins all current UTxOs to one
anchor column, lays history to the left (flagged `collapsed`), and grows pending
to the right; `UtxoGraphView` draws collapsed nodes as circles with details on
hover. Tests cover alignment, collapse, and pending-right. Original design below.

Today `GraphLayout` grows left→right from the network with current UTxOs as
scattered right-hand leaves, so it sprawls. Redesign:

- **Anchor: all unspent (current) UTxOs in a single column**, aligned. This is
  the visual centre of gravity.
- **History grows to the LEFT** of that column (provenance: the txs and the
  already-spent UTxOs that led to each current UTxO), not to the right.
- **Collapse spent txs and spent outputs into small circles** — a tx circle in
  the tx colour, a spent-output circle in the spent-output colour — with the full
  details (id, amount, address) shown **on hover**. Keeps the UTxO nature and the
  information while reclaiming most of the space the full cards eat.
- **Pending / in-flight UTxOs still grow to the RIGHT** of the current column (as
  full nodes), until they are committed to the network — then they migrate into
  the current column and their spent inputs collapse leftward.

Net effect: a compact, readable "now" column, history compressed to circles on
the left, in-flight activity expanding on the right. Implementation touches
`GraphLayout` (re-root the layering on the current-UTxO column; left = ancestors,
right = pending) and `UtxoGraphView` (circle renderer + hover popovers; current
behaviour for the live column). The `valuesSeen` cache already gives spent nodes
their values.

## Design item 2 — advanced send dialog (build arbitrary transactions)

The current `SendPanel` builds a single-recipient payment. Add an **advanced
send** mode/dialog for constructing more complex transactions as needed:
multiple outputs, explicit input selection (coin control over the spendable set
from `MempoolUtxos`), transaction metadata, native-asset sends (needs
asset-aware UTxO — the same prerequisite as $adahandle and the `bean-index` asset
index), and explicit fee/TTL control. Keep the simple Send as the default; the
advanced dialog is opt-in for power users. Reuse `TransactionBuilder` /
`CoinSelector` where possible; the multi-output / asset paths need new builder
support.
