# cardano-bean 🫘

A high-performance **Cardano node in Java 25**, built for a small memory and
on-disk footprint: large state lives off-heap / on-disk (mmap via the Foreign
Function & Memory API), the concurrent Ouroboros mini-protocols run on virtual
threads, and the node bootstraps from a **Conway ledger snapshot** (skipping
Byron and the other legacy eras).

## Quick start

```sh
nix develop          # JDK 25, Gradle 9, jextract, libsodium-vrf
make                 # show the task menu
make build           # compile
make test            # unit + property tests
make run NETWORK=preview
```

Everything runs through the nix dev shell; `make` is the single entrypoint.

## Status

**M1–M4 done** (talk & follow; validate from a Conway snapshot; block production —
M3.5 gate passed; the N2C local-client interface — M4.5 gate passed: a stock
cardano-cli registered a pool through bean's socket). **M5** (Plutus phase-2) is
substantially complete — UPLC conformance 999/999 — and **M6** (Preprod → Mainnet)
is in progress (in-node Mithril bootstrap verify + download, off-heap UTxO, soaks).
See [CLAUDE.md](CLAUDE.md) §Milestones for the current detail. The staged
bean-index Leios readiness plan is tracked in
[`lode/plan/bean-index-leios-ready.md`](lode/plan/bean-index-leios-ready.md);
the current implementation keeps Leios object indexing separate from canonical
`QueryIndex` views.

## Layout

- `CLAUDE.md` — the working agreements (the 16 rules) and key technical facts.
- `lode/` — living documentation: research, decisions (ADRs), runbooks.
- Gradle modules — `cbor`, `network-mux`, `network-protocols`, … (added per milestone).

## Crypto

We never implement cryptography ourselves. Hashing/signing come from
BouncyCastle; the Praos VRF comes from the IOG libsodium fork via the FFM API.
See `lode/research/crypto/`.

## License

Apache-2.0. Copyright zw3rk pte. ltd.; Moritz Angermann
&lt;moritz@zw3rk.com&gt;.
