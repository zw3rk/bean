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

Greenfield. Current milestone: **M1 — talk & follow** (connect to a Preview
relay, negotiate the handshake, follow the chain tip, fetch blocks). Then
**M2** (validate from a snapshot) and **M3** (block production).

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
