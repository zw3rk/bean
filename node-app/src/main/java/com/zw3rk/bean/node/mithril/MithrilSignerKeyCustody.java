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

  MithrilSignerKeyCustody(
      byte[] kesBaseKeyBytes,
      OperationalCert opcert,
      byte[] coldVerificationKey,
      String partyId,
      LongFunction<byte[]> ikmForEpoch) {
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
  }

  /**
   * Production custody: reuse the forge's loaded KES key (serialized to its period-0 bytes) +
   * opcert, with a fresh random 32-byte IKM per epoch.
   */
  static MithrilSignerKeyCustody forForgeKeys(
      Sum6Kes.SignKey kesBaseKey,
      OperationalCert opcert,
      byte[] coldVerificationKey,
      String partyId) {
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
        });
  }

  /** The pool bech32 party id presented at registration (the operator's registered PoolID). */
  String partyId() {
    return partyId;
  }

  /** The per-epoch Mithril BLS secret key (32-byte scalar), generated once and cached by epoch. */
  byte[] blsSecretKey(long epoch) {
    return blsByEpoch.computeIfAbsent(
        epoch,
        e -> {
          byte[] ikm = ikmForEpoch.apply(e);
          if (ikm == null || ikm.length < 32) {
            throw new IllegalStateException("epoch IKM source must yield ≥32 bytes");
          }
          return Bls12381.blstKeygen(ikm);
        });
  }

  /** The per-epoch 96-byte concatenation verification key (for the AVK / signer-index lookup). */
  byte[] verificationKey(long epoch) {
    return MithrilBls.verificationKey(blsSecretKey(epoch));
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
