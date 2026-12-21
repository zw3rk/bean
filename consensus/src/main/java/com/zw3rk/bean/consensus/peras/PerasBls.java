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
    for (byte[] publicKey : publicKeys) {
      if (!isValidPublicKey(publicKey)) {
        return false;
      }
    }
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
   * The deterministic batch challenge scalars for a transcript: {@code c_i = Blake2b-256(
   * transcript || u32BE(i) || sig_i || pk_i) mod r}, re-hashed while zero or one. The scalars
   * bind every signature to its own key and position in this certificate transcript, so swapping
   * two VRF outputs (or two vote signatures) between voters changes both linearized sums and
   * fails the pairing. They are never the constant scalar {@code 1}: a cancellation/rogue-key
   * contribution that sums to zero under unit scalars does not sum to zero under independently
   * hashed scalars except with negligible probability.
   */
  public static BigInteger[] challengeScalars(
      byte[] transcript, List<byte[]> signatures, List<byte[]> publicKeys) {
    Objects.requireNonNull(transcript, "transcript");
    Objects.requireNonNull(signatures, "signatures");
    Objects.requireNonNull(publicKeys, "publicKeys");
    if (signatures.size() != publicKeys.size() || signatures.isEmpty()) {
      throw new IllegalArgumentException("challenge scalars need equal non-empty lists");
    }
    BigInteger[] scalars = new BigInteger[signatures.size()];
    for (int i = 0; i < scalars.length; i++) {
      byte[] index = new byte[4];
      index[0] = (byte) (i >>> 24);
      index[1] = (byte) (i >>> 16);
      index[2] = (byte) (i >>> 8);
      index[3] = (byte) i;
      byte[] material = concat(transcript, index, signatures.get(i), publicKeys.get(i));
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

  /**
   * Batch-verify same-message signatures {@code sig_i} under keys {@code pk_i} with one linearized
   * MSM equation {@code e(Σ c_i·sig_i, g2) == e(H(message), Σ c_i·pk_i)}, where the {@code c_i}
   * are {@link #challengeScalars} over {@code transcript}. Every point is subgroup- and
   * infinity-checked before any MSM runs, and a linearized sum at infinity is refused.
   * {@code false} on any malformed input.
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
    for (int i = 0; i < publicKeys.size(); i++) {
      if (!isValidPublicKey(publicKeys.get(i)) || !isValidSignaturePoint(signatures.get(i))) {
        return false;
      }
    }
    BigInteger[] scalars = challengeScalars(transcript, signatures, publicKeys);
    byte[] linearizedKey = BlsVote.g2MultiScalarMul(scalars, publicKeys.toArray(new byte[0][]));
    byte[] linearizedSig = BlsVote.g1MultiScalarMul(scalars, signatures.toArray(new byte[0][]));
    if (isG2Infinity(linearizedKey) || isG1Infinity(linearizedSig)) {
      return false;
    }
    try {
      return BlsVote.verifyDemoVote(linearizedKey, message, linearizedSig);
    } catch (RuntimeException malformed) {
      return false;
    }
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
