# Node-to-client (N2C)

The protocols local clients (`cardano-cli`, `cardano-db-sync`, wallets) speak to a node
over its **Unix-domain socket** (`CARDANO_NODE_SOCKET_PATH`). Same mux/SDU framing as N2N
([mux-wire-format.md](mux-wire-format.md)) and the same CBOR codec; **different transport
(AF_UNIX, not TCP), handshake version table, and mini-protocol ids**. This is cardano-bean
milestone **M4** ([ADR-0007](../../decisions/0007-node-to-client-interface.md)).

> **Status: research scaffold — not yet wire-verified.** ouroboros-network is *not* in the
> local checkouts (CLAUDE.md §References), so the ids/versions/encodings below are from
> spec + memory and **must be confirmed against a live `node.socket` and the
> ouroboros-network sources** before coding (especially M4.3). Promote items to
> **CONFIRMED** as we capture them, exactly as the N2N digest did (e.g. handshake v14).
> Needs the rule-11 second pass before LocalStateQuery.

## Transport

Unix-domain stream socket. Java: `ServerSocketChannel.open(StandardProtocolFamily.UNIX)`
bound to a `UnixDomainSocketAddress` (JDK ≥16); the accepted channel's streams feed the
existing `Mux`. The 8-byte SDU header framing is **identical** to N2N — only the
mini-protocol ids carried in it differ. So `Mux`/`MuxChannel`/`SduHeader` are reused
unchanged; M4.1 is mostly a new *bearer* + a new handshake.

## N2C mini-protocol numbers  *(OPEN: confirm on the wire)*

`Handshake=0`, **`LocalChainSync=5`, `LocalTxSubmission=6`, `LocalStateQuery=7`,
`LocalTxMonitor=9`** — distinct from N2N's `0/2/3/4/8`. Add these to `MiniProtocolId`
under an N2C grouping (the enum currently lists only the N2N ids).

## Handshake (0)  *(OPEN: confirm version table + versionData)*

Same `propose=[0,{vn=>data}]` / `accept=[1,vn,data]` / `refuse=[2,reason]` structure as
the N2N handshake ([handshake.md](handshake.md)), but:

- **NodeToClient version numbers** — their own table (recent ≈ 16–20; confirm live).
- **versionData = `networkMagic`** only (no diffusionMode); newer versions wrap it with a
  `query::bool` flag → `[networkMagic, query]`. Magic: Preview=2, Preprod=1,
  Mainnet=764824073.

## LocalTxSubmission (6) — the M4.2 target

Submit one tx, get accept/reject. Message sketch *(confirm encodings)*:

- `[0, tx]` **SubmitTx** — `tx` is the era-tagged transaction (the same era envelope we
  already produce/consume on the N2N side; confirm the exact wrapper).
- `[1]` **AcceptTx**
- `[2, rejectReason]` **RejectTx** — the era-tagged `ApplyTxErr` (the ledger's phase-1
  rejection; we already compute these in `LedgerValidator`).
- `[3]` **Done**

Agency: the client (`cardano-cli`) holds agency at *Idle* → SubmitTx → server replies
Accept/Reject → *Idle*. Maps to **`cardano-cli transaction submit`**. Server side =
validate against the current ledger state → admit to the mempool → return Accept, or
return the `ApplyTxErr` as Reject.

## LocalStateQuery (7) — the M4.3 long pole

Acquire a ledger state at a point, run queries, release. Message sketch:

- `[0, point]` Acquire (or acquire-volatile-tip) → `[1]` Acquired / `[2, failure]` Failure
- `[3, query]` Query → `[4, result]` Result
- `[5]` Release · `[7]` Done

Queries are **HardFork-wrapped block queries**, each with its own CBOR; `cardano-cli`
fires a **version-sensitive sequence**. The subset our runbook needs:

| `cardano-cli` | query (≈) |
|---|---|
| `query tip` | chain point + `GetSystemStart` (+ a little LocalChainSync) |
| `query protocol-parameters` | `GetCurrentPParams` |
| `query utxo --address` | `GetUTxOByAddress` |
| `transaction build` | era + system-start + pparams + UTxO + stake distribution (a sequence) |
| `query stake-snapshot` / `pool-state` / `protocol-state` | the corresponding pool / Praos queries |

Implement **on demand**, not the whole query GADT.

## LocalChainSync (5) / LocalTxMonitor (9) — M4.4 (optional)

LocalChainSync = chain-sync over full **blocks** (not headers) for db-sync-style clients.
LocalTxMonitor = snapshot + inspect the mempool. Neither is needed for SPO registration.

## `cardano-cli` → N2C mapping (the M4 goal)

`transaction submit` → **LocalTxSubmission (6)**. `transaction build` + `query *` →
**LocalStateQuery (7)** (+ a little LocalChainSync for the tip). So the staged plan:
**M4.2 makes `submit` work** (build the tx via the runbook's `build-raw`/Blockfrost path);
**M4.3 makes `build`/`query` work natively**, fully self-hosting the SPO runbook (Path C).

## Sources / to capture

- ouroboros-network `Ouroboros.Network.NodeToClient` + the `local-*` protocol codecs
  *(web; not in the local checkouts)*.
- Cardano Blueprint network section — [../specs/cardano-blueprint.md](../specs/cardano-blueprint.md).
- **Golden vectors from a live socket (rules 3/4/8):** run
  `cardano-cli … --socket-path node.socket` against a stock node and record the exact
  handshake + LocalTxSubmission + LocalStateQuery bytes — the way the N2N handshake /
  chain-sync vectors were captured for M1.
