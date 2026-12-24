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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;

/**
 * Which BLS <b>proof-of-possession</b> domain-separation tag a Leios prototype generation uses.
 *
 * <p>Pre-#695 cardano-base created and verified proofs of possession under the <em>signing</em>
 * ciphersuite tag, where draft-irtf-cfrg-bls-signature-06 §4.2.3 mandates a distinct PoP
 * ciphersuite. {@code prototype-2026w36} ships the fix — cardano-base {@code
 * fbfb3f05d8092492f000264edca2d7a1a105741a}, {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:255-259}:
 *
 * <pre>{@code
 * popDST _ = case eqT @curve @Curve1 of
 *   Just Refl -> "BLS_POP_BLS12381G2_XMD:SHA-256_SSWU_RO_POP_"
 *   Nothing   -> "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"
 * }</pre>
 *
 * with {@code createPossessionProofDSIGN} / {@code verifyPossessionProofDSIGN} hashing under it
 * ({@code :577-586}). Leios is the min-sig variant (signatures in G1, keys in G2), so the tag is
 * the {@code G1} spelling.
 *
 * <p><b>Release pin chain</b> (verified in the L-POPDST crypto review, 2026-09-26), so nobody has
 * to re-derive it: ouroboros-leios {@code prototype-2026w36} {@code flake.lock} → cardano-node
 * {@code afa091b4} → its {@code cabal.project} pins cardano-base {@code fbfb3f05}. The W38 and W38a
 * releases resolve to the same cardano-base. The earlier node {@code leios-prototype} pin,
 * cardano-base {@code 9c6078d9}, is pre-#695 ({@code Internal.hs:129-130} {@code minSigPoPDST}, the
 * {@code BLS_SIG_} tag) — the W35 generation.
 *
 * <p>The <em>signing</em> tag is byte-identical across the change ({@code signatureDST}, {@code
 * :247-251}), so votes and certificate signatures are unaffected. <b>Only PoPs break</b> — and they
 * break in both directions, with no overlap window: a proof made under one tag never verifies under
 * the other.
 *
 * <p>There is no wire signal for this, and no error when it is wrong: our own registrations would
 * carry proofs the network rejects, and every other pool's valid proof would look invalid to us, so
 * bean would drop every seat to keyless and disagree with the network about which certificates are
 * valid. So the generation decides, with {@code -Dcardano.bean.leios.pop.dst} left as the
 * operator's override for the interval where a network runs one and registers under the other.
 */
public final class LeiosPopDst {

  private LeiosPopDst() {}

  /** The tag to create and verify proofs of possession under, for {@code prototype}. */
  public static BlsVote.PopDst forPrototype(LeiosPrototype prototype) {
    return forPrototype(prototype, System.getProperty(BlsVote.POP_DST_PROPERTY));
  }

  /**
   * {@link #forPrototype(LeiosPrototype)} against an explicit override string — the {@code
   * -Dcardano.bean.leios.pop.dst} value, or {@code null}/blank for none. An override outranks the
   * generation; an unrecognised one throws rather than falling back silently.
   */
  static BlsVote.PopDst forPrototype(LeiosPrototype prototype, String override) {
    if (override != null && !override.isBlank()) {
      return BlsVote.resolvePopDst(override);
    }
    return switch (prototype) {
      // NONE is the public-network fallback and keeps the tag an unarmed reader used.
      case NONE -> BlsVote.PopDst.SIGNING_SUITE;
      // W42 keeps the w36 tag: cardano-base builds "BLS_POP_" <> curveSchemeName <>
      // "_XMD:SHA-256_SSWU_RO_POP_".
      case W42 -> BlsVote.PopDst.POP_SUITE;
      // W49 changes key and proof ENCODINGS to uncompressed (cardano-ledger #6290), not the
      // tag: the PoP is still over the COMPRESSED key under the same
      // "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_" DST
      // (cardano-base Internal.hs popDST, cardano-keys #14). Only the wire sizes move.
      case W49, W51, W51A, V12_0 -> BlsVote.PopDst.POP_SUITE;
    };
  }
}
