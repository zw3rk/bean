---
type: Research
title: "Native bean-wallet — Java HD wallet for cardano-bean"
---

# Native bean-wallet — Java HD wallet for cardano-bean

- **Status:** research (not yet an ADR)
- **Date:** 2026-06-09

---

## Overview

A Java-native Cardano HD wallet application (`bean-wallet`) that connects to a
cardano-bean node via its N2C Unix socket, providing full wallet functionality:
key management, address generation, UTxO discovery, transaction construction,
signing, submission, and stake delegation. Built on the
[Internal Engineering Proposal](#javafx-ui-with-unidirectional-data-flow) architecture: Java 25/26 + JavaFX 26 with
Unidirectional Data Flow.

This document catalogues:
1. The relevant CIPs and standards a wallet must implement
2. How bean-wallet connects to the bean node
3. What cryptographic and protocol primitives are needed
4. The existing Java Cardano ecosystem (what can be reused)

---

## CIPs relevant to a Cardano wallet

The CIPs fall into tiers by criticality. **Must** means every wallet needs them;
**should** means competitive wallets have them; **could** means advanced/niche.

### Tier 1: Must implement (core wallet functionality)

| CIP | Title | What it covers | Bean status |
|---|---|---|---|
| [CIP-0003] | Wallet Key Generation | BIP-39 mnemonics, Icarus/Ledger master key derivation, BIP32-Ed25519 | Bean has Ed25519 (BC) and Blake2b, but not BIP32-Ed25519 or BIP39 |
| [CIP-0011] | Staking key chain for HD wallets | Derivation role 2 (`m/1852'/1815'/0'/2/0`) for staking keys | New |
| [CIP-0014] | User-Facing Asset Fingerprint | Human-readable fingerprint for native assets (e.g. `asset1...`) | New |
| [CIP-0019] | Cardano Addresses | Shelley address binary format (header byte + payment + delegation) | Bean has `Addresses.java` but only for payment credential extraction from MemPack TxOuts |
| [CIP-1852] | HD Wallets for Cardano | Derivation path `m/1852'/1815'/account'/role/index`, sequential addressing | New — the core HD tree |

**CIP-1852 derivation path:**
```
m / 1852' / 1815' / account' / role / index

role 0 = external (receive) addresses
role 1 = internal (change) addresses
role 2 = staking key (CIP-0011)
role 3 = DRep key (CIP-0105, Conway governance)
```

**CIP-0003 key generation flow:**
```
mnemonic (12/15/24 words)
  → BIP-39 → entropy (16/20/32 bytes)
  → BIP32-Ed25519 (Icarus sequential) → root extended private key (XPrv)
  → CIP-1852 derivation → child keys for each role/index
  → Ed25519 public key → blake2b-224 → payment/stake key hash
  → CIP-0019 address encoding → bech32 address
```

### Tier 2: Should implement (standard wallet features)

| CIP | Title | What it covers |
|---|---|---|
| [CIP-0005] | Common Bech32 Prefixes | `addr`, `addr_test`, `stake`, `stake_test` prefixes |
| [CIP-0008] | Message Signing | COSE Sign1 signature format (`signData` in CIP-30) |
| [CIP-0016] | Cryptographic Key Serialisation Formats | CBOR key formats for import/export |
| [CIP-0020] | Transaction Message Metadata | `674` metadata label for human-readable messages |
| [CIP-0025] | Media Token Metadata | NFT metadata standard (name, image, description, etc.) |
| [CIP-0030] | dApp-Wallet Web Bridge | JavaScript API for web dApps (if supporting browser extension) |
| [CIP-0040] | Collateral Output | Collateral return outputs for Plutus scripts (Conway) |
| [CIP-0068] | Datum Metadata | NFT datum metadata standard (222, 333, 444 labels) |

### Tier 3: Could implement (advanced / Conway governance)

| CIP | Title | What it covers |
|---|---|---|
| [CIP-0013] | Cardano URI Scheme | `web+cardano:` URI for deep linking |
| [CIP-0015] | Catalyst Registration | Governance voting registration |
| [CIP-0036] | Catalyst Registration (Updated) | Updated Catalyst registration format |
| [CIP-0095] | Conway Web-Wallet Bridge | CIP-30 extensions for Conway era (DRep, governance) |
| [CIP-0105] | Conway Key Chains | DRep key (role 3), CC Cold (4), CC Hot (5) |
| [CIP-0129] | Governance Identifiers | Gov action IDs, DRep IDs, CC member IDs |
| [CIP-1854] | Multi-signature HD Wallets | Shared wallets with multiple signers |

---

## Connection architecture: bean-wallet ↔ bean node

bean already serves the full **Node-to-Client (N2C)** protocol suite over a Unix
domain socket at `db/<network>/node.socket`. The wallet can connect directly
without any external infrastructure.

### Bean's N2C capabilities (already live, cross-checked)

| Protocol | Mux ID | What it provides the wallet |
|---|---|---|
| **N2C Handshake** | 0 | Version negotiation, network magic validation |
| **LocalChainSync** (5) | 5 | Stream followed blocks (for wallet to know chain tip) |
| **LocalTxSubmission** (6) | 6 | Submit signed transactions to the mempool → network |
| **LocalStateQuery** (7) | 7 | Query tip, protocol parameters, UTxO (by txin and by address) |
| **LocalTxMonitor** (9) | 9 | Query mempool status (pending tx tracking) |

### Wallet → Bean interaction model

```
┌──────────────┐  Unix socket    ┌──────────────┐
│  bean-wallet │ ═══════════════ │  bean node   │
│  (JavaFX)    │  N2C protocol   │  (follows    │
│              │                 │   chain,     │
│  UDF engine  │                 │   serves     │
│  HD wallet   │                 │   N2C)       │
└──────────────┘                 └──────┬───────┘
                                        │
                                   N2N (Ouroboros)
                                        │
                                   ┌────▼───────┐
                                   │  Cardano   │
                                   │  Network   │
                                   └────────────┘
```

**Wallet boot sequence:**
1. User provides mnemonic or creates new wallet (BIP-39 → CIP-1852)
2. Wallet connects to bean's Unix socket via N2C handshake
3. Wallet queries protocol parameters (`LocalStateQuery.GetCurrentPParams`)
4. Wallet derives addresses from HD tree (`m/1852'/1815'/0'/0/*`)
5. Wallet queries UTxOs for those addresses (`LocalStateQuery.GetUTxOByAddress`)
6. Wallet computes balance, displays to user
7. Wallet subscribes to tip updates (`LocalChainSync`) for live balance tracking

**Transaction submission flow:**
1. User enters recipient address + amount
2. Wallet performs coin selection (from known UTxOs)
3. Wallet constructs CBOR transaction body (inputs, outputs, fee, ttl, etc.)
4. Wallet computes transaction hash (txid = Blake2b-256 of tx body)
5. Wallet signs with payment keys (Ed25519 over txid)
6. Wallet assembles full transaction (body + witness set + metadata)
7. Wallet submits via `LocalTxSubmission.SubmitTx`
8. Wallet tracks confirmation via `LocalTxMonitor` or tip polling

---

## What bean already provides (reuse, no new work)

| Component | Bean module | Wallet can use? |
|---|---|---|
| CBOR codec (read + write) | `cbor` | Yes — transaction CBOR, address CBOR, everything |
| Ed25519 sign/verify | BouncyCastle (via `crypto-bc`) | Yes — same library, transaction signing |
| Blake2b-256 / Blake2b-224 | BouncyCastle (via `crypto-bc`) | Yes — txid computation, key hashing, address hashing |
| Conway address decoding | `ledger-conway/Addresses.java` | Partially — only payment credential extraction from MemPack format. Need full CIP-0019 address encoding. |
| N2C client (handshake, query, submit, sync, monitor) | `network-protocols` | Yes — all N2C client code exists. The wallet is just another N2C client on the same socket. |
| Transaction CBOR format | `ledger-conway/Transaction.java`, `ConwayTx.java` | Yes — tx body layout, input/output format, witness set |
| Protocol parameters | `ledger-conway/ProtocolParams.java` | Yes — minFeeA/B, maxTxSize, etc. — all queryable via N2C |
| UTxO query by address | `SnapshotUtxo` (on the node side) | Wallet queries via N2C; bean already serves `GetUTxOByAddress` |

---

## What must be built new (hard)

### 1. BIP-32/Ed25519 HD key derivation

**This is the single hardest piece.** Standard BIP-32 uses secp256k1 with
HMAC-SHA512 for child key derivation. Cardano uses **BIP32-Ed25519** (Icarus
sequential scheme, CIP-0003) which differs significantly from standard BIP-32.

The algorithm is well-specified in the
[BIP32-Ed25519 spec](https://input-output-hk.github.io/adrestia/static/Ed25519_BIP.pdf)
and the CIP-0003 + CIP-1852 documents with test vectors. It requires:

- **HMAC-SHA512** — for chain code mixing and child key derivation. JDK built-in
  (`javax.crypto.Mac`). No external dependency.
- **Ed25519** — for public key derivation and signing. BouncyCastle (already in
  bean's `crypto-bc`). No new dependency.
- **PBKDF2-HMAC-SHA512** — for BIP-39 seed derivation. JDK built-in
  (`javax.crypto.SecretKeyFactory`). No new dependency.
- **SHA-256** — for BIP-39 checksum. JDK built-in. No new dependency.

The master key generation flow:

```
mnemonic (12/15/24 words)
  → BIP-39 → entropy → PBKDF2-HMAC-SHA512(mnemonic, "mnemonic" + passphrase) → 64-byte seed
  → left 32 bytes → Ed25519 scalar (clamped per BIP32-Ed25519)  \
     right 32 bytes → chain code                                  } → root XPrv
  → CIP-1852 derivation (hardened for purpose/coin_type/account,
     non-hardened for role/index)
  → child XPrv → Ed25519 public key → Blake2b-224 → payment/stake key hash
```

The Icarus sequential scheme is the recommended style (CIP-0003). The algorithm
is ~400-500 lines of Java:

- `Bip39.scala` → `Bip39.java`: mnemonic validation, checksum, PBKDF2 seed (~100 lines)
- `Bip32Ed25519.scala` → `Bip32Ed25519.java`: master key, child derivation (~250 lines)
- `HdWallet.java`: CIP-1852 path parsing + account/role/index iteration (~100 lines)

Reference implementations for test vector cross-validation:
- [ed25519-bip32](https://docs.rs/ed25519-bip32/) (Rust crate, reference)
- [cardano-addresses](https://github.com/IntersectMBO/cardano-addresses) (Haskell, authorative)
- CIP-0003 test vectors in the CIP repository

### 2. CIP-0019 address encoding/decoding

Bean's `Addresses.java` decodes addresses from MemPack TxOuts — it extracts the
payment credential from the compact address format. A wallet needs the inverse:
**construct** addresses from public key hashes.

A full address encoder must handle:
- 8 Shelley address types (0-7) — payment part × delegation part combinations
- 2 stake address types (14, 15)
- Bech32 encoding with correct prefixes (`addr`, `addr_test`, `stake`, `stake_test`)
- Network tag (0x0 for testnet, 0x1 for mainnet) in the header byte

All crypto primitives are already in bean: Ed25519 public keys come from the HD
tree, Blake2b-224 hashing for key hashes is BouncyCastle, and Bech32 is pure
encoding logic (~80 lines). The CIP-0019 test vectors (22 test addresses) provide
a complete validation suite. ~200 lines of Java total.

### 3. Transaction construction

The wallet must build Conway-era Cardano transactions. This requires:

- **Coin selection** — choose UTxOs to cover the output amount + fee. Standard
  algorithms: largest-first, random-improve. This is the most algorithmically
  interesting piece of the wallet.
- **Fee calculation** — `fee = txSize * minFeeA + minFeeB`. Requires knowing the
  exact CBOR serialized size of the transaction before signing. Chicken-and-egg:
  need the fee to build the tx, need the tx to know the size. Standard approach:
  build with placeholder fee, serialize, compute min fee, rebuild.
- **Change output** — send leftover ADA back to an internal address
- **Collateral inputs** (for Plutus scripts — deferred to M5+)
- **Validity interval** — `invalid_before` and `invalid_hereafter` (ttl)
- **Auxiliary data** — metadata (CIP-20), native scripts
- **CBOR serialization** — the full Conway transaction CDDL

Bean already has `ConwayTx.java` and `Transaction.java` that model the
transaction structure and CBOR format. These can be extended for construction
(in addition to the existing parsing).

### 4. Address discovery (gap detection)

HD wallets must discover which addresses have been used on-chain. Standard
approach:

1. Start from index 0 on the external chain (`m/1852'/1815'/0'/0/0`)
2. Query UTxO by address for each index
3. Stop when a "gap limit" of consecutive unused addresses is reached (typically 20)
4. Repeat for internal chain (`m/1852'/1815'/0'/1/0`), using a smaller gap limit (e.g., 5)

Bean's `LocalStateQuery.GetUTxOByAddress` supports batched address queries,
making this efficient.

### 5. Stake delegation

Building a stake delegation certificate and including it in a transaction:
- Certificate type: `StakeDelegation` (index 0 in the delegation cert sum type)
- Requires staking key witness
- Requires deposit payment (key deposit from protocol params)
- The registration certificate (`StakeRegistration`) must come first if the key
  isn't registered yet

---

## What must be built new (UI layer)

Based on the Internal Engineering Proposal:

### JavaFX UI with Unidirectional Data Flow

| Component | Purpose |
|---|---|
| `WalletState` (record) | Immutable state: balance, UTxOs, tx history, sync status, addresses |
| `WalletAction` (sealed interface) | Finite set of state transitions |
| `WalletReducer` | Exhaustive pattern-match switch on actions → new state |
| `WalletStore` | Thread-safe state holder + dispatch, bridges to FX thread |
| `BlockchainSyncEngine` | Structured concurrency (StructuredTaskScope) for parallel N2C queries |
| `MainWalletController` | FX controller: binds state properties to UI components |
| `WalletViews` (FXML or programmatic) | Balance display, UTxO list, send/receive forms, tx history |

### Key views

- **Dashboard** — balance, stake info, recent transactions
- **Send** — recipient address, amount, fee preview, confirm
- **Receive** — QR code + address copy
- **Transactions** — scrollable history list
- **Settings** — network (mainnet/testnet), node socket path, mnemonic backup
- **Staking** — delegate to pool, view rewards

---

## Dependency philosophy

bean-wallet follows the same Rule 10 philosophy as bean itself: **no external
Java libraries for cryptography or protocol logic.** All crypto primitives come
from two allowed sources: JDK built-in providers, and BouncyCastle (already a
bean dependency for Ed25519 and Blake2b). What this means:

- **No `cardano-client-lib`** (bloxbean) — despite being the most complete Java
  Cardano ecosystem, it's an external library with its own crypto, CBOR, address,
  and transaction implementations. Using it would mean two parallel stacks for
  the same things.
- **No new Maven dependencies** beyond JavaFX (UI) and what bean already provides.
- **FFM for crypto only where no Java implementation exists** — same rule as bean.
  For the wallet, this means zero FFM: every crypto primitive needed is already
  available in the JDK or BouncyCastle.

### Crypto dependency audit for wallet features

| Primitive | Used for | Available via |
|---|---|---|
| Ed25519 key generation | HD child key derivation | BouncyCastle (already in bean) |
| Ed25519 sign/verify | Transaction signing | BouncyCastle (already in bean) |
| Blake2b-256 | Txid computation | BouncyCastle (already in bean) |
| Blake2b-224 | Key hash → address credential | BouncyCastle (already in bean) |
| HMAC-SHA512 | BIP32-Ed25519 derivation (chain code mixing) | JDK `javax.crypto.Mac` |
| PBKDF2-HMAC-SHA512 | BIP-39 seed derivation | JDK `javax.crypto.SecretKeyFactory` |
| SHA-256 | BIP-39 checksum | JDK `java.security.MessageDigest` |
| Bech32 encoding | Address serialization | ~80 lines of pure Java |
| CBOR codec | Transaction + address serialization | bean's own `cbor` module |
| N2C protocol | Wallet ↔ bean node communication | bean's own `network-protocols` module |

**Net new crypto dependencies: 0.** Everything is JDK built-in or already in
bean's `crypto-bc` module via BouncyCastle. This is the same zero-dependency
surface that makes bean audit-friendly — the wallet inherits it.

### Existing Java Cardano ecosystem (for reference, not reuse)

The most comprehensive Java Cardano library is **bloxbean's cardano-client-lib**
(0.7.0-beta3, Apache-2.0). It provides HD wallet, address encoding, CIPs 8/20/25/30/67/68,
governance, and backends for Blockfrost/Koios/Ogmios. **It is not used** because:
- Duplicates bean's CBOR, crypto, and transaction models
- Brings its own crypto implementation surface (Rule 10 violation)
- Designed for REST API backends, not direct N2C connection
- Beta quality with API churn risk

For cross-validation during development, its CIP-1852 test vectors and address
encoding test suites are useful references — but the code itself is not a dependency.

---

## Minimum Viable Wallet — module layout

```
bean-wallet/
├── build.gradle.kts
└── src/main/java/com/zw3rk/bean/wallet/
    ├── App.java                          # JavaFX Application entry point
    ├── core/
    │   ├── HdWallet.java                 # BIP-39 → CIP-1852 key derivation
    │   ├── AddressBuilder.java           # CIP-0019 address construction
    │   ├── CoinSelector.java             # UTxO selection algorithms
    │   ├── TransactionBuilder.java       # Conway tx construction + fee estimation
    │   ├── Signer.java                   # Ed25519 tx signing
    │   └── AddressDiscovery.java         # Gap-limit-based address scanning
    ├── node/
    │   ├── BeanN2cClient.java            # N2C protocol client (handshake + query + submit)
    │   ├── ChainReader.java             # Tip tracking via LocalChainSync
    │   └── UtxoReader.java              # UTxO queries via LocalStateQuery
    ├── state/
    │   ├── WalletState.java             # Immutable state record
    │   ├── WalletAction.java            # Sealed action interface
    │   ├── WalletReducer.java           # Exhaustive reducer
    │   └── WalletStore.java             # Thread-safe state + FX thread dispatch
    ├── engine/
    │   └── SyncEngine.java              # Structured concurrency sync loop
    └── ui/
        ├── DashboardController.java     # Main wallet view
        ├── SendController.java          # Send transaction form
        ├── ReceiveController.java       # Receive / QR code view
        └── TransactionHistoryController.java
```

---

## Phased implementation plan

### Phase 1: Wallet core (no UI) — ~2 weeks

1. **HD key derivation** — BIP-39 mnemonic → CIP-1852 keys. Built on bean's existing Ed25519 + Blake2b (BouncyCastle) + JDK HMAC-SHA512/PBKDF2. ~500 lines of protocol logic, tested against CIP-1852 / CIP-0003 test vectors.
2. **Address construction** — CIP-0019 types 0, 6 (base + enterprise), type 14 (stake)
3. **N2C client** — handshake, UTxO query by address, tx submission
4. **Transaction construction** — coin selection, fee estimation, CBOR assembly, signing
5. **CLI test harness** — `bean-wallet --mnemonic "..." --balance`, `--send ADDR AMOUNT`

### Phase 2: JavaFX UI — ~3 weeks

1. **UDF engine** — `WalletState`, `WalletAction`, `WalletReducer`, `WalletStore`
2. **Sync engine** — `StructuredTaskScope` for parallel N2C queries
3. **Dashboard view** — balance, recent transactions
4. **Send flow** — recipient input → coin selection → fee preview → confirm → submit
5. **Receive flow** — address display + QR code
6. **Transaction history** — scrollable list of past transactions

### Phase 3: Advanced features — ~2 weeks

1. **Stake delegation** — pool selection, delegation cert, registration
2. **Multi-account** — HD account switching (`m/1852'/1815'/0'` vs `/1'`)
3. **Native assets** — display token balances alongside ADA
4. **Address book** — saved recipient addresses
5. **Pooltool.io** — tip notification for stake pools (reuse the notifier from the node)

### Phase 4: Production hardening — ongoing

1. **GraalVM native image** — AOT compilation for fast startup, small footprint
2. **Hardware wallet support** — Ledger/Trezor via HID/USB (CIP-0021)
3. **CIP-0030 bridge** — if supporting web dApps
4. **Conway governance** — DRep delegation, governance actions (CIP-0095, CIP-0105)

---

## Effort summary

| Phase | Scope | Effort |
|---|---|---|
| Phase 1 | Core wallet (HD, addresses, tx, N2C) | 2 weeks |
| Phase 2 | JavaFX UI + sync engine | 3 weeks |
| Phase 3 | Staking, multi-account, assets | 2 weeks |
| Phase 4 | Native image, hardware wallets, governance | ongoing |
| **Total MVP (Phases 1+2)** | | **~5 weeks** |
| **Full wallet (Phases 1-3)** | | **~7 weeks** |

---

## References

- [CIP-0003]: https://cips.cardano.org/cip/CIP-0003 — Wallet Key Generation
- [CIP-0005]: https://cips.cardano.org/cip/CIP-0005 — Bech32 Prefixes
- [CIP-0008]: https://cips.cardano.org/cip/CIP-0008 — Message Signing
- [CIP-0011]: https://cips.cardano.org/cip/CIP-0011 — Staking Key Chain
- [CIP-0019]: https://cips.cardano.org/cip/CIP-0019 — Cardano Addresses
- [CIP-0030]: https://cips.cardano.org/cip/CIP-0030 — dApp-Wallet Bridge
- [CIP-1852]: https://cips.cardano.org/cip/CIP-1852 — HD Wallets
- [BIP32-Ed25519 spec](https://input-output-hk.github.io/adrestia/static/Ed25519_BIP.pdf)
- [BIP-39]: https://github.com/bitcoin/bips/blob/master/bip-0039.mediawiki
- cardano-client-lib: https://github.com/bloxbean/cardano-client-lib (Apache-2.0)
- ed25519-bip32 (Rust): https://docs.rs/ed25519-bip32/
- Bean N2C server: `node-app/.../localclient/NodeToClientServer.java`
- Bean N2C client: `node-app/.../localclient/NodeToClientClient.java`
- Bean snapshot research: `lode/research/ledger/snapshot-format.md`
- Bean pooltool research: `lode/research/pooltool/tip-notification.md`
