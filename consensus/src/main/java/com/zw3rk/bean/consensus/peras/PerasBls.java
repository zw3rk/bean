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
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Objects;

/**
 * The Peras BLS12-381 MinSig facade: vote signatures, the 48-byte BLS VRF, proofs of possession,
 * and linearized G1/G2 MSM batch verification. Verified against upstream
 * ouroboros-consensus {@code Committee/Crypto/BLS.hs}, {@code Peras/Crypto/BLS.hs} and {@code
 * Peras/Voting/V1.hs} ({@code ledgerKeyScope = "PERAS/LEDGER"}).
 *
 * <p>cardano-base fixes the hash-to-curve DST internally (the IETF min-sig POP ciphersuite,
 * reached here as {@link BlsVote#signDemoVote} / {@link BlsVote#verifyDemoVote} with no blst
 * augmentation), so role separation is carried by exact ASCII message prefixes: {@code
 * "VOTE:PERAS/LEDGER:V0"}, {@code "VRF:PERAS/LEDGER:V0"} and {@code "POP:PERAS/LEDGER:V0"},
 * each prepended to the upstream 32-byte hash preimage. A Leios signature (DST {@code "Leios"}
 * with an augmentation, or a demo-wire signature over the unprefixed message) therefore never
 * verifies under any Peras role, and vice versa.
 *
 * <p>Every verify entry point first rejects non-subgroup points and the point at infinity
 * (length, compressed infinity flag, subgroup membership) and only then runs a pairing or an
 * MSM. Verify methods return {@code false} on malformed peer data and never throw for it; they
 * may still throw when no BLS backend is installed, which is a configuration error, not peer
 * data.
 *
 * <p>This facade is Peras-only: it shares the low-level {@code BlsVote} seam (the DEMO DST, the
 * prime-order group operations behind {@link BlsVote#g1MultiScalarMul} /
 * {@link BlsVote#g2MultiScalarMul}) with Leios and nothing semantic.
 */
public final class PerasBls {

  /** Ledger key scope for Peras committee keys (upstream {@code PERAS/LEDGER}). */
  public static final String KEY_SCOPE = "PERAS/LEDGER";

  public static final byte[] VOTE_PREFIX = "VOTE:PERAS/LEDGER:V0".getBytes(StandardCharsets.US_ASCII);
  public static final byte[] VRF_PREFIX = "VRF:PERAS/LEDGER:V0".getBytes(StandardCharsets.US_ASCII);
  public static final byte[] POP_PREFIX = "POP:PERAS/LEDGER:V0".getBytes(StandardCharsets.US_ASCII);

  /** The maximum value of {@link #signatureNatural}: {@code 2^256 - 1} (a Blake2b-256 output). */
  public static final BigInteger SIGNATURE_NATURAL_MAX =
      BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE);

  private static final int G1_COMPRESSED = BlsVote.SIGNATURE_SIZE;
  private static final int G2_COMPRESSED = BlsVote.PUBLIC_KEY_SIZE;
  private static final int HASH_LEN = 32;
  private static final int INFINITY_FLAG = 0x40;

  /** Thread-safe CSPRNG reused for fresh per-call batch challenge scalars (C-1). */
  private static final SecureRandom BATCH_RNG = new SecureRandom();

  private PerasBls() {}

  // ---- canonical hash preimages (upstream Peras/Crypto/BLS.hs) --------------------------------

  /** {@code Blake2b-256(round64BE || boostedBlockBytes)}; Origin contributes no bytes. */
  public static byte[] hashVoteSignature(PerasRoundNo roundNo, PerasBoostedBlock boostedBlock) {
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(boostedBlock, "boostedBlock");
    ByteArrayOutputStream out = new ByteArrayOutputStream(8 + 8 + 32);
    writeU64BE(out, roundNo.value());
    if (boostedBlock.point().isPresent()) {
      PerasBoostedBlock.Point point = boostedBlock.point().get();
      writeU64BE(out, point.slot());
      byte[] hash = point.hash();
      out.write(hash, 0, hash.length);
    }
    return Blake2b.hash256(out.toByteArray());
  }

  /** The signed vote message: {@code "VOTE:PERAS/LEDGER:V0" || hashVoteSignature}. */
  public static byte[] voteMessage(PerasRoundNo roundNo, PerasBoostedBlock boostedBlock) {
    return concat(VOTE_PREFIX, hashVoteSignature(roundNo, boostedBlock));
  }

  /**
   * {@code Blake2b-256(round64BE || epochNonceBytes)}; a neutral nonce contributes no bytes.
   * The epoch nonce is the Praos epoch nonce ({@code praosStateEpochNonce} upstream), never the
   * ledger-side {@code previousEpochNonce}.
   */
  public static byte[] hashVrfInput(PerasRoundNo roundNo, Nonce epochNonce) {
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(epochNonce, "epochNonce");
    byte[] nonceBytes = epochNonce.value();
    if (nonceBytes.length != 0 && nonceBytes.length != HASH_LEN) {
      throw new IllegalArgumentException(
          "Peras epoch nonce must be neutral or 32 bytes, got " + nonceBytes.length);
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(8 + nonceBytes.length);
    writeU64BE(out, roundNo.value());
    out.write(nonceBytes, 0, nonceBytes.length);
    return Blake2b.hash256(out.toByteArray());
  }

  /** The signed VRF message: {@code "VRF:PERAS/LEDGER:V0" || hashVrfInput}. */
  public static byte[] vrfMessage(PerasRoundNo roundNo, Nonce epochNonce) {
    return concat(VRF_PREFIX, hashVrfInput(roundNo, epochNonce));
  }

  /**
   * The signed POP message: {@code "POP:PERAS/LEDGER:V0" || poolIdHash28 || compressedPk96}
   * (upstream {@code createProofOfPossession}: the augmentation is the tag and the pool key hash,
   * the message is the compressed verification key).
   */
  public static byte[] popMessage(byte[] poolIdHash, byte[] publicKey) {
    Objects.requireNonNull(poolIdHash, "poolIdHash");
    Objects.requireNonNull(publicKey, "publicKey");
    if (poolIdHash.length != 28) {
      throw new IllegalArgumentException(
          "pool id hash must be 28 bytes, got " + poolIdHash.length);
    }
    if (publicKey.length != G2_COMPRESSED) {
      throw new IllegalArgumentException(
          "compressed G2 public key must be " + G2_COMPRESSED + " bytes, got " + publicKey.length);
    }
    return concat(POP_PREFIX, poolIdHash, publicKey);
  }

  // ---- point validity (always before any pairing or MSM) ---------------------------------------

  /** Whether {@code bytes} is the compressed G1 point at infinity. */
  public static boolean isG1Infinity(byte[] bytes) {
    return bytes != null && bytes.length == G1_COMPRESSED && (bytes[0] & INFINITY_FLAG) != 0;
  }

  /** Whether {@code bytes} is the compressed G2 point at infinity. */
  public static boolean isG2Infinity(byte[] bytes) {
    return bytes != null && bytes.length == G2_COMPRESSED && (bytes[0] & INFINITY_FLAG) != 0;
  }

  /**
   * Whether {@code signature} is a usable Peras signature point: 48 compressed bytes, in the
   * prime-order G1 subgroup, and not the identity.
   */
  public static boolean isValidSignaturePoint(byte[] signature) {
    if (signature == null || signature.length != G1_COMPRESSED || isG1Infinity(signature)) {
      return false;
    }
    return BlsVote.isSignaturePoint(signature);
  }

  /**
   * Whether {@code publicKey} is a usable Peras public key: 96 compressed bytes, in the
   * prime-order G2 subgroup, and not the identity.
   */
  public static boolean isValidPublicKey(byte[] publicKey) {
    if (publicKey == null || publicKey.length != G2_COMPRESSED || isG2Infinity(publicKey)) {
      return false;
    }
    return BlsVote.isPublicKeyPoint(publicKey);
  }

  // ---- vote signatures --------------------------------------------------------------------------

  /** {@code sign(sk, "VOTE:PERAS/LEDGER:V0" || hashVoteSignature(round, boosted))} (48-byte G1). */
  public static byte[] signVote(BigInteger secretKey, PerasRoundNo roundNo, PerasBoostedBlock boostedBlock) {
    return BlsVote.signDemoVote(secretKey, voteMessage(roundNo, boostedBlock));
  }

  /** The pairing check for {@link #signVote}; {@code false} on any malformed point. */
  public static boolean verifyVote(
      byte[] publicKey, PerasRoundNo roundNo, PerasBoostedBlock boostedBlock, byte[] signature) {
    if (!isValidPublicKey(publicKey) || !isValidSignaturePoint(signature)) {
      return false;
    }
    try {
      return BlsVote.verifyDemoVote(publicKey, voteMessage(roundNo, boostedBlock), signature);
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  // ---- VRF (48-byte BLS MinSig, never Ed25519-ECVRF) ---------------------------------------------

  /**
   * {@code sign(sk, "VRF:PERAS/LEDGER:V0" || hashVrfInput(round, epochNonce))}: the voter's
   * local-sortition output for one round.
   */
  public static byte[] signVrf(BigInteger secretKey, PerasRoundNo roundNo, Nonce epochNonce) {
    return BlsVote.signDemoVote(secretKey, vrfMessage(roundNo, epochNonce));
  }

  /** The pairing check for {@link #signVrf}; {@code false} on any malformed point. */
  public static boolean verifyVrf(
      byte[] publicKey, PerasRoundNo roundNo, Nonce epochNonce, byte[] signature) {
    return verifySignedMessage(publicKey, vrfMessage(roundNo, epochNonce), signature);
  }

  /** Verify a signature over an already-prefixed Peras message; {@code false} on malformed points. */
  public static boolean verifySignedMessage(byte[] publicKey, byte[] message, byte[] signature) {
    if (message == null || !isValidPublicKey(publicKey) || !isValidSignaturePoint(signature)) {
      return false;
    }
    try {
      return BlsVote.verifyDemoVote(publicKey, message, signature);
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  /**
   * The local-sortition natural of a VRF output (upstream {@code signatureNatural}):
   * {@code Blake2b-256(rawSignature48)} read as a big-endian natural.
   */
  public static BigInteger signatureNatural(byte[] vrfSignature48) {
    Objects.requireNonNull(vrfSignature48, "vrfSignature48");
    if (vrfSignature48.length != G1_COMPRESSED) {
      throw new IllegalArgumentException(
          "VRF signature must be " + G1_COMPRESSED + " bytes, got " + vrfSignature48.length);
    }
    return new BigInteger(1, Blake2b.hash256(vrfSignature48));
  }

  // ---- proof of possession -------------------------------------------------------------------------

  /** {@code sign(sk, "POP:PERAS/LEDGER:V0" || poolIdHash28 || pk96(sk))} (48-byte G1). */
  public static byte[] signPop(BigInteger secretKey, byte[] poolIdHash) {
    byte[] publicKey = BlsVote.publicKey(secretKey);
    return BlsVote.signDemoVote(secretKey, popMessage(poolIdHash, publicKey));
  }

  /** The pairing check for {@link #signPop} against a stated key; {@code false} on malformed points. */
  public static boolean verifyPop(byte[] publicKey, byte[] poolIdHash, byte[] proof) {
    if (poolIdHash == null || poolIdHash.length != 28 || !isValidPublicKey(publicKey)) {
      return false;
    }
    return verifySignedMessage(publicKey, popMessage(poolIdHash, publicKey), proof);
  }

  // ---- aggregation ----------------------------------------------------------------------------------

  /**
   * Aggregate same-message vote signatures by G1 addition. Throws {@link IllegalArgumentException}
   * on an empty list or a cancellation to the identity.
   */
  public static byte[] aggregateSignatures(List<byte[]> signatures) {
    Objects.requireNonNull(signatures, "signatures");
    if (signatures.isEmpty()) {
      throw new IllegalArgumentException("cannot aggregate an empty signature list");
    }
    byte[] aggregate = BlsVote.aggregateSignatures(signatures);
    if (aggregate == null) {
      throw new IllegalArgumentException("aggregate signature cancelled to the identity");
    }
    return aggregate;
  }

  /**
   * Aggregate public keys by G2 addition. Throws {@link IllegalArgumentException} on an empty
   * list or a cancellation to the identity. Rogue-key resistance for certificate verification
   * does not rest on this sum alone: committee keys are fixed by the ledger registration (whose
   * proof of possession the ledger checked), duplicate voter keys are refused by the certificate
   * verifier, and every key is subgroup-checked before it reaches this sum.
   */
  public static byte[] aggregatePublicKeys(List<byte[]> publicKeys) {
    Objects.requireNonNull(publicKeys, "publicKeys");
    if (publicKeys.isEmpty()) {
      throw new IllegalArgumentException("cannot aggregate an empty public-key list");
    }
    byte[] aggregate = BlsVote.aggregatePublicKeys(publicKeys);
    if (aggregate == null) {
      throw new IllegalArgumentException("aggregate public key cancelled to the identity");
    }
    return aggregate;
  }

  /** Verify an aggregate vote signature against the aggregate of {@code publicKeys}. */
  public static boolean verifyAggregateVote(
      List<byte[]> publicKeys,
      PerasRoundNo roundNo,
      PerasBoostedBlock boostedBlock,
      byte[] aggregateSignature) {
    if (publicKeys == null || publicKeys.isEmpty() || !isValidSignaturePoint(aggregateSignature)) {
      return false;
    }
    // No per-key pre-pass (M-3): aggregatePublicKeys folds through the single-arena validating
    // foldValidG2 pass, which uncompresses and subgroup-checks each key exactly once as it
    // consumes it (and refuses the identity / a cancelling sum).
    byte[] aggregateKey;
    try {
      aggregateKey = aggregatePublicKeys(publicKeys);
    } catch (RuntimeException malformed) {
      return false;
    }
    return verifySignedMessage(aggregateKey, voteMessage(roundNo, boostedBlock), aggregateSignature);
  }

  // ---- linearized MSM batch verification -------------------------------------------------------------

  /**
   * The deterministic batch challenge scalars for a transcript (retained for deterministic
   * testing/API; production batch verification in {@link #batchVerify} uses fresh CSPRNG scalars
   * instead). The <b>entire</b> batch is committed to first: {@code batchRoot = Blake2b-256(
   * "PERAS-BATCH-ROOT:V0" || u32BE(transcript.length) || transcript || u32BE(n) || pk_0 ||
   * sig_0 || ... || pk_{n-1} || sig_{n-1})}, then {@code c_i = Blake2b-256(batchRoot ||
   * u32BE(i)) mod r}, re-hashed while the result is zero or one. Because every {@code c_j}
   * derives from {@code batchRoot}, mutating any single {@code sig_i} (or {@code pk_i}) changes
   * <b>every</b> scalar simultaneously, so the scalars cannot be solved for independently
   * (no Wagner k-sum forgery against this deterministic derivation).
   */
  public static BigInteger[] challengeScalars(
      byte[] transcript, List<byte[]> signatures, List<byte[]> publicKeys) {
    Objects.requireNonNull(transcript, "transcript");
    Objects.requireNonNull(signatures, "signatures");
    Objects.requireNonNull(publicKeys, "publicKeys");
    if (signatures.size() != publicKeys.size() || signatures.isEmpty()) {
      throw new IllegalArgumentException("challenge scalars need equal non-empty lists");
    }
    byte[] batchRoot = batchRoot(transcript, signatures, publicKeys);
    BigInteger[] scalars = new BigInteger[signatures.size()];
    for (int i = 0; i < scalars.length; i++) {
      byte[] material = concat(batchRoot, u32BE(i));
      BigInteger scalar = BigInteger.ZERO;
      int attempt = 0;
      while (scalar.signum() == 0 || scalar.equals(BigInteger.ONE)) {
        byte[] attemptBytes =
            attempt == 0 ? material : concat(material, new byte[] {(byte) attempt});
        scalar = new BigInteger(1, Blake2b.hash256(attemptBytes)).mod(BlsVote.GROUP_ORDER);
        attempt++;
      }
      scalars[i] = scalar;
    }
    return scalars;
  }

  /** {@code Blake2b-256("PERAS-BATCH-ROOT:V0" || u32BE(transcript.length) || transcript ||
   * u32BE(n) || pk_0 || sig_0 || ...)} committing to the whole batch before any scalar. */
  private static byte[] batchRoot(
      byte[] transcript, List<byte[]> signatures, List<byte[]> publicKeys) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] domain = "PERAS-BATCH-ROOT:V0".getBytes(StandardCharsets.US_ASCII);
    out.write(domain, 0, domain.length);
    byte[] transcriptLen = u32BE(transcript.length);
    out.write(transcriptLen, 0, transcriptLen.length);
    out.write(transcript, 0, transcript.length);
    byte[] count = u32BE(signatures.size());
    out.write(count, 0, count.length);
    for (int i = 0; i < signatures.size(); i++) {
      byte[] pk = publicKeys.get(i);
      byte[] sig = signatures.get(i);
      out.write(pk, 0, pk.length);
      out.write(sig, 0, sig.length);
    }
    return Blake2b.hash256(out.toByteArray());
  }

  private static byte[] u32BE(int value) {
    return new byte[] {
      (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
    };
  }

  /**
   * Batch-verify same-message signatures {@code sig_i} under keys {@code pk_i} with one linearized
   * MSM equation {@code e(Σ c_i·sig_i, g2) == e(H(message), Σ c_i·pk_i)}.
   *
   * <p>The challenge scalars {@code c_i} are drawn <b>fresh per call</b> from a {@link
   * SecureRandom} in {@code [2, 2^128)} (Bellare–Garay–Rabin batch verification: unconditionally
   * sound with error {@code <= 2^-128} regardless of any offline grinding an adversary did before
   * presenting the batch). Deterministic scalars ({@link #challengeScalars}) are never used here:
   * predictable per-element scalars would let an adversary solve a Wagner k-sum over forged
   * outputs offline (C-1). The {@code transcript} argument is retained for API compatibility and
   * is only null-checked.
   *
   * <p>Point validation is deliberately <b>not</b> repeated here: the single-arena validating MSM
   * behind {@link BlsVote#g1MultiScalarMul} / {@link BlsVote#g2MultiScalarMul} uncompresses and
   * subgroup-checks every point (and refuses the identity) in the same pass that consumes it, so
   * a separate pre-pass would only decompress each point twice (M-3). A linearized sum that
   * cancels to the identity (null from the MSM) is refused. {@code false} on any malformed input.
   */
  public static boolean batchVerify(
      List<byte[]> publicKeys, byte[] message, List<byte[]> signatures, byte[] transcript) {
    if (publicKeys == null
        || signatures == null
        || message == null
        || transcript == null
        || publicKeys.isEmpty()
        || publicKeys.size() != signatures.size()) {
      return false;
    }
    BigInteger[] scalars = randomChallengeScalars(publicKeys.size());
    byte[] linearizedKey;
    byte[] linearizedSig;
    try {
      linearizedKey = BlsVote.g2MultiScalarMul(scalars, publicKeys.toArray(new byte[0][]));
      linearizedSig = BlsVote.g1MultiScalarMul(scalars, signatures.toArray(new byte[0][]));
    } catch (RuntimeException malformed) {
      return false;
    }
    if (linearizedKey == null
        || linearizedSig == null
        || isG2Infinity(linearizedKey)
        || isG1Infinity(linearizedSig)) {
      return false;
    }
    try {
      return BlsVote.verifyDemoVote(linearizedKey, message, linearizedSig);
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  /** Fresh per-call CSPRNG challenge scalars in {@code [2, 2^128)} (C-1). */
  private static BigInteger[] randomChallengeScalars(int count) {
    BigInteger[] scalars = new BigInteger[count];
    for (int i = 0; i < count; i++) {
      BigInteger scalar = new BigInteger(128, BATCH_RNG);
      while (scalar.compareTo(BigInteger.TWO) < 0) {
        scalar = new BigInteger(128, BATCH_RNG);
      }
      scalars[i] = scalar;
    }
    return scalars;
  }

  /** {@link #batchVerify} over the Peras VRF message for {@code (roundNo, epochNonce)}. */
  public static boolean batchVerifyVrf(
      List<byte[]> publicKeys,
      PerasRoundNo roundNo,
      Nonce epochNonce,
      List<byte[]> vrfSignatures,
      byte[] transcript) {
    return batchVerify(publicKeys, vrfMessage(roundNo, epochNonce), vrfSignatures, transcript);
  }

  /** {@link #batchVerify} over the Peras vote message for {@code (roundNo, boostedBlock)}. */
  public static boolean batchVerifyVotes(
      List<byte[]> publicKeys,
      PerasRoundNo roundNo,
      PerasBoostedBlock boostedBlock,
      List<byte[]> signatures,
      byte[] transcript) {
    return batchVerify(publicKeys, voteMessage(roundNo, boostedBlock), signatures, transcript);
  }

  // ---- internals ---------------------------------------------------------------------------------------

  private static void writeU64BE(ByteArrayOutputStream out, long value) {
    for (int shift = 56; shift >= 0; shift -= 8) {
      out.write((int) (value >>> shift) & 0xFF);
    }
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] part : parts) {
      total += part.length;
    }
    byte[] out = new byte[total];
    int offset = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, offset, part.length);
      offset += part.length;
    }
    return out;
  }
}
