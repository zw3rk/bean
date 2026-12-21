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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Full verification of a Peras certificate against its epoch committee (upstream {@code
 * implVerifyCert} in {@code Committee/WFALS.hs}, specialized to the compact {@code PerasCert}
 * encoding), plus the quorum check:
 *
 * <ol>
 *   <li>the voters bitmap is canonical (enforced by {@link PerasBitmap} at decode) and its {@code
 *       maxIx} lies inside the committee; every marked seat exists, is unique (a map, by
 *       construction), and carries the eligibility proof its persistent status requires — so the
 *       trailing non-persistent set bits are exactly the last {@code len(vrfSigs)} voters;</li>
 *   <li>every public key, VRF output and the aggregate signature is subgroup-checked and refused
 *       at infinity <em>before</em> any MSM or pairing runs; duplicate voter keys are refused
 *       (rogue-key/cancellation defence in depth on top of the ledger-side proof of
 *       possession);</li>
 *   <li>each non-persistent VRF output wins at least one sortition seat, and all VRF outputs
 *       batch-verify in one linearized G1/G2 MSM equation whose challenge scalars are drawn
 *       fresh per verification from a {@code SecureRandom} (Bellare–Garay–Rabin batch
 *       verification, error {@code <= 2^-128} independent of offline grinding) — not hashed from
 *       this certificate's transcript, which {@code batchVerify} retains only for API
 *       compatibility; swapping two voters' VRF outputs changes both linearized sums and fails
 *       except with negligible probability;</li>
 *   <li>the aggregate vote signature verifies against the aggregate of the voters' keys over
 *       this certificate's round and boosted block (a signature made for another round or block
 *       fails here);</li>
 *   <li>the exact total vote weight meets {@code quorumWeightThreshold +
 *       quorumWeightThresholdSafetyMargin} (upstream {@code weightAboveThreshold}; checked
 *       <em>before</em> any batch/aggregate pairing so a sub-quorum flood costs no pairings).</li>
 * </ol>
 *
 * <p>Verification returns a typed {@link CertResult} and never throws on peer data.
 */
public final class PerasCertVerifier {

  private final PerasParams params;

  public PerasCertVerifier(PerasParams params) {
    this.params = Objects.requireNonNull(params, "params");
  }

  public PerasParams params() {
    return params;
  }

  /**
   * The typed outcome of verifying one certificate.
   *
   * @param valid whether every check, quorum included, passed
   * @param reason {@code ""} when valid, else a machine-stable rejection reason
   * @param totalWeight the exact total vote weight of the voters ({@code ZERO} when invalid)
   * @param voterSeats the voter seat indices in ascending order (empty when invalid)
   */
  public record CertResult(
      boolean valid, String reason, PerasRational totalWeight, List<Integer> voterSeats) {

    public CertResult {
      Objects.requireNonNull(reason, "reason");
      Objects.requireNonNull(totalWeight, "totalWeight");
      voterSeats = List.copyOf(Objects.requireNonNull(voterSeats, "voterSeats"));
    }

    static CertResult invalid(String reason) {
      return new CertResult(false, reason, PerasRational.ZERO, List.of());
    }
  }

  /** Verify {@code cert} against {@code committee} under this verifier's parameters. */
  public CertResult verify(PerasCommittee committee, PerasCert cert) {
    Objects.requireNonNull(committee, "committee");
    Objects.requireNonNull(cert, "cert");
    PerasCertVoters voters = cert.voters();
    PerasBitmap bitmap = voters.bitmap();
    if (bitmap.maxIx() >= committee.size()) {
      return CertResult.invalid("bitmap-maxix-out-of-committee");
    }
    if (!PerasBls.isValidSignaturePoint(cert.signature())) {
      return CertResult.invalid("invalid-aggregate-signature-point");
    }

    List<Integer> seats = voters.seatIndices();
    List<byte[]> voterKeys = new ArrayList<>(seats.size());
    List<byte[]> vrfKeys = new ArrayList<>();
    List<byte[]> vrfOutputs = new ArrayList<>();
    Set<String> seenKeys = new HashSet<>();
    PerasRational totalWeight = PerasRational.ZERO;

    for (Integer seatIndex : seats) {
      // In range by the bitmap maxIx check above (every seat index <= maxIx < committee size),
      // so no seat-out-of-range branch is reachable here (L-1 dead code removed).
      PerasCommittee.Seat seat = committee.seat(seatIndex).orElseThrow();
      PerasVoteEligibilityProof proof = voters.voters().get(seatIndex);
      if (seat.persistent() != proof.isPersistent()) {
        return CertResult.invalid(
            seat.persistent()
                ? "not-a-non-persistent-member"
                : "not-a-persistent-member");
      }
      byte[] publicKey = seat.blsPublicKey();
      if (!PerasBls.isValidPublicKey(publicKey)) {
        return CertResult.invalid("invalid-public-key-point");
      }
      String keyId = keyIdOf(publicKey);
      if (!seenKeys.add(keyId)) {
        return CertResult.invalid("duplicate-voter-key");
      }
      voterKeys.add(publicKey);
      if (seat.persistent()) {
        totalWeight = add(totalWeight, committee.persistentWeight(seatIndex));
      } else {
        byte[] vrfOutput = proof.vrfOutputOrNull();
        if (!PerasBls.isValidSignaturePoint(vrfOutput)) {
          return CertResult.invalid("invalid-vrf-point");
        }
        long numSeats = committee.localSortitionNumSeats(seatIndex, vrfOutput);
        if (numSeats == 0) {
          return CertResult.invalid("zero-non-persistent-seats");
        }
        vrfKeys.add(publicKey);
        vrfOutputs.add(vrfOutput);
        totalWeight = add(totalWeight, committee.nonPersistentWeight(seatIndex, numSeats));
      }
    }

    // Cheap exact quorum check BEFORE the batch/aggregate pairings (M-3): totalWeight is fully
    // known above, so a sub-quorum certificate costs no MSM and no pairing. The required weight
    // includes the safety margin (C-2): threshold + margin (0.75 + 0.02 = 0.77 under
    // DEFAULT_CONSENSUS), matching upstream weightAboveThreshold.
    PerasRational requiredQuorum =
        add(params.quorumWeightThreshold(), params.quorumWeightThresholdSafetyMargin());
    if (compare(totalWeight, requiredQuorum) < 0) {
      return CertResult.invalid("quorum-not-met");
    }

    if (!vrfOutputs.isEmpty()) {
      byte[] transcript = vrfBatchTranscript(committee, cert);
      if (!PerasBls.batchVerifyVrf(
          vrfKeys, cert.roundNo(), committee.epochNonce(), vrfOutputs, transcript)) {
        return CertResult.invalid("invalid-vrf-batch");
      }
    }

    if (!PerasBls.verifyAggregateVote(
        voterKeys, cert.roundNo(), cert.boostedBlock(), cert.signature())) {
      return CertResult.invalid("invalid-aggregate-signature");
    }

    return new CertResult(true, "", totalWeight, seats);
  }

  /** {@link #verify} with the certificate round required to lie in {@code context}. */
  public CertResult verify(PerasEpochContextResolver.BoundedContext context, PerasCert cert) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(cert, "cert");
    if (!context.contains(cert.roundNo())) {
      return CertResult.invalid("round-out-of-context");
    }
    if (isBoostedBlockAfterRound(context, cert.roundNo(), cert.boostedBlock())) {
      return CertResult.invalid("boosted-block-after-round");
    }
    return verify(context.committee(), cert);
  }

  /**
   * Whether {@code boostedBlock} names a non-Origin block at a slot after its round's first slot
   * (H-2): a block from the future relative to the round can never legitimately be boosted by
   * that round's votes/certificate. An uncomputable round-start slot (unsigned overflow or
   * out-of-context) is fail-closed <b>true</b> here, in {@code PerasVoteStore} and in admission
   * alike (L-3).
   */
  static boolean isBoostedBlockAfterRound(
      PerasEpochContextResolver.BoundedContext context,
      PerasRoundNo roundNo,
      PerasBoostedBlock boostedBlock) {
    if (boostedBlock.point().isEmpty()) {
      return false;
    }
    long roundStartSlot;
    try {
      roundStartSlot = context.roundStartSlot(roundNo);
    } catch (RuntimeException uncomputable) {
      // L-3 alignment (fail-closed, same in vote store + admission): an uncomputable round
      // start — unsigned overflow included — counts as after-the-round, never as admissible.
      return true;
    }
    return Long.compareUnsigned(boostedBlock.point().get().slot(), roundStartSlot) > 0;
  }

  /**
   * The VRF batch transcript (the deterministic challenge-scalar input): the shared vote
   * preimage of this certificate, its canonical voters bitmap, its aggregate signature,
   * the committee's epoch nonce, <b>and every VRF output in ascending-seat order</b> (C-1:
   * without the outputs the transcript could be fixed before grinding forged outputs). Any
   * change to who voted, for
   * what, in which epoch, or to any single VRF output changes the transcript (and, through
   * {@link PerasBls#challengeScalars}' batch root, every deterministic scalar). Production
   * batch verification draws fresh {@code SecureRandom} scalars instead (see {@link
   * PerasBls#batchVerify}); this transcript is retained for API compatibility and deterministic
   * test scalars, and does not seed the production scalars.
   */
  public static byte[] vrfBatchTranscript(PerasCommittee committee, PerasCert cert) {
    Objects.requireNonNull(committee, "committee");
    Objects.requireNonNull(cert, "cert");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] domain = "PERAS-CERT-VRF-BATCH:V0".getBytes(StandardCharsets.US_ASCII);
    out.write(domain, 0, domain.length);
    byte[] voteHash = PerasBls.hashVoteSignature(cert.roundNo(), cert.boostedBlock());
    out.write(voteHash, 0, voteHash.length);
    byte[] bitmap = cert.voters().bitmap().encode();
    out.write(bitmap, 0, bitmap.length);
    byte[] signature = cert.signature();
    out.write(signature, 0, signature.length);
    byte[] nonce = committee.epochNonce().value();
    out.write(nonce, 0, nonce.length);
    List<byte[]> vrfOutputs = cert.voters().nonPersistentSigs();
    byte[] count = u32BE(vrfOutputs.size());
    out.write(count, 0, count.length);
    for (byte[] vrfOutput : vrfOutputs) {
      byte[] len = u32BE(vrfOutput.length);
      out.write(len, 0, len.length);
      out.write(vrfOutput, 0, vrfOutput.length);
    }
    return Blake2b.hash256(out.toByteArray());
  }

  private static byte[] u32BE(int value) {
    return new byte[] {
      (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
    };
  }

  // ---- forging (aggregator path; separate from verification) ---------------------------------------

  /**
   * Aggregate already-valid votes (all for one round and boosted block, unique seats) into a
   * certificate. Forging trusts its inputs the way an honest aggregator trusts votes it collected
   * and verified; the verifier above is what judges the result, whoever produced it.
   *
   * @throws IllegalArgumentException on an empty vote list, mixed rounds/blocks, or a repeated
   *     seat (equivocation at aggregation time)
   */
  public static PerasCert forgeCert(List<PerasVote> votes) {
    Objects.requireNonNull(votes, "votes");
    if (votes.isEmpty()) {
      throw new IllegalArgumentException("cannot forge a certificate from no votes");
    }
    PerasRoundNo roundNo = votes.get(0).roundNo();
    PerasBoostedBlock boostedBlock = votes.get(0).boostedBlock();
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    List<byte[]> signatures = new ArrayList<>(votes.size());
    for (PerasVote vote : votes) {
      if (!vote.roundNo().equals(roundNo) || !vote.boostedBlock().equals(boostedBlock)) {
        throw new IllegalArgumentException("votes disagree on round or boosted block");
      }
      if (voters.putIfAbsent(vote.seatIndex(), vote.eligibilityProof()) != null) {
        throw new IllegalArgumentException("duplicate voter seat " + vote.seatIndex());
      }
      signatures.add(vote.signature());
    }
    byte[] aggregate = PerasBls.aggregateSignatures(signatures);
    return new PerasCert(roundNo, boostedBlock, new PerasCertVoters(voters), aggregate);
  }

  // ---- exact rational helpers ------------------------------------------------------------------------

  static PerasRational add(PerasRational a, PerasRational b) {
    BigInteger numerator =
        a.numerator().multiply(b.denominator()).add(b.numerator().multiply(a.denominator()));
    BigInteger denominator = a.denominator().multiply(b.denominator());
    return new PerasRational(numerator, denominator);
  }

  static int compare(PerasRational a, PerasRational b) {
    BigInteger lhs = a.numerator().multiply(b.denominator());
    BigInteger rhs = b.numerator().multiply(a.denominator());
    return lhs.compareTo(rhs);
  }

  private static String keyIdOf(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
