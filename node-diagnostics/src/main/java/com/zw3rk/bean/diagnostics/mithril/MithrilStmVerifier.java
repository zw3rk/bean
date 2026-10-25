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
package com.zw3rk.bean.diagnostics.mithril;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verifies a Mithril certificate's STM aggregate (concatenation-proof) multi-signature over its
 * protocol message — the stake-threshold proof that the certified state was endorsed by an
 * honest-majority of stake (mithril-stm {@code ConcatenationProof::verify}). The certificate
 * carries the AVK and {@code multi_signature} as hex-of-JSON; this orchestrates the primitives:
 *
 * <ol>
 *   <li>{@code msgp = signed_message ‖ avk.root} (the message each signature is over);
 *   <li>per single signature, every winning index is {@code ≤ m} and wins the {@link
 *       MithrilLottery} (eval over {@code msgp}); across all signatures the indices are globally
 *       unique and number {@code ≥ k};
 *   <li>the signers' {@code (pk, stake)} leaves are committed under the AVK Merkle root ({@link
 *       MithrilMerkle});
 *   <li>the batched BLS aggregate verifies over {@code msgp} ({@link
 *       MithrilBlsVerifier#verifyAggregate}).
 * </ol>
 *
 * Any failure ⇒ {@code false}. The deployed scheme is {@code concatenation}; the {@code
 * multi_signature} is the serde-JSON form the aggregator serves.
 */
public final class MithrilStmVerifier {

  private static final System.Logger LOG = System.getLogger(MithrilStmVerifier.class.getName());

  private MithrilStmVerifier() {}

  /** A single signature with its registered party (signer). */
  private record SigRegParty(byte[] sigma, long[] indexes, byte[] pk, long stake) {}

  /** The parsed concatenation proof: the signatures + the AVK Merkle batch path. */
  private record ConcatProof(
      List<SigRegParty> signatures, List<byte[]> batchValues, List<Integer> batchIndices) {}

  /** The aggregate verification key: the Merkle commitment (root + leaf count) + total stake. */
  private record Avk(byte[] root, int nrLeaves, long totalStake) {}

  /**
   * Verify the certificate's multi-signature over its protocol message. <b>Fail-closed:</b> any
   * failure — including a malformed or unexpected certificate JSON shape — returns {@code false}
   * (logged), never propagates. This is the documented "any failure ⇒ false" contract for an
   * untrusted-input security verifier (the parse helpers navigate aggregator JSON with casts that
   * would otherwise throw on a shape mismatch).
   */
  public static boolean verify(MithrilCertificate cert) {
    try {
      return verifyChecked(cert);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[mithril] STM certificate verification failed (malformed cert?): " + e);
      return false;
    }
  }

  /**
   * Whether a claimed lottery index is inside the legal range {@code 0 <= index <= m}. Upstream
   * signers draw {@code for index in 0..m} (mithril-stm {@code
   * proof_system/concatenation/signer.rs:82} @ 3f6cb73f), so index 0 is a real, winnable draw; the
   * verifier rejects only {@code index > m} on an unsigned integer ({@code
   * proof_system/concatenation/single_signature.rs:64}). Java's signed {@code long} needs the
   * explicit {@code >= 0}.
   *
   * <p><b>Why the lower bound is not cosmetic.</b> Each index is an INDEPENDENT lottery draw
   * ({@code evaluateDenseMapping(sigma, msgp, index)} then {@link MithrilLottery#isWon}), and
   * distinct indices each count once toward the quorum {@code k}. Checking only the upper bound
   * leaves every index {@code < 0} legal — roughly 2^63 extra draws per party. A single genuinely
   * registered signer (committed under the AVK, holding a real BLS key) could then grind indices
   * {@code -1, -2, …} offline, keep {@code k} winners, and satisfy every remaining check: the
   * indices are distinct, the count reaches {@code k}, the party IS in the Merkle commitment, and
   * the aggregate signature IS theirs. That forges a standard certificate for a protocol message
   * the committee never certified — and {@code MithrilSnapshotVerification} trusts this verifier to
   * gate the snapshot bean bootstraps from.
   */
  static boolean indexInRange(long index, long m) {
    return index >= 0 && index <= m;
  }

  static final java.util.concurrent.atomic.AtomicLong VERIFY_CALLS =
      new java.util.concurrent.atomic.AtomicLong();
  static final java.util.concurrent.atomic.AtomicLong LOTTERY_CALLS =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * The maximum total lottery-index evaluations across all signers of one certificate (CON-9). Each
   * claimed index costs a dense-mapping evaluation plus a Taylor-series lottery check, and the
   * per-signer {@code indexes.length <= m + 1} bound does not bound their sum: a hostile
   * certificate inside the 64 MiB input cap could otherwise demand millions of evaluations during
   * boot. 1,000,000 is ~500× above the largest measured mainnet certificate (1,956 indexes over 58
   * signers at {@code m = 16948}), and is overridable with {@code
   * -Dcardano.bean.mithril.stm.maxTotalIndexes} for an emergency.
   */
  static long maxTotalLotteryIndexes() {
    long configured = Long.getLong("cardano.bean.mithril.stm.maxTotalIndexes", 1_000_000L);
    return configured > 0 ? configured : 1_000_000L;
  }

  /**
   * SEC-F-5: the maximum number of single signatures in one concatenation proof. An unbounded
   * signers list is a CPU/memory vector (each costs pairings + a Merkle-batch leaf) inside the 64
   * MiB input cap. 8,192 is orders above any legitimate committee, and is overridable with {@code
   * -Dcardano.bean.mithril.stm.maxSigners} for an emergency.
   */
  static int maxSigners() {
    int configured = Integer.getInteger("cardano.bean.mithril.stm.maxSigners", 8_192);
    return configured > 0 ? configured : 8_192;
  }

  private static boolean verifyChecked(MithrilCertificate cert) {
    VERIFY_CALLS.incrementAndGet();
    MithrilCertificate.Parameters params = cert.parameters();
    if (params == null
        || params.k() <= 0
        || params.m() <= 0
        || !(params.phiF() > 0.0 && params.phiF() <= 1.0)) {
      return false;
    }
    Avk avk = parseAvk(cert.aggregateVerificationKeyHex());
    if (avk.totalStake() <= 0 || avk.nrLeaves() <= 0 || avk.nrLeaves() > (1 << 20)) {
      return false;
    }
    ConcatProof proof = parseMultiSignature(cert.multiSignatureHex());
    if (proof.signatures().size() != proof.batchIndices().size()) {
      return false;
    }
    if (proof.signatures().size() > maxSigners()) {
      return false; // SEC-F-5: bound the per-certificate signer work before any crypto
    }

    // msgp = the signed message bytes ‖ the AVK root (concatenate_with_message).
    byte[] msg = cert.signedMessage().getBytes(StandardCharsets.US_ASCII);
    byte[] msgp = concat(msg, avk.root());
    long maxTotalIndexes = maxTotalLotteryIndexes(); // resolved once, not per claimed index

    int signerCount = proof.signatures().size();
    long claimedIndices = 0;
    for (int i = 0; i < signerCount; i++) {
      claimedIndices += proof.signatures().get(i).indexes().length;
    }
    int expectedIndices = (int) Math.min(Math.max(claimedIndices, 16L), maxTotalIndexes);
    LongOpenHashSet uniqueIndices = new LongOpenHashSet(expectedIndices);
    Set<java.nio.ByteBuffer> uniqueSigners = HashSet.newHashSet(signerCount);
    int nrIndices = 0;
    List<byte[]> leaves = new ArrayList<>(signerCount);
    List<byte[]> vks = new ArrayList<>(signerCount);
    List<byte[]> sigs = new ArrayList<>(signerCount);

    for (int i = 0; i < proof.signatures().size(); i++) {
      SigRegParty s = proof.signatures().get(i);
      int signerIndex = proof.batchIndices().get(i);
      if (signerIndex < 0
          || signerIndex >= avk.nrLeaves()
          || (i > 0 && proof.batchIndices().get(i - 1) >= signerIndex)) {
        return false; // duplicate or out-of-range signer index
      }
      if (s.pk().length != 96 || s.sigma().length != 48) {
        return false; // malformed BLS12-381 G2 public key or G1 signature length
      }
      if (s.stake() <= 0 || s.stake() > avk.totalStake()) {
        return false; // invalid signer stake
      }
      if (s.indexes().length == 0) {
        return false; // SEC-F-5: a signature with no lottery index proves nothing
      }
      if (s.indexes().length > (long) params.m() + 1L) {
        return false; // more lottery indices than the [0..m] domain allows
      }
      if (!uniqueSigners.add(java.nio.ByteBuffer.wrap(s.pk()))) {
        return false; // duplicate signer public key
      }
      for (long index : s.indexes()) {
        if (!indexInRange(index, params.m())) {
          return false; // index out of bounds
        }
        if (!uniqueIndices.add(index)) {
          return false; // indices must be globally unique (checked before Taylor lottery loop)
        }
        if (++nrIndices > maxTotalIndexes) {
          return false; // CON-9: bound total lottery work before the Merkle + lottery loops
        }
      }
      leaves.add(concat(s.pk(), beU64(s.stake()))); // Merkle leaf = pk96 ‖ stake_be64
      vks.add(s.pk());
      sigs.add(s.sigma());
    }

    if (nrIndices < params.k()) {
      return false; // not enough signatures (quorum k)
    }
    if (!MithrilMerkle.verifyBatchMembership(
        avk.root(), avk.nrLeaves(), leaves, proof.batchValues(), proof.batchIndices())) {
      return false; // signers not committed under the AVK (checked before lottery loop)
    }
    // R5-S3-13: hoist c (per certificate) and x (per signer) out of the inner index loop.
    // phi_f == 1 short-circuits upstream (every ticket wins) and ln(0) is not representable, so
    // the hoisted path is skipped exactly where isWon would have returned true unconditionally.
    double phiF = params.phiF();
    boolean everyTicketWins = Math.abs(phiF - 1.0) < Math.ulp(1.0);
    Ratio lotteryC = everyTicketWins ? null : MithrilLottery.lnOneMinusPhiF(phiF);
    for (SigRegParty s : proof.signatures()) {
      Ratio lotteryX =
          everyTicketWins
              ? null
              : MithrilLottery.signerExponent(lotteryC, s.stake(), avk.totalStake());
      // The message and signature copies are hoisted out of the index loop: one prepared
      // preimage per signer, patched in place per index.
      byte[] densePreimage = MithrilBlsVerifier.prepareDenseMappingPreimage(s.sigma(), msgp);
      int denseIndexOffset = 3 + msgp.length;
      for (long index : s.indexes()) {
        LOTTERY_CALLS.incrementAndGet();
        if (lotteryX != null) {
          byte[] ev =
              MithrilBlsVerifier.evaluatePreparedDenseMapping(
                  densePreimage, denseIndexOffset, index);
          if (!MithrilLottery.isWonWithExponentOwned(lotteryX, ev)) {
            return false; // lottery not won for this index
          }
        }
      }
    }
    return MithrilBlsVerifier.verifyAggregate(msgp, vks, sigs);
  }

  // ----- parsing (hex-of-JSON, the aggregator's serde form) -----

  @SuppressWarnings("unchecked")
  private static Avk parseAvk(String hex) {
    Map<String, Object> obj = (Map<String, Object>) jsonOfHex(hex);
    Map<String, Object> mt = (Map<String, Object>) obj.get("mt_commitment");
    long nrLeaves = asLong(mt.get("nr_leaves"));
    if (nrLeaves <= 0 || nrLeaves > (1 << 20)) {
      throw new IllegalArgumentException("nr_leaves out of bounds: " + nrLeaves);
    }
    return new Avk(bytesOf(mt.get("root")), (int) nrLeaves, asLong(obj.get("total_stake")));
  }

  @SuppressWarnings("unchecked")
  private static ConcatProof parseMultiSignature(String hex) {
    Map<String, Object> obj = (Map<String, Object>) jsonOfHex(hex);
    List<Object> sigList = (List<Object>) obj.get("signatures");
    List<SigRegParty> signatures = new ArrayList<>(sigList.size());
    for (Object entry : sigList) {
      List<Object> pair = (List<Object>) entry; // [singleSignature, regParty]
      Map<String, Object> single = (Map<String, Object>) pair.get(0);
      List<Object> regParty = (List<Object>) pair.get(1); // [pkBytes, stake]
      long[] indexes = longsOf((List<Object>) single.get("indexes"));
      signatures.add(
          new SigRegParty(
              bytesOf(single.get("sigma")),
              indexes,
              bytesOf(regParty.get(0)),
              asLong(regParty.get(1))));
    }
    if (signatures.size() > maxSigners()) {
      throw new IllegalArgumentException(
          "too many single signatures: " + signatures.size() + " > " + maxSigners());
    }
    Map<String, Object> batch = (Map<String, Object>) obj.get("batch_proof");
    List<Object> rawValues = (List<Object>) batch.get("values");
    List<byte[]> values = new ArrayList<>(rawValues.size());
    for (Object v : rawValues) {
      values.add(bytesOf(v));
    }
    List<Integer> indices = new ArrayList<>();
    for (Object idx : (List<Object>) batch.get("indices")) {
      long rawIdx = asLong(idx);
      if (rawIdx < 0 || rawIdx > (1 << 20)) {
        throw new IllegalArgumentException("batch index out of bounds: " + rawIdx);
      }
      indices.add((int) rawIdx);
    }
    return new ConcatProof(signatures, values, indices);
  }

  private static Object jsonOfHex(String hex) {
    byte[] json = HexFormat.of().parseHex(hex.trim());
    return DiagnosticsJson.parse(new String(json, StandardCharsets.UTF_8));
  }

  private static byte[] bytesOf(Object jsonArray) {
    List<?> arr = (List<?>) jsonArray;
    byte[] out = new byte[arr.size()];
    for (int i = 0; i < out.length; i++) {
      long b = asLong(arr.get(i));
      if (b < 0 || b > 255) {
        throw new IllegalArgumentException("JSON byte out of range 0..255: " + b);
      }
      out[i] = (byte) b;
    }
    return out;
  }

  private static long[] longsOf(List<Object> arr) {
    long[] out = new long[arr.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = asLong(arr.get(i));
    }
    return out;
  }

  /**
   * CON8-1: a JSON number is integral only when the parser kept it a {@link Long}. A fractional
   * {@link Double} (or any non-number) used to silently truncate via {@code longValue()}, so {@code
   * 237.9} verified as {@code 237} and {@code 256} as byte {@code 0}.
   */
  private static long asLong(Object n) {
    if (!(n instanceof Long l)) {
      throw new IllegalArgumentException("expected integral JSON number, got " + n);
    }
    return l;
  }

  private static byte[] beU64(long v) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[7 - i] = (byte) (v >>> (8 * i));
    }
    return b;
  }

  private static byte[] concat(byte[] a, byte[] b) {
    // R5-S3-15: single allocation + two copies, no ByteArrayOutputStream.
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /**
   * R5-S3-14: a minimal open-addressed primitive {@code long} set for globally-unique lottery
   * indices — no per-index {@link Long} boxing. {@code 0L} is a legal lottery index, so it is
   * tracked separately via {@code hasZero}.
   */
  private static final class LongOpenHashSet {
    private long[] keys;
    private boolean[] used;
    private boolean hasZero;
    private int size;

    LongOpenHashSet(int expected) {
      int cap = 16;
      while (cap < expected * 2) {
        cap <<= 1;
      }
      keys = new long[cap];
      used = new boolean[cap];
    }

    /** Adds {@code v}; returns {@code false} if it was already present. */
    boolean add(long v) {
      if (v == 0L) {
        if (hasZero) {
          return false;
        }
        hasZero = true;
        size++;
        return true;
      }
      if (size + 1 > keys.length * 3 / 4) {
        resize();
      }
      int mask = keys.length - 1;
      int i = mix(v) & mask;
      while (used[i]) {
        if (keys[i] == v) {
          return false;
        }
        i = (i + 1) & mask;
      }
      used[i] = true;
      keys[i] = v;
      size++;
      return true;
    }

    private void resize() {
      long[] oldKeys = keys;
      boolean[] oldUsed = used;
      keys = new long[oldKeys.length * 2];
      used = new boolean[keys.length];
      size = hasZero ? 1 : 0;
      int mask = keys.length - 1;
      for (int k = 0; k < oldKeys.length; k++) {
        if (oldUsed[k]) {
          long v = oldKeys[k];
          int i = mix(v) & mask;
          while (used[i]) {
            i = (i + 1) & mask;
          }
          used[i] = true;
          keys[i] = v;
          size++;
        }
      }
    }

    private static int mix(long v) {
      long h = v ^ (v >>> 32);
      h *= 0x9E3779B97F4A7C15L;
      return (int) (h ^ (h >>> 32));
    }
  }
}
