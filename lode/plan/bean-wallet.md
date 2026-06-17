---
type: Plan
title: "bean-wallet — Implementation Plan"
---

# bean-wallet — Implementation Plan

- **Date:** 2026-06-09
- **Research:** `lode/research/wallet/bean-wallet.md`
- **Architecture:** Java 25/26 + JavaFX 26, UDF, N2C Unix socket, zero external crypto deps

---

## Prerequisites (P0)

### P0.1 — Gradle module scaffolding

- Add `include("bean-wallet")` to `settings.gradle.kts`
- Create `bean-wallet/build.gradle.kts` with `cardano-bean.java-conventions` + `application` plugins
- Dependencies: `implementation` on `:cbor`, `:crypto`, `:network-protocols`, `:ledger-conway`
- Main class: `com.zw3rk.bean.wallet.App`

### P0.2 — flake.nix: add JavaFX SDK

Add `pkgs.openjfx` to the nix devShell `packages` list. Set `JAVAFX_HOME` in `shellHook`.

### P0.3 — Makefile integration

Add `wallet` and `wallet-cli` targets.

### P0.4 — Test vectors

Vendor CIP-0003 (Icarus), CIP-1852, and CIP-0019 test vectors into `bean-wallet/src/test/resources/`.

**Gate P0:** `make wallet-cli` compiles and runs `App.main()` printing usage.

---

## Milestone 1 — HD Wallet Crypto Core

**Goal:** BIP-39 mnemonic → CIP-1852 keys → CIP-0019 addresses. Tested against CIP test vectors.

**Files:**
- `core/Bip39.java` — mnemonic validation, checksum, PBKDF2 seed (~100 loc)
- `core/Bip32Ed25519.java` — Icarus sequential HD derivation (~250 loc)
- `core/HdWallet.java` — CIP-1852 path parser + account/role/index iteration (~100 loc)
- `core/ExtendedKey.java` — record: (byte[] key, byte[] chainCode)
- `core/Bech32.java` — Bech32 encoder/decoder (~80 loc)
- `core/AddressBuilder.java` — CIP-0019 address construction (~200 loc)

**Gate:** All CIP test vectors pass. `make wallet-cli` can generate mnemonics and derive addresses.

---

## Milestone 2 — N2C Unix Socket Client

**Goal:** Connect to bean's N2C socket, handshake, query protocol params + UTxOs.

**Files:**
- `node/BeanConnection.java` — Unix socket → StreamBearer → Mux → handshake (~100 loc)
- `node/LocalStateQueryClient.java` — acquire → query → read → release → done (~80 loc)
- `node/ProtocolParamsReader.java` — decode GetCurrentPParams reply (~50 loc)
- `node/LocalTxMonitorClient.java` — acquire → getSizes/nextTx/hasTx → release → done (~60 loc)

**Gate:** Queries real bean node balance. `make wallet-cli query-balance` shows correct UTxO set.

---

## Milestone 3 — Transaction Building & Signing

**Goal:** Coin selection, CBOR encoding, fee estimation, signing, submission. Self-payment on Preview.

**Files:**
- `core/CoinSelector.java` — largest-first, random-improve (~150 loc)
- `core/TxCborEncoder.java` — Conway tx body + witness set + full tx CBOR (~200 loc)
- `core/TransactionBuilder.java` — build + fee estimation + rebuild (~200 loc)
- `core/Signer.java` — Ed25519 witness signing + assembly (~100 loc)

**Gate:** Self-payment tx lands on Preview. Full flow: build → sign → submit → confirmed.

---

## Milestone 4 — Wallet Engine & Address Discovery

**Goal:** State management, sync engine, address gap detection, live balance tracking.

**Files:**
- `state/WalletState.java` — immutable state record (~60 loc)
- `state/WalletAction.java` — sealed action interface (~30 loc)
- `state/WalletReducer.java` — exhaustive reducer (~80 loc)
- `state/WalletStore.java` — thread-safe state holder (~50 loc)
- `engine/SyncEngine.java` — StructuredTaskScope parallel sync (~120 loc)
- `engine/AddressDiscovery.java` — gap-limit address scanning (~100 loc)

**Gate:** Headless daemon stays in sync with bean node, reports balance changes.

---

## Milestone 5 — JavaFX GUI

**Goal:** Desktop wallet with UDF: dashboard, send, receive, transaction history.

**Files:**
- `ui/App.java` — JavaFX Application entry point (~50 loc)
- `ui/DashboardController.java` — balance, sync status, recent txs (~100 loc)
- `ui/SendController.java` — recipient + amount → review → confirm → submit (~150 loc)
- `ui/ReceiveController.java` — address display + QR code (~80 loc)
- `ui/TransactionHistoryController.java` — scrollable tx table (~100 loc)
- Extend `WalletStore` for JavaFX property binding (modify existing)

**Gate:** Full GUI wallet usable — send, receive, history.

---

## Milestone 6 — Production Readiness

- Stake delegation UI (~1 week)
- Native asset display (~3 days)
- Integration test against Preview (~2 days)
- Makefile polish: `make wallet`, `make wallet-cli`, `make wallet-integration-test` (~1 day)

**Gate:** End-to-end Preview integration. Wallet syncs, sends, delegates.

---

## Effort Summary

| Milestone | Scope | Effort |
|---|---|---|
| P0 | Scaffolding + flake + Makefile + test vectors | 0.5 day |
| M1 | HD crypto (BIP39/32/1852, CIP-0019, Bech32) | ~4 days |
| M2 | N2C Unix socket client | ~3 days |
| M3 | Transaction building + signing + submit | ~5 days |
| M4 | Wallet engine + state + address discovery | ~4 days |
| M5 | JavaFX GUI | ~7 days |
| M6 | Staking, assets, integration, polish | ~5 days |
| **Total** | | **~5 weeks** |
