/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.wallet.core;

/**
 * Which HD key-derivation algorithm an {@link HdWallet} uses. Persisted with a wallet so a wallet
 * created by an older bean build keeps deriving the addresses it always had, instead of silently
 * moving its funds to different (correct-but-new) addresses.
 *
 * <p><b>This is a hard interop break.</b> {@link #CIP1852} and {@link #LEGACY_BESPOKE} derive
 * <em>different</em> addresses from the same mnemonic. Only {@code CIP1852} is interoperable with
 * Daedalus / Yoroi / Eternl / hardware wallets and cardano-addresses.
 */
public enum DerivationScheme {

  /**
   * The correct Cardano scheme (BIP32-Ed25519 / Icarus / CIP-1852) — 64-byte extended keys,
   * little-endian indices, {@code A = [kL]·B} public keys, Icarus master-key generation from
   * entropy. See {@link Bip32Ed25519}. The default for all newly created wallets.
   */
  CIP1852,

  /**
   * The pre-fix bespoke bean scheme (WALLET-2 / D4): a single-HMAC chain over a 32-byte clamped key
   * with big-endian indices and a public key mistakenly derived by re-hashing the scalar as an
   * RFC-8032 seed. <b>Not</b> interoperable with any other wallet. Retained only so wallets already
   * created by bean can still spend their existing funds. See {@link LegacyBespokeDerivation}.
   */
  LEGACY_BESPOKE
}
