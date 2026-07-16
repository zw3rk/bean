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
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CIP-1852 hierarchical deterministic wallet for Cardano.
 *
 * <p>Derivation path: {@code m / 1852' / 1815' / account' / role / index}. New wallets use the real
 * {@link DerivationScheme#CIP1852} (BIP32-Ed25519 / Icarus) scheme, so their addresses match
 * Daedalus / Yoroi / Eternl / hardware wallets and cardano-addresses. A wallet created by an older
 * bean build is reconstructed under {@link DerivationScheme#LEGACY_BESPOKE} (see
 * {@link LegacyBespokeDerivation}) so its existing funds are not orphaned; the two schemes derive
 * <em>different</em> addresses from the same mnemonic.
 */
public final class HdWallet {

  private static final Logger LOG = System.getLogger(HdWallet.class.getName());

  private final ExtendedKey rootKey;
  private final DerivationScheme scheme;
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

  /** Restore a wallet from a mnemonic + passphrase using the correct CIP-1852 scheme. */
  public static HdWallet fromMnemonic(String mnemonic, String passphrase) {
    return fromMnemonic(mnemonic, passphrase, DerivationScheme.CIP1852);
  }

  /** Restore a wallet from a mnemonic (empty passphrase) using the correct CIP-1852 scheme. */
  public static HdWallet fromMnemonic(String mnemonic) {
    return fromMnemonic(mnemonic, "", DerivationScheme.CIP1852);
  }

  /**
   * Restore a wallet under an explicit derivation scheme. Use {@link DerivationScheme#LEGACY_BESPOKE}
   * only to recover a wallet that an older bean build created; new wallets must use
   * {@link DerivationScheme#CIP1852}.
   */
  public static HdWallet fromMnemonic(String mnemonic, String passphrase, DerivationScheme scheme) {
    ExtendedKey root =
        switch (scheme) {
          // Icarus master is built from the BIP-39 ENTROPY, not the mnemonic-string seed.
          case CIP1852 -> Bip32Ed25519.fromEntropy(Bip39.mnemonicToEntropy(mnemonic), passphrase);
          case LEGACY_BESPOKE -> LegacyBespokeDerivation.fromSeed(Bip39.toSeed(mnemonic, passphrase));
        };
    return new HdWallet(root, scheme);
  }

  /**
   * Import a raw 32-byte Ed25519 private key. Kept on {@link DerivationScheme#LEGACY_BESPOKE} so a
   * key already imported into an older bean build keeps its addresses (no orphaning); raw-key import
   * was never CIP-1852 anyway.
   */
  public static HdWallet fromPrivateKey(byte[] privateKey) {
    if (privateKey.length != 32) {
      throw new IllegalArgumentException("private key must be 32 bytes");
    }
    return new HdWallet(
        LegacyBespokeDerivation.fromRawKey(privateKey), DerivationScheme.LEGACY_BESPOKE);
  }

  private HdWallet(ExtendedKey rootKey, DerivationScheme scheme) {
    this.rootKey = rootKey;
    this.scheme = scheme;
    if (scheme == DerivationScheme.LEGACY_BESPOKE) {
      LOG.log(
          Level.WARNING,
          "Loaded a wallet using the LEGACY_BESPOKE HD derivation. Its addresses are NOT compatible"
              + " with standard Cardano wallets (Daedalus/Yoroi/Eternl/hardware). Move funds to a"
              + " freshly created CIP-1852 wallet when convenient.");
    }
  }

  /** The derivation scheme this wallet uses (persist this to reconstruct the wallet correctly). */
  public DerivationScheme scheme() {
    return scheme;
  }

  public ExtendedKey derivePaymentKey(int account, int role, int index) {
    return derive(account, role, index);
  }

  public ExtendedKey deriveStakingKey(int account) {
    return derive(account, ROLE_STAKING, 0);
  }

  public byte[] paymentPublicKey(int account, int role, int index) {
    return publicKey(derivePaymentKey(account, role, index));
  }

  public byte[] stakingPublicKey(int account) {
    return publicKey(deriveStakingKey(account));
  }

  public byte[] paymentKeyHash(int account, int role, int index) {
    return Blake2b.hash224(paymentPublicKey(account, role, index));
  }

  public byte[] stakingKeyHash(int account) {
    return Blake2b.hash224(stakingPublicKey(account));
  }

  /** Sign {@code message} with the payment key at {@code account/role/index}. */
  public byte[] signPayment(int account, int role, int index, byte[] message) {
    return sign(derivePaymentKey(account, role, index), message);
  }

  /** Sign {@code message} with the staking key of {@code account}. */
  public byte[] signStaking(int account, byte[] message) {
    return sign(deriveStakingKey(account), message);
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

  /** Derive {@code m / 1852' / 1815' / account' / role / index} under the wallet's scheme. */
  private ExtendedKey derive(int account, int role, int index) {
    return switch (scheme) {
      case CIP1852 -> {
        ExtendedKey k = Bip32Ed25519.deriveHardened(rootKey, PURPOSE);
        k = Bip32Ed25519.deriveHardened(k, COIN_TYPE);
        k = Bip32Ed25519.deriveHardened(k, account);
        k = Bip32Ed25519.deriveNonHardened(k, role);
        yield Bip32Ed25519.deriveNonHardened(k, index);
      }
      case LEGACY_BESPOKE -> {
        ExtendedKey k = LegacyBespokeDerivation.deriveHardened(rootKey, PURPOSE);
        k = LegacyBespokeDerivation.deriveHardened(k, COIN_TYPE);
        k = LegacyBespokeDerivation.deriveHardened(k, account);
        k = LegacyBespokeDerivation.deriveNonHardened(k, role);
        yield LegacyBespokeDerivation.deriveNonHardened(k, index);
      }
    };
  }

  private byte[] publicKey(ExtendedKey key) {
    return scheme == DerivationScheme.CIP1852
        ? Bip32Ed25519.derivePublicKey(key)
        : LegacyBespokeDerivation.derivePublicKey(key);
  }

  private byte[] sign(ExtendedKey key, byte[] message) {
    return scheme == DerivationScheme.CIP1852
        ? Bip32Ed25519.sign(key, message)
        : LegacyBespokeDerivation.sign(key, message);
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
    // A = [kL]·B via the CIP-1852 scheme (D4/WALLET-2 made ExtendedKey a 64-byte kL‖kR, so the old
    // 32-byte-seed Ed25519.derivePublicKey no longer applies) — a non-secret, stable public key.
    byte[] rootPublicKey = Bip32Ed25519.derivePublicKey(rootKey);
    byte[] id = Blake2b.hash224(rootPublicKey);
    // First 8 bytes (16 hex chars) of the public-key hash: enough to disambiguate wallets in logs.
    return "HdWallet[pkh=" + HEX.formatHex(id, 0, 8) + "]";
  }
}
