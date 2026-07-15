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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CIP-1852 hierarchical deterministic wallet for Cardano.
 *
 * <p>Derivation path: {@code m / 1852' / 1815' / account' / role / index}
 */
public final class HdWallet {

  private final ExtendedKey rootKey;
  private static final HexFormat HEX = HexFormat.of();

  // Lazily populated and thread-safe: account → network → hex(address) → {role, index}.
  // Signing runs on ad-hoc virtual threads spawned from both SendPanel and UtxoGraphView, so two
  // concurrent sends (or a send racing a graph-view spend) can call findPaymentAddressPath at once.
  // The two outer levels are ConcurrentHashMaps and each (account, network) leaf is built exactly
  // once via computeIfAbsent and published as an immutable Map — so no thread ever observes a torn
  // map or races a HashMap resize (was an unsynchronized nested HashMap; deep-review WALLET-10).
  private final Map<Integer, Map<Integer, Map<String, DerivationPath>>> pathCache =
      new ConcurrentHashMap<>();

  public static final long PURPOSE = 1852;
  public static final long COIN_TYPE = 1815;
  public static final int ROLE_EXTERNAL = 0;
  public static final int ROLE_INTERNAL = 1;
  public static final int ROLE_STAKING = 2;

  public static HdWallet fromMnemonic(String mnemonic, String passphrase) {
    byte[] seed = Bip39.toSeed(mnemonic, passphrase);
    return new HdWallet(Bip32Ed25519.fromSeed(seed));
  }

  public static HdWallet fromMnemonic(String mnemonic) {
    return fromMnemonic(mnemonic, "");
  }

  public static HdWallet fromSeed(byte[] seed) {
    return new HdWallet(Bip32Ed25519.fromSeed(seed));
  }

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

  public ExtendedKey derivePaymentKey(int account, int role, int index) {
    return derive(rootKey, account, role, index);
  }

  public ExtendedKey deriveStakingKey(int account) {
    return derive(rootKey, account, ROLE_STAKING, 0);
  }

  public byte[] paymentPublicKey(int account, int role, int index) {
    return Ed25519.derivePublicKey(derivePaymentKey(account, role, index).key());
  }

  public byte[] stakingPublicKey(int account) {
    return Ed25519.derivePublicKey(deriveStakingKey(account).key());
  }

  public byte[] paymentKeyHash(int account, int role, int index) {
    return Blake2b.hash224(paymentPublicKey(account, role, index));
  }

  public byte[] stakingKeyHash(int account) {
    return Blake2b.hash224(stakingPublicKey(account));
  }

  public byte[] paymentSigningKey(int account, int role, int index) {
    return derivePaymentKey(account, role, index).key();
  }

  public byte[] stakingSigningKey(int account) {
    return deriveStakingKey(account).key();
  }

  /**
   * A BIP-44 derivation path component pair: the chain {@code role} (external/internal) + index.
   */
  public record DerivationPath(int role, int index) {}

  /**
   * Find the derivation path (role, index) for the given raw address bytes, or {@link
   * Optional#empty()} if the address is not one of this wallet's first {@code scanLimit} addresses.
   * Uses a lazily-built O(1) cache keyed by hex-encoded address bytes.
   */
  public Optional<DerivationPath> findPaymentAddressPath(
      byte[] addressBytes, int account, int network, int scanLimit) {
    String key = HEX.formatHex(addressBytes);
    return Optional.ofNullable(ensureCache(account, network, scanLimit).get(key));
  }

  private Map<String, DerivationPath> ensureCache(int account, int network, int scanLimit) {
    Map<Integer, Map<String, DerivationPath>> netCache =
        pathCache.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
    // computeIfAbsent runs buildCache at most once per (account, network) and safely publishes the
    // fully-built immutable leaf to every reader — no torn map, first scanLimit wins (as before).
    return netCache.computeIfAbsent(network, k -> buildCache(account, k, scanLimit));
  }

  /**
   * Scan the wallet's first {@code scanLimit} enterprise addresses on both external and internal
   * roles into an immutable hex(address) → {role, index} map. Pure (touches no shared state), so it
   * is safe to run inside a {@link ConcurrentHashMap#computeIfAbsent} mapping function.
   */
  private Map<String, DerivationPath> buildCache(int account, int network, int scanLimit) {
    Map<String, DerivationPath> cache = new HashMap<>();
    for (int role : new int[] {ROLE_EXTERNAL, ROLE_INTERNAL}) {
      for (int i = 0; i < scanLimit; i++) {
        byte[] pkHash = paymentKeyHash(account, role, i);
        String addr = AddressBuilder.buildEnterpriseAddress(pkHash, network);
        Bech32.Bech32Data decoded = Bech32.decode(addr);
        if (decoded != null) {
          cache.put(HEX.formatHex(decoded.data()), new DerivationPath(role, i));
        }
      }
    }
    return Map.copyOf(cache);
  }

  private static ExtendedKey derive(ExtendedKey root, int account, int role, int index) {
    ExtendedKey purpose = Bip32Ed25519.deriveHardened(root, PURPOSE);
    ExtendedKey coinType = Bip32Ed25519.deriveHardened(purpose, COIN_TYPE);
    ExtendedKey accountKey = Bip32Ed25519.deriveHardened(coinType, account);
    ExtendedKey roleKey = Bip32Ed25519.deriveNonHardened(accountKey, role);
    return Bip32Ed25519.deriveNonHardened(roleKey, index);
  }

  /**
   * A redacted, stable, non-secret wallet id — never the private key (D1 / KEY-01). We derive the
   * root <em>public</em> key from the root private scalar and render a short Blake2b-224 hash of it,
   * so a stray {@code log.debug(wallet)} (directly, or via a record that embeds this wallet — {@code
   * WalletState.WalletInfo}, {@code WalletAction.AddWallet}) cannot leak the seed. The id is
   * deterministic per key (logs stay correlatable) yet reveals nothing usable.
   */
  @Override
  public String toString() {
    byte[] rootPublicKey = Ed25519.derivePublicKey(rootKey.key());
    byte[] id = Blake2b.hash224(rootPublicKey);
    // First 8 bytes (16 hex chars) of the public-key hash: enough to disambiguate wallets in logs.
    return "HdWallet[pkh=" + HEX.formatHex(id, 0, 8) + "]";
  }
}
