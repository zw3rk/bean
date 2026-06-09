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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.HexFormat;

/**
 * CIP-1852 hierarchical deterministic wallet for Cardano.
 *
 * <p>Derivation path: {@code m / 1852' / 1815' / account' / role / index}
 *
 * <pre>
 *   role 0 = external (receive)
 *   role 1 = internal (change)
 *   role 2 = staking key (CIP-0011)
 * </pre>
 *
 * Uses the Icarus sequential BIP32-Ed25519 derivation scheme (CIP-0003).
 */
public final class HdWallet {

  private final ExtendedKey rootKey;
  private final HexFormat hex = HexFormat.of();

  public static final long PURPOSE = 1852;
  public static final long COIN_TYPE = 1815;

  /** Role values per CIP-1852. */
  public static final int ROLE_EXTERNAL = 0;
  public static final int ROLE_INTERNAL = 1;
  public static final int ROLE_STAKING = 2;

  /**
   * Create a wallet from a BIP-39 mnemonic and optional passphrase.
   */
  public static HdWallet fromMnemonic(String mnemonic, String passphrase) {
    byte[] seed = Bip39.toSeed(mnemonic, passphrase);
    return new HdWallet(Bip32Ed25519.fromSeed(seed));
  }

  public static HdWallet fromMnemonic(String mnemonic) {
    return fromMnemonic(mnemonic, "");
  }

  /** Create a wallet from a 64-byte seed. */
  public static HdWallet fromSeed(byte[] seed) {
    return new HdWallet(Bip32Ed25519.fromSeed(seed));
  }

  /**
   * Create a wallet from a raw Ed25519 private key (32 bytes).
   * Treats the key as the root XPrv with a zero chain code (non-HD).
   * Addresses are derived as m/0, m/1, m/2, ... (sequential, not HD).
   */
  public static HdWallet fromPrivateKey(byte[] privateKey) {
    if (privateKey.length != 32) {
      throw new IllegalArgumentException("private key must be 32 bytes");
    }
    byte[] zeroChain = new byte[32];
    ExtendedKey root = new ExtendedKey(privateKey.clone(), zeroChain);
    return new HdWallet(root);
  }

  private HdWallet(ExtendedKey rootKey) {
    this.rootKey = rootKey;
  }

  /**
   * Derive the payment extended key for a given account, role, and index.
   *
   * <p>Path: m / 1852' / 1815' / account' / role / index
   */
  public ExtendedKey derivePaymentKey(int account, int role, int index) {
    return derive(rootKey, account, role, index);
  }

  /**
   * Derive the staking extended key for a given account.
   *
   * <p>Path: m / 1852' / 1815' / account' / 2 / 0
   */
  public ExtendedKey deriveStakingKey(int account) {
    return derive(rootKey, account, ROLE_STAKING, 0);
  }

  /**
   * Derive the payment Ed25519 public key (32 bytes) for a given account, role, and index.
   */
  public byte[] paymentPublicKey(int account, int role, int index) {
    return Ed25519.derivePublicKey(derivePaymentKey(account, role, index).key());
  }

  /**
   * Derive the staking Ed25519 public key (32 bytes) for a given account.
   */
  public byte[] stakingPublicKey(int account) {
    return Ed25519.derivePublicKey(deriveStakingKey(account).key());
  }

  /**
   * Derive the payment key hash (Blake2b-224 of public key) for a given address.
   */
  public byte[] paymentKeyHash(int account, int role, int index) {
    return Blake2b.hash224(paymentPublicKey(account, role, index));
  }

  /**
   * Derive the staking key hash (Blake2b-224 of public key) for a given account.
   */
  public byte[] stakingKeyHash(int account) {
    return Blake2b.hash224(stakingPublicKey(account));
  }

  /**
   * Derive the private key for signing a given payment address.
   */
  public byte[] paymentSigningKey(int account, int role, int index) {
    return derivePaymentKey(account, role, index).key();
  }

  /**
   * Derive the private key for signing a given stake address.
   */
  public byte[] stakingSigningKey(int account) {
    return deriveStakingKey(account).key();
  }

  /** The root extended private key (from seed). */
  public ExtendedKey rootKey() {
    return rootKey;
  }

  private static ExtendedKey derive(ExtendedKey root, int account, int role, int index) {
    ExtendedKey purpose = Bip32Ed25519.deriveHardened(root, PURPOSE);
    ExtendedKey coinType = Bip32Ed25519.deriveHardened(purpose, COIN_TYPE);
    ExtendedKey accountKey = Bip32Ed25519.deriveHardened(coinType, account);
    ExtendedKey roleKey = Bip32Ed25519.deriveNonHardened(accountKey, role);
    return Bip32Ed25519.deriveNonHardened(roleKey, index);
  }

  @Override
  public String toString() {
    return "HdWallet[root=" + hex.formatHex(rootKey.key()) + "]";
  }
}
