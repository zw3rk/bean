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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;

/**
 * The one tag-19 proof-of-possession predicate every ledger path in this process binds: Gate B
 * ({@code LedgerHandleTxApplier}'s {@code DijkstraLedgerValidator}) and, through {@link
 * #installProcessWide()}, every {@code LedgerValidator} — mempool admission, block apply, forge
 * retention, dry-run. One method, so the paths cannot disagree about which proofs verify. {@link
 * #installProcessWide()} also installs the {@code leios_certificate} signature point check of the
 * block-body decoder ({@link DijkstraCertificateSlots}).
 */
public final class LeiosPopVerifier {

  private LeiosPopVerifier() {}

  /**
   * Whether {@code blsPop} is a valid proof of possession for {@code blsPubKey}, under the tag the
   * running Leios generation uses.
   *
   * <p>L-POPDST: the tag is {@link LeiosPopDst#forPrototype} of the armed generation (W35 →
   * SIGNING_SUITE, W36 → POP_SUITE, cardano-base {@code fbfb3f05} {@code Internal.hs:255-259}),
   * resolved per call — the same resolution the W36 committee uses and our own registrations are
   * made under ({@code LeiosOperatorBlsKey}). It used to be the two-argument {@code
   * BlsVote.verifyPossessionProof}, whose tag defaults to SIGNING_SUITE unless {@code
   * -Dcardano.bean.leios.pop.dst=pop} is set, so on the W36 chain every valid proof failed.
   */
  public static boolean verifies(byte[] blsPubKey, byte[] blsPop) {
    if (LeiosPrototype.active() == LeiosPrototype.W49) {
      // The W49 wire form is the 192-byte key with the 96-byte uncompressed proof (dijkstra.cddl
      // bls_key, cardano-ledger #6290); the proof still signs the compressed key
      // (verKeyToCompressedByteString). Anything else is malformed, never valid — and false,
      // not an exception, per the upstream mkLeiosCommittee contract.
      if (blsPubKey == null
          || blsPubKey.length != BlsVote.UNCOMPRESSED_PUBLIC_KEY_SIZE
          || blsPop == null
          || blsPop.length != BlsVote.UNCOMPRESSED_POSSESSION_PROOF_SIZE) {
        return false;
      }
      final byte[] compressed;
      try {
        compressed = BlsVote.compressG2PublicKey(blsPubKey.clone());
      } catch (IllegalArgumentException notAPoint) {
        return false;
      }
      return BlsVote.verifyUncompressedPossessionProof(compressed, blsPop, activePopDst());
    }
    return BlsVote.verifyPossessionProof(blsPubKey, blsPop, activePopDst());
  }

  /**
   * Whether {@code compressed48} is a compressed BLS12-381 G1 point: encoding, curve and subgroup,
   * as cardano-base {@code blsUncompress} checks it. The identity is a point, as upstream admits it
   * ({@code SodiumBlsVote.validG1} would refuse it, so it is not used here).
   */
  static boolean isG1Point(byte[] compressed48) {
    return isG1Point(compressed48, Bls12381::g1Uncompress);
  }

  /**
   * As {@link #isG1Point(byte[])} over an injected backend call. Only the backend's verdict on the
   * bytes, {@link IllegalArgumentException}, means "not a point". Anything else is a backend fault
   * ({@code Bls12381}'s {@code rethrow} wraps a non-runtime {@code Throwable} in {@link
   * IllegalStateException}), so it propagates: a fault must not refuse a valid block as "not a G1
   * point".
   */
  static boolean isG1Point(
      byte[] compressed48, java.util.function.Function<byte[], byte[]> uncompress) {
    try {
      uncompress.apply(compressed48);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** The proof-of-possession tag of the armed generation, with the operator override honoured. */
  public static BlsVote.PopDst activePopDst() {
    return LeiosPopDst.forPrototype(LeiosPrototype.active());
  }

  /**
   * Install {@link #verifies} as the process-wide verifier, and fail NOW if it could fail later.
   * Call once at boot, after the generation is armed.
   *
   * <p>A bad {@code -Dcardano.bean.leios.pop.dst} makes the tag resolution throw {@code
   * IllegalArgumentException}, and a missing BLS backend throws {@code IllegalStateException}.
   * Raised on the first tag-19 certificate inside {@code applyBlockTransaction}, neither is a
   * {@code ValidationException} — the only exception {@code BlockValidator} catches — so both are
   * forced here: the tag is resolved, and one proof is created and verified under it.
   *
   * @return the resolved proof-of-possession tag, for the boot line
   * @throws IllegalArgumentException on an unrecognised operator override
   * @throws IllegalStateException when no BLS backend is available or the round trip fails
   */
  public static BlsVote.PopDst installProcessWide() {
    BlsVote.PopDst dst = activePopDst();
    java.math.BigInteger probe = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    if (!BlsVote.verifyPossessionProof(
        BlsVote.publicKey(probe), BlsVote.possessionProof(probe, dst), dst)) {
      throw new IllegalStateException(
          "the BLS backend failed a proof-of-possession round trip under " + dst);
    }
    if (LeiosPrototype.active() == LeiosPrototype.W49
        && !verifies(
            BlsVote.serializeG2PublicKey(BlsVote.publicKey(probe)),
            BlsVote.serializeG1Point(BlsVote.possessionProof(probe, dst)))) {
      throw new IllegalStateException(
          "the BLS backend failed an uncompressed proof-of-possession round trip under " + dst);
    }
    LeiosKeyRegistrationRule.install(LeiosPopVerifier::verifies);
    if (LeiosKeyRegistrationRule.installed() == null) {
      throw new IllegalStateException("the tag-19 proof-of-possession verifier did not install");
    }
    DijkstraCertificateSlots.install(LeiosPopVerifier::isG1Point);
    if (DijkstraCertificateSlots.installed() == null) {
      throw new IllegalStateException(
          "the leios_certificate signature point check did not install");
    }
    return dst;
  }
}
