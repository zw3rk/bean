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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;

/**
 * The Mithril signer's key custody (design phase S4, {@code lode/plan/bean-native-mithril.md}
 * §4–5). Two kinds of key material, with the sensitivity the research established ({@code
 * lode/research/mithril/bean-native-signer.md} §4):
 *
 * <ul>
 *   <li><b>Per-epoch Mithril BLS key</b> — freshly generated each epoch ({@code
 *       BlsSigningKey::generate}: 32 random IKM bytes → {@link Bls12381#blstKeygen}), cached by
 *       epoch so registration and signing within an epoch use the same key. Low-value (it certifies
 *       snapshots, not blocks; capped by stake; rotated every epoch by construction).
 *   <li><b>Forge KES key (reused) + opcert</b> — the <em>only</em> sensitive secret, and bean
 *       already custodies it for block production. Mithril adds one signature per epoch over the
 *       192-byte Mithril vkey. Signing is done on an <b>ephemeral evolved copy</b> ({@link
 *       #kesSign} re-deserializes the period-0 base bytes and evolves that throwaway forward), so
 *       the signer never advances or persists the forge's key state — exactly {@code
 *       KesSignerStandard::sign}'s discipline.
 * </ul>
 *
 * <p>Given the loaded material this class produces the full {@code /register-signer} body ({@link
 * #registerSignerBody}); the single-signature side (which needs the epoch's AVK, not just keys) is
 * {@link MithrilSingleSignature}, fed this custody's {@link #blsSecretKey}/{@link
 * #verificationKey}.
 */
final class MithrilSignerKeyCustody {

  private final byte[] kesBaseKeyBytes; // 608-byte period-0 Sum6Kes serialization (never mutated)
  private final OperationalCert opcert;
  private final byte[] coldVerificationKey; // 32 bytes
  private final String partyId;
  private final LongFunction<byte[]> ikmForEpoch;
  private final Map<Long, byte[]> blsByEpoch = new ConcurrentHashMap<>();
  // Restart-durable backing (null ⇒ in-memory-only, the offline gate's mode). When present, the
  // per-epoch BLS key is loaded from / persisted to disk so a mid-warm-up restart reuses the SAME
  // registered key (research §2, plan §6.4). See MithrilSignerKeyStore.
  private final MithrilSignerKeyStore keyStore;

  MithrilSignerKeyCustody(
      byte[] kesBaseKeyBytes,
      OperationalCert opcert,
      byte[] coldVerificationKey,
      String partyId,
      LongFunction<byte[]> ikmForEpoch) {
    this(kesBaseKeyBytes, opcert, coldVerificationKey, partyId, ikmForEpoch, null);
  }

  MithrilSignerKeyCustody(
      byte[] kesBaseKeyBytes,
      OperationalCert opcert,
      byte[] coldVerificationKey,
      String partyId,
      LongFunction<byte[]> ikmForEpoch,
      MithrilSignerKeyStore keyStore) {
    if (kesBaseKeyBytes.length != Sum6Kes.SIGNING_KEY_SIZE) {
      throw new IllegalArgumentException(
          "KES base key must be " + Sum6Kes.SIGNING_KEY_SIZE + " bytes (period 0)");
    }
    if (coldVerificationKey.length != 32) {
      throw new IllegalArgumentException("cold verification key must be 32 bytes");
    }
    this.kesBaseKeyBytes = kesBaseKeyBytes.clone();
    this.opcert = opcert;
    this.coldVerificationKey = coldVerificationKey.clone();
    this.partyId = partyId;
    this.ikmForEpoch = ikmForEpoch;
    this.keyStore = keyStore;
  }

  /**
   * Production custody: reuse the forge's loaded KES key (serialized to its period-0 bytes) +
   * opcert, with a fresh random 32-byte IKM per epoch. In-memory only (no restart durability) — for
   * a real multi-epoch live run use {@link #forForgeKeys(Sum6Kes.SignKey, OperationalCert, byte[],
   * String, MithrilSignerKeyStore)}.
   */
  static MithrilSignerKeyCustody forForgeKeys(
      Sum6Kes.SignKey kesBaseKey,
      OperationalCert opcert,
      byte[] coldVerificationKey,
      String partyId) {
    return forForgeKeys(kesBaseKey, opcert, coldVerificationKey, partyId, null);
  }

  /**
   * Production custody backed by a <b>restart-durable</b> per-epoch key store: reuse the forge's KES
   * key + opcert, generate a fresh random-IKM BLS key the first time an epoch is seen, and persist it
   * so a restart reuses the identical registered key across the two-epoch warm-up. Pass {@code
   * keyStore == null} for the in-memory-only behaviour.
   */
  static MithrilSignerKeyCustody forForgeKeys(
      Sum6Kes.SignKey kesBaseKey,
      OperationalCert opcert,
      byte[] coldVerificationKey,
      String partyId,
      MithrilSignerKeyStore keyStore) {
    SecureRandom rng = new SecureRandom();
    return new MithrilSignerKeyCustody(
        Sum6Kes.serialize(kesBaseKey),
        opcert,
        coldVerificationKey,
        partyId,
        epoch -> {
          byte[] ikm = new byte[32];
          rng.nextBytes(ikm);
          return ikm;
        },
        keyStore);
  }

  /** The pool bech32 party id presented at registration (the operator's registered PoolID). */
  String partyId() {
    return partyId;
  }

  /**
   * The per-epoch Mithril BLS secret key (32-byte scalar). Resolution order, so a restart during the
   * two-epoch warm-up reuses the identical registered key: (1) the in-process cache; (2) the durable
   * {@link MithrilSignerKeyStore} if one is configured; (3) freshly generated from this epoch's IKM
   * and — when durable — persisted before returning. Idempotent and thread-safe (single {@code
   * computeIfAbsent}).
   */
  byte[] blsSecretKey(long epoch) {
    return blsByEpoch.computeIfAbsent(
        epoch,
        e -> {
          if (keyStore != null) {
            java.util.Optional<byte[]> persisted = keyStore.load(e);
            if (persisted.isPresent()) {
              return persisted.get();
            }
          }
          byte[] ikm = ikmForEpoch.apply(e);
          if (ikm == null || ikm.length < 32) {
            throw new IllegalStateException("epoch IKM source must yield ≥32 bytes");
          }
          byte[] sk = Bls12381.blstKeygen(ikm);
          if (keyStore != null) {
            keyStore.store(e, sk); // atomic write-tmp+rename, so the warm-up survives a restart
            // Retain a small trailing window: the current epoch plus the two it warms up for
            // (SIGNER_SIGNING_OFFSET = 2), with one epoch of margin. Older keys can never be needed.
            keyStore.pruneBelow(e - 3);
          }
          return sk;
        });
  }

  /** The per-epoch 96-byte concatenation verification key (for the AVK / signer-index lookup). */
  byte[] verificationKey(long epoch) {
    return MithrilBls.verificationKey(blsSecretKey(epoch));
  }

  /**
   * <b>Load-only</b> counterpart to {@link #verificationKey(long)}: the vk for {@code epoch} iff a
   * key already exists (the in-process cache, or the durable {@link MithrilSignerKeyStore} if one
   * is configured) — never generates or persists a new one. {@code empty} means bean has never
   * actually registered under {@code epoch}.
   *
   * <p>This is the signer loop's <b>eligibility</b> lookup (never registration): "is my key at the
   * retrieval epoch in the epoch's signer set" is a question about a <em>past</em> round bean may
   * or may not have actually registered under. {@link #verificationKey(long)}/{@link
   * #blsSecretKey(long)} would answer a miss by minting — and durably persisting — a throwaway key
   * for that epoch, only to then (correctly) find it absent from the signer set moments later: a
   * spurious {@code bls-epoch-<N>.key} file for an epoch bean never registered, for no benefit.
   */
  Optional<byte[]> loadedVerificationKey(long epoch) {
    byte[] cached = blsByEpoch.get(epoch);
    if (cached != null) {
      return Optional.of(MithrilBls.verificationKey(cached));
    }
    if (keyStore == null) {
      return Optional.empty();
    }
    Optional<byte[]> persisted = keyStore.load(epoch);
    if (persisted.isEmpty()) {
      return Optional.empty();
    }
    // Found on disk: cache it too, exactly as blsSecretKey would, so a subsequent real lookup for
    // this epoch (e.g. the signature build right after this eligibility check passes) never
    // re-reads the store.
    byte[] sk = blsByEpoch.computeIfAbsent(epoch, e -> persisted.get());
    return Optional.of(MithrilBls.verificationKey(sk));
  }

  /**
   * The KES evolution count for {@code currentKesPeriod}: {@code currentKesPeriod −
   * opcert.startKesPeriod}. Must lie in {@code [0, 64)} — outside the opcert's window means the
   * operational certificate is not (yet) valid or has expired and must be reissued.
   */
  long kesEvolutions(long currentKesPeriod) {
    long evolutions = currentKesPeriod - opcert.kesPeriod();
    if (evolutions < 0 || evolutions >= Sum6Kes.PERIODS) {
      throw new IllegalStateException(
          "current KES period "
              + currentKesPeriod
              + " is outside the opcert window [start="
              + opcert.kesPeriod()
              + ", +"
              + Sum6Kes.PERIODS
              + ") — reissue the operational certificate");
    }
    return evolutions;
  }

  /**
   * KES-sign {@code message} at {@code evolutions} on an <b>ephemeral evolved copy</b> of the forge
   * KES key — the forge's persisted key state is never touched (a fresh copy is deserialized from
   * the period-0 base bytes and evolved forward, then discarded on return).
   */
  byte[] kesSign(byte[] message, long evolutions) {
    Sum6Kes.SignKey key = Sum6Kes.deserialize(kesBaseKeyBytes);
    for (int period = 0; period < evolutions; period++) {
      key = Sum6Kes.update(key, period);
      if (key == null) {
        throw new IllegalStateException(
            "KES key exhausted before reaching evolution " + evolutions);
      }
    }
    return Sum6Kes.sign(key, (int) evolutions, message);
  }

  /**
   * The full {@code POST /register-signer} body for {@code epoch}: the epoch's fresh BLS {@code
   * vk‖pop}, KES-signed at the current period's evolution count and presenting the opcert.
   */
  String registerSignerBody(long epoch, long currentKesPeriod) {
    byte[] sk = blsSecretKey(epoch);
    byte[] vk = MithrilBls.verificationKey(sk);
    byte[] pop = MithrilBls.proofOfPossession(sk);
    byte[] vkPop = MithrilSignerWire.vkPopBytes(vk, pop);
    long evolutions = kesEvolutions(currentKesPeriod);
    byte[] kesSig = kesSign(vkPop, evolutions);
    return MithrilSignerWire.registerSignerBody(
        epoch,
        partyId,
        MithrilSignerWire.verificationKeyHex(vk, pop),
        MithrilSignerWire.kesSignatureHex(kesSig),
        MithrilSignerWire.opcertHex(opcert, coldVerificationKey),
        evolutions);
  }
}
