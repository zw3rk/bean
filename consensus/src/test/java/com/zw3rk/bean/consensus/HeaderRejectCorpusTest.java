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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.testkit.RejectCorpus;
import org.junit.jupiter.api.Test;

/**
 * Header-validation reject corpus (HE-D / HE-D2). Every vector is a header bean's Praos validation
 * must reject; {@link HeaderValidator#verify} returns {@code false} (or fails to decode) for each.
 * Run by {@code make verify-rejects}; gates the header enforce-flip (HE-A5).
 *
 * <p>Two families: <b>structural</b> (malformed bytes that do not decode) and <b>cryptographic</b>
 * (a valid header with exactly one commitment corrupted — the KES signature, the signed
 * header_body, the authorizing opcert key, the VRF input, the leader stake, or the KES period
 * window). The cryptographic vectors forge a valid header with the same fixture as {@link
 * HeaderValidatorTest} and then break one thing, so the rejection is attributable to that one
 * thing.
 *
 * <p><b>Out of scope here (stateful):</b> a replayed / rotated-out opcert <em>counter</em> is a
 * monotonicity rule over chain history (CONS-5), which the stateless {@link HeaderValidator} cannot
 * see; that vector lives with the stateful monitor ({@code PeerHeaderValidatorTest}/HE-A2).
 */
final class HeaderRejectCorpusTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600L; // Preview
  private static final long SLOT = 5_000L;

  // ---- structural family (self-contained; no crypto) -----------------------------------------

  private static boolean accepts(byte[] header) {
    // "Rejected" = NOT accepted = verify returns false OR fails to decode (throws). A header that
    // cannot even be decoded is rejected; the follow-loop monitor likewise treats a decode failure
    // as "not validated" rather than a crash, so collapsing throw -> false models the real reject
    // semantics. (verify is not total on malformed input — truncated CBOR throws.)
    try {
      return HeaderValidator.verify(
          header, new byte[32], Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
    } catch (RuntimeException decodeFailure) {
      return false;
    }
  }

  @Test
  void rejectsStructurallyMalformedHeaders() {
    RejectCorpus.expectReject("header/empty", () -> accepts(new byte[0]));
    RejectCorpus.expectReject(
        "header/garbage", () -> accepts(new byte[] {(byte) 0xff, (byte) 0xff, 0x01, 0x02}));
    // 0x82 = CBOR "array(2)" header with no contents — a truncated [header_body, kes_sig] frame.
    RejectCorpus.expectReject("header/truncated-array", () -> accepts(new byte[] {(byte) 0x82}));
    // A well-formed CBOR scalar that is not a Conway header structure.
    RejectCorpus.expectReject(
        "header/not-a-header", () -> accepts(new byte[] {0x00, 0x01, 0x02, 0x03, 0x04}));
  }

  // ---- cryptographic family (forge a valid header, then break one commitment) ----------------

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** Forge a header signing with {@code signingKey}, naming {@code certKesVkey} in the opcert. */
  private static byte[] forge(
      Sum6Kes.SignKey signingKey,
      byte[] certKesVkey,
      byte[] coldSecret,
      Vrf.KeyPair vrf,
      long slot,
      byte[] nonce) {
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    OperationalCert opcert = OperationalCert.issue(coldSecret, certKesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] headerBody =
        BlockForge.headerBody(
            1, slot, null, coldVkey, vrf.verificationKey(), cert, 4, bytes(0, 32), opcert, 10, 0);
    return BlockForge.forgeHeader(headerBody, signingKey, 0);
  }

  private static boolean accepts(byte[] header, byte[] nonce, Ratio sigma, int maxKesEvolutions) {
    try {
      return HeaderValidator.verify(
          header, nonce, sigma, Ratio.ONE, SLOTS_PER_KES_PERIOD, maxKesEvolutions);
    } catch (RuntimeException decodeFailure) {
      return false;
    }
  }

  private static byte[] flipByte(byte[] src, int index) {
    byte[] copy = src.clone();
    copy[index] ^= 0x01;
    return copy;
  }

  @Test
  void rejectsCryptographicallyInvalidHeaders() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    byte[] nonce = bytes(4, 32);
    int maxKes = Sum6Kes.PERIODS; // generous window: only the deliberate corruption causes a reject

    byte[] header = forge(kes, kesVkey, coldSecret, vrf, SLOT, nonce);
    // Sanity: the unmodified header IS accepted (so each vector below isolates one corruption).
    org.junit.jupiter.api.Assertions.assertTrue(
        accepts(header, nonce, Ratio.of(1, 1), maxKes), "the baseline forged header must verify");

    // VRF input mismatch: the carried VRF cert was computed over a different epoch nonce.
    RejectCorpus.expectReject(
        "header/wrong-epoch-nonce", () -> accepts(header, bytes(99, 32), Ratio.of(1, 1), maxKes));

    // Leadership: a zero-relative-stake issuer does not lead below f = 1, even with sound crypto
    // (checkLeaderNatValue, cardano-ledger a8202cd7f3
    // libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:389-392, :400). At f = 1 the
    // ledger's leader value passes whatever the stake (:381-388, defect C26), so the vector is
    // judged at the coefficient the public networks run.
    RejectCorpus.expectReject(
        "header/sigma-zero-not-leader",
        () ->
            HeaderValidator.verify(
                header, nonce, Ratio.ZERO, Ratio.of(1, 20), SLOTS_PER_KES_PERIOD, maxKes));

    // Membership: an issuer with no entry in the stake distribution is refused by the lookup, at
    // f = 1 too, where no leader value refuses (VRFKeyUnknown,
    // libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206).
    RejectCorpus.expectReject(
        "header/issuer-absent-from-stake-distribution",
        () ->
            HeaderValidator.verify(
                header,
                nonce,
                Ratio.ZERO,
                Ratio.ONE,
                SLOTS_PER_KES_PERIOD,
                maxKes,
                true,
                null,
                null,
                true));

    // KES authorization: the opcert names kesVkey, but the header was signed by another KES key.
    Sum6Kes.SignKey impostor = Sum6Kes.genKey(bytes(50, Sum6Kes.SEED_SIZE));
    byte[] signedByImpostor = forge(impostor, kesVkey, coldSecret, vrf, SLOT, nonce);
    RejectCorpus.expectReject(
        "header/unauthorized-kes-key",
        () -> accepts(signedByImpostor, nonce, Ratio.of(1, 1), maxKes));

    // Tampered KES signature: flipping a trailing byte breaks the signature over the header_body.
    byte[] tamperedSig = flipByte(header, header.length - 1);
    RejectCorpus.expectReject(
        "header/tampered-kes-signature", () -> accepts(tamperedSig, nonce, Ratio.of(1, 1), maxKes));

    // Tampered header_body: flipping a byte inside the signed body invalidates the KES signature.
    byte[] tamperedBody = flipByte(header, 6);
    RejectCorpus.expectReject(
        "header/tampered-header-body", () -> accepts(tamperedBody, nonce, Ratio.of(1, 1), maxKes));

    // KES period out of the opcert window: maxKesEvolutions = 0 makes the window [0,0) — empty —
    // so the block's KES period (0) is outside it. (A rotated-out / future KES key the node
    // rejects.)
    RejectCorpus.expectReject(
        "header/kes-period-out-of-window", () -> accepts(header, nonce, Ratio.of(1, 1), 0));
  }
}
