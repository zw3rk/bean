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
package com.zw3rk.bean.crypto;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The <b>BLS signature scheme</b> Ouroboros Leios (CIP-0164) uses for committee votes and
 * aggregated certificates, behind a pluggable {@link Backend} — the same latched "crypto provider"
 * seam {@link Ed25519}, {@link Blake2b} and {@link Vrf} use.
 *
 * <p><b>Variant — min-sig.</b> Signatures live in <b>G1</b> (48-byte compressed) and public keys in
 * <b>G2</b> (96-byte compressed); the message is hashed to G1. This keeps the certificate's
 * aggregated signature small (48 bytes) — the size that matters when many votes aggregate — at the
 * cost of a larger per-pool registered key. Verification checks the pairing equality {@code e(H(m),
 * pk) == e(sig, g2)}.
 *
 * <p>Aggregation is the homomorphism that makes Leios certificates compact: a set of signatures
 * over the same message adds to one G1 point, and the corresponding keys add to one G2 point.
 *
 * <p><b>What lives here and what lives in the backend.</b> Everything in this type that needs no
 * curve arithmetic — the sizes, the {@link PopDst} tag selection, the seed/pool-id scalar
 * derivations, the Fait-Accompli index scalar — is implemented here in pure JVM, so the ledger and
 * consensus modules can decode, size-check and reason about Leios keys with no native library in
 * sight. Everything that touches BLS12-381 goes through {@link Backend}, whose only production
 * implementation is blst-backed and lives in the {@code crypto-ffi-sodium} module, as {@code
 * SodiumBlsVote}.
 *
 * <p>Before this split the whole scheme lived in {@code crypto-ffi-sodium} under <em>this</em>
 * package, which split-packaged the native leaf with {@code :crypto} and put a native-reaching type
 * outside the prefix the ADR-0008 consumer manifest scans (ADR-0008 deviation / ADR-0037
 * ADR8-DEV-1). The implementation now sits under {@code ….crypto.sodium} where the ADR puts it, and
 * the scheme's API sits here, where a pure-JVM consumer can name it.
 *
 * <p>Like {@link Vrf}, the default is a <em>discovery</em> rather than an implementation (there is
 * no pure-JVM BLS12-381 and rule 10 forbids hand-rolling one): the first curve operation resolves a
 * provider from the classpath with {@link ServiceLoader}. An explicit {@link #setBackend} before
 * first use pre-empts it, and after first use the backend is latched.
 *
 * <p>See {@code lode/research/leios/bls-vote.md}.
 */
public final class BlsVote {

  private BlsVote() {}

  /** Compressed G1 signature size (bytes). */
  public static final int SIGNATURE_SIZE = 48;

  /** Compressed G2 public-key size (bytes). */
  public static final int PUBLIC_KEY_SIZE = 96;

  /** The registered-key proof-of-possession size (bytes): one compressed G1 point. */
  public static final int POSSESSION_PROOF_SIZE = SIGNATURE_SIZE;

  /**
   * The uncompressed registered-key proof-of-possession size (bytes): {@code x ‖ y} over Fp,
   * big-endian. The rc-2026w49 ledger carries pool proofs this way (dijkstra.cddl {@code bls_key =
   * [bytes .size 192, bytes .size 96]}, cardano-ledger #6290); like the key, the message it proves
   * is still the 96-byte <em>compressed</em> key (cardano-base {@code
   * verKeyToCompressedByteString}).
   */
  public static final int UNCOMPRESSED_POSSESSION_PROOF_SIZE = 2 * SIGNATURE_SIZE;

  /**
   * Uncompressed G2 public-key size (bytes) — the W49 {@code bls_pubkey} (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>).
   */
  public static final int PUBLIC_KEY_SIZE_W49 = 192;

  /**
   * Uncompressed G1 proof-of-possession size (bytes) — the W49 {@code bls_possession_proof}
   * (#6290). The message is still the COMPRESSED key under the same PoP DST; only the signature
   * encoding is uncompressed.
   */
  public static final int POSSESSION_PROOF_SIZE_W49 = UNCOMPRESSED_POSSESSION_PROOF_SIZE;

  /**
   * Order of the prime-order subgroups (the BLS12-381 scalar field). Public because the backend
   * reduces secret scalars against exactly this modulus and a second copy of a consensus constant
   * is precisely the kind of drift this seam must not introduce.
   */
  public static final BigInteger GROUP_ORDER =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  /** Empty bytestring — the message of a Leios eligibility signature ({@code sigma_eid}). */
  private static final byte[] EMPTY = new byte[0];

  // ---- the backend seam -------------------------------------------------------------------

  /**
   * The BLS12-381 half of the scheme: every operation that needs curve arithmetic. Verification
   * methods must return {@code false} — never throw — on malformed input, because they judge data
   * that arrives from the chain and from the network.
   */
  public interface Backend {

    /** IETF {@code KeyGen} over {@code ikm}, yielding the canonical secret scalar. */
    BigInteger secretKeyFromIetfKeygen(byte[] ikm);

    /** The 96-byte compressed G2 public key for a secret key: {@code pk = sk · g2}. */
    byte[] publicKey(BigInteger secretKey);

    /**
     * Compress a 192-byte uncompressed G2 public key, checking subgroup membership. A backend
     * without curve arithmetic cannot answer.
     */
    default byte[] compressG2PublicKey(byte[] uncompressed) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G2 point");
    }

    /**
     * Serialize a 96-byte compressed G2 public key to its 192-byte uncompressed form. A backend
     * without curve arithmetic cannot answer.
     */
    default byte[] serializeG2PublicKey(byte[] compressed) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G2 point");
    }

    /** {@code sigma = sk · H_{"Leios"}(aug ‖ message)} (48-byte G1). */
    byte[] signLeios(BigInteger secretKey, byte[] aug, byte[] message);

    /** The pairing check for {@link #signLeios}. */
    boolean verifyLeios(byte[] publicKey, byte[] aug, byte[] message, byte[] signature);

    /** The demo-wire (magic-164 prototype) vote signature — IETF POP ciphersuite, no aug. */
    byte[] signDemoVote(BigInteger secretKey, byte[] message);

    /** The pairing check for {@link #signDemoVote}. */
    boolean verifyDemoVote(byte[] publicKey, byte[] message, byte[] signature);

    /**
     * Whether {@code signature} decodes as a signature: 48 compressed bytes naming a G1 point in
     * the prime-order subgroup (the identity included), with no pairing. A backend without curve
     * arithmetic cannot answer.
     */
    default boolean isSignaturePoint(byte[] signature) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G1 point");
    }

    /**
     * A {@link DemoVoteKeyring} over {@code publicKeys} and {@code message}. The default answers
     * every query with one {@link #verifyDemoVote} — correct, with no precomputation; a backend
     * with pairing primitives overrides it so one signature costs one pairing however many keys it
     * is compared against.
     */
    default DemoVoteKeyring demoVoteKeyring(List<byte[]> publicKeys, byte[] message) {
      List<byte[]> keys = List.copyOf(publicKeys);
      byte[] msg = message.clone();
      return signature -> {
        byte[] sig = signature.clone();
        return java.util.Optional.of(index -> verifyDemoVote(keys.get(index), msg, sig));
      };
    }

    /** cardano-base {@code createPossessionProofDSIGN} under an explicit PoP tag. */
    byte[] possessionProof(BigInteger secretKey, PopDst dst);

    /** cardano-base {@code verifyPossessionProofDSIGN} under an explicit PoP tag. */
    boolean verifyPossessionProof(byte[] publicKey, byte[] proof, PopDst dst);

    /**
     * Serialize a 48-byte compressed G1 point to its 96-byte uncompressed form. A backend without
     * curve arithmetic cannot answer.
     */
    default byte[] serializeG1Point(byte[] compressed) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G1 point");
    }

    /**
     * Compress a 96-byte uncompressed G1 point to its 48-byte compressed form, rejecting the point
     * at infinity and checking subgroup membership — the decode half of cardano-base's {@code
     * rawDecodeFixedSized} for {@code PossessionProofDSIGN} plus the check verification performs. A
     * backend without curve arithmetic cannot answer.
     */
    default byte[] compressG1Point(byte[] uncompressed) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G1 point");
    }

    /**
     * cardano-base {@code verifyPossessionProofDSIGN} over a 96-byte <em>uncompressed</em> proof
     * against the 96-byte <em>compressed</em> key — the rc-2026w49 wire form (the proof still signs
     * the compressed key bytes). A backend without curve arithmetic cannot answer.
     */
    default boolean verifyUncompressedPossessionProof(
        byte[] compressedPublicKey, byte[] uncompressedProof, PopDst dst) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G1 point");
    }

    /**
     * The 192-byte <b>uncompressed</b> G2 public key for a secret key (W49 {@code bls_pubkey}).
     * Default throws: a backend without uncompressed serialization cannot answer.
     */
    default byte[] publicKeyUncompressed(BigInteger secretKey) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot serialize an uncompressed BLS12-381 G2 key");
    }

    /**
     * The W49 proof of possession: {@code sk · H_DST(compressedKey96)} in G1, 96 bytes
     * <b>uncompressed</b> (cardano-ledger #6290: same message and DST as {@link
     * #possessionProof(BigInteger, PopDst)}, uncompressed signature encoding). Default throws.
     */
    default byte[] possessionProofUncompressed(BigInteger secretKey, PopDst dst) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot create an uncompressed BLS12-381 proof of possession");
    }

    /**
     * Verify a W49 proof of possession: {@code key} is the 192-byte uncompressed G2 key, {@code
     * proof} the 96-byte uncompressed G1 proof, both fully validated (on-curve, non-infinity,
     * subgroup) before the pairing. Returns {@code false} — never throws — on malformed input.
     * Default throws: a backend without uncompressed deserialization cannot answer.
     */
    default boolean verifyPossessionProofUncompressed(byte[] key, byte[] proof, PopDst dst) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot verify an uncompressed BLS12-381 proof of possession");
    }

    /**
     * The canonical 192-byte G2 encoding of an uncompressed W49 {@code bls_pubkey}: decode
     * (on-curve, non-infinity) then re-serialize, so non-canonical-but-decodable inputs map to
     * their point's bytes. Throws on undecodable input (malformed sizes throw in the facade, not
     * here). Default throws: a backend without uncompressed deserialization cannot answer.
     */
    default byte[] canonicalBlsPublicKeyW49(byte[] key) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot canonicalise an uncompressed BLS12-381 public key");
    }

    /**
     * The 96-byte compressed G2 encoding of an uncompressed W49 {@code bls_pubkey}: decode
     * (on-curve, non-infinity, subgroup) then compress, so the committee seats the same key form
     * the vote path verifies. Throws on undecodable input (malformed sizes throw in the facade, not
     * here). Default throws: a backend without uncompressed deserialization cannot answer.
     */
    default byte[] compressedBlsPublicKeyW49(byte[] key) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot compress an uncompressed BLS12-381 public key");
    }

    /** Reference {@code verify_cert_fa_pure}: the aggregate check under {@code Σ pk}. */
    boolean fastAggregateVerifyLeios(
        List<byte[]> publicKeys, byte[] eid, byte[] message, byte[] aggregateSignature);

    /** Reference {@code hash_sigs}: SHA-256 over the serialized eligibility signatures. */
    byte[] hashSigs(List<byte[]> sigmaEids);

    /** Reference {@code gen_cert_fa}: {@code {sigma_tilde_eid, sigma_tilde_m}}. */
    byte[][] genCertFa(List<byte[]> sigmaEids, List<byte[]> sigmaMs);

    /** Reference {@code verify_cert_fa}: both the eligibility and the message pairing. */
    boolean verifyCertFa(
        List<byte[]> allPublicKeys,
        List<byte[]> nonPersistentKeys,
        List<byte[]> nonPersistentSigmaEids,
        byte[] eid,
        byte[] ebHash,
        byte[] sigmaTildeM);

    /** Reference {@code make_pop}: the 96-byte CIP-0164 {@code mu1 ‖ mu2} proof. */
    byte[] makeLeiosPop(BigInteger secretKey, byte[] publicKey);

    /** Reference {@code check_pop}. */
    boolean verifyLeiosPop(byte[] publicKey, byte[] pop);

    /**
     * Whether {@code publicKey} decodes as a G2 public key: 96 compressed bytes naming a point in
     * the prime-order subgroup (the identity included), with no pairing. Callers that must refuse
     * the identity check its encoding themselves. Default throws: a backend without curve
     * arithmetic cannot answer.
     */
    default boolean isPublicKeyPoint(byte[] publicKey) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot decode a BLS12-381 G2 point");
    }

    /**
     * Validating multi-scalar multiplication over G1: {@code Σ scalars[i]·points[i]} (48-byte
     * compressed points in and out). Exact contract (M-1): <b>every</b> input point is
     * uncompressed and subgroup-checked and refused at the identity by the backend — an
     * off-subgroup, torsion, identity, undecodable, or wrong-length point throws (unchecked)
     * rather than being folded into the sum unchecked. Returns {@code null} when the sum cancels
     * to the identity point (never the compressed infinity encoding). Default throws: a backend
     * without curve arithmetic cannot answer.
     */
    default byte[] g1MultiScalarMul(BigInteger[] scalars, byte[][] points) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot compute a BLS12-381 G1 multi-scalar multiplication");
    }

    /**
     * Validating multi-scalar multiplication over G2: {@code Σ scalars[i]·points[i]} (96-byte
     * compressed points in and out). Same contract as {@link #g1MultiScalarMul}: every point
     * subgroup-checked and refused at the identity (throwing on violation), {@code null} iff the
     * sum cancels to the identity. Default throws: a backend without curve arithmetic cannot
     * answer.
     */
    default byte[] g2MultiScalarMul(BigInteger[] scalars, byte[][] points) {
      throw new UnsupportedOperationException(
          getClass().getName() + " cannot compute a BLS12-381 G2 multi-scalar multiplication");
    }

    /** Aggregate signatures by point addition in G1. */
    byte[] aggregateSignatures(List<byte[]> signatures);

    /** Aggregate public keys by point addition in G2. */
    byte[] aggregatePublicKeys(List<byte[]> publicKeys);
  }

  /** Installed backend; {@code null} until the first curve operation resolves one. */
  private static volatile Backend backend;

  /** Latch: set the first time a real backend serves a curve operation (see {@link Vrf}). */
  private static final AtomicBoolean blsUsed = new AtomicBoolean(false);

  /**
   * Install the BLS backend. Call once at startup, before any curve operation. Re-installing the
   * same implementation is an idempotent no-op; swapping to a different implementation after first
   * use throws {@link IllegalStateException} (the backend is latched) — a mid-run swap of the type
   * that judges committee votes and certificates is a consensus hazard, not a configuration knob.
   */
  public static synchronized void setBackend(Backend newBackend) {
    Objects.requireNonNull(newBackend, "backend must not be null");
    Backend current = backend;
    boolean relied = blsUsed.get() && current != null && !(current instanceof Unavailable);
    if (relied && newBackend.getClass() != current.getClass()) {
      throw new IllegalStateException(
          "BLS backend is latched after first use: install once at startup, before any vote or"
              + " certificate is signed or verified. Refusing to swap "
              + current.getClass().getName()
              + " for "
              + newBackend.getClass().getName()
              + " mid-run.");
    }
    backend = newBackend;
  }

  /** Reset to "not resolved" and release the latch. Package-private: tests only. */
  static void resetBackendForTesting() {
    backend = null;
    blsUsed.set(false);
  }

  /** The class name of the backend currently in force — for diagnostics and seam assertions. */
  public static String backendName() {
    return resolve().getClass().getName();
  }

  private static Backend use() {
    Backend b = resolve();
    if (!(b instanceof Unavailable) && !blsUsed.get()) {
      blsUsed.compareAndSet(false, true);
    }
    return b;
  }

  private static Backend resolve() {
    Backend b = backend;
    return b != null ? b : discover();
  }

  private static synchronized Backend discover() {
    Backend already = backend;
    if (already != null) {
      return already;
    }
    Backend found;
    try {
      found =
          ServiceLoader.load(Backend.class, BlsVote.class.getClassLoader())
              .findFirst()
              .orElseGet(() -> new Unavailable(null));
    } catch (Throwable t) {
      found = new Unavailable(t);
    }
    backend = found;
    return found;
  }

  /**
   * The backend in force when no provider could be resolved: every curve operation fails loudly.
   */
  private record Unavailable(Throwable cause) implements Backend {

    private IllegalStateException missing() {
      return new IllegalStateException(
          "no BLS12-381 backend is installed. The :crypto module is pure-JVM (ADR-0008) and has no"
              + " pairing implementation to fall back on; put the crypto-ffi-sodium module on"
              + " the classpath (its SodiumBlsVote registers itself as a ServiceLoader provider),"
              + " or install one explicitly with BlsVote.setBackend(...) before first use.",
          cause);
    }

    @Override
    public BigInteger secretKeyFromIetfKeygen(byte[] ikm) {
      throw missing();
    }

    @Override
    public byte[] publicKey(BigInteger secretKey) {
      throw missing();
    }

    @Override
    public byte[] signLeios(BigInteger secretKey, byte[] aug, byte[] message) {
      throw missing();
    }

    @Override
    public boolean verifyLeios(byte[] publicKey, byte[] aug, byte[] message, byte[] signature) {
      throw missing();
    }

    @Override
    public byte[] signDemoVote(BigInteger secretKey, byte[] message) {
      throw missing();
    }

    @Override
    public boolean verifyDemoVote(byte[] publicKey, byte[] message, byte[] signature) {
      throw missing();
    }

    @Override
    public boolean isSignaturePoint(byte[] signature) {
      throw missing();
    }

    @Override
    public byte[] possessionProof(BigInteger secretKey, PopDst dst) {
      throw missing();
    }

    @Override
    public boolean verifyPossessionProof(byte[] publicKey, byte[] proof, PopDst dst) {
      throw missing();
    }

    @Override
    public byte[] publicKeyUncompressed(BigInteger secretKey) {
      throw missing();
    }

    @Override
    public byte[] possessionProofUncompressed(BigInteger secretKey, PopDst dst) {
      throw missing();
    }

    @Override
    public boolean verifyPossessionProofUncompressed(byte[] key, byte[] proof, PopDst dst) {
      throw missing();
    }

    @Override
    public boolean fastAggregateVerifyLeios(
        List<byte[]> publicKeys, byte[] eid, byte[] message, byte[] aggregateSignature) {
      throw missing();
    }

    @Override
    public byte[] hashSigs(List<byte[]> sigmaEids) {
      throw missing();
    }

    @Override
    public byte[][] genCertFa(List<byte[]> sigmaEids, List<byte[]> sigmaMs) {
      throw missing();
    }

    @Override
    public boolean verifyCertFa(
        List<byte[]> allPublicKeys,
        List<byte[]> nonPersistentKeys,
        List<byte[]> nonPersistentSigmaEids,
        byte[] eid,
        byte[] ebHash,
        byte[] sigmaTildeM) {
      throw missing();
    }

    @Override
    public byte[] makeLeiosPop(BigInteger secretKey, byte[] publicKey) {
      throw missing();
    }

    @Override
    public boolean verifyLeiosPop(byte[] publicKey, byte[] pop) {
      throw missing();
    }

    @Override
    public boolean isPublicKeyPoint(byte[] publicKey) {
      throw missing();
    }

    @Override
    public byte[] g1MultiScalarMul(BigInteger[] scalars, byte[][] points) {
      throw missing();
    }

    @Override
    public byte[] g2MultiScalarMul(BigInteger[] scalars, byte[][] points) {
      throw missing();
    }

    @Override
    public byte[] aggregateSignatures(List<byte[]> signatures) {
      throw missing();
    }

    @Override
    public byte[] aggregatePublicKeys(List<byte[]> publicKeys) {
      throw missing();
    }
  }

  // ---- key derivation -----------------------------------------------------------------------

  /**
   * Derive a non-zero scalar secret key from a seed (Blake2b-256 of the seed, reduced mod the group
   * order). A convenience for tests + deterministic devnet keys; the production key generation must
   * follow the pinned IETF KeyGen. PIN-AT-BUILD.
   */
  public static BigInteger secretKeyFromSeed(byte[] seed) {
    BigInteger sk = new BigInteger(1, Blake2b.hash256(seed)).mod(GROUP_ORDER);
    return sk.signum() == 0 ? BigInteger.ONE : sk;
  }

  /**
   * Derive a production BLS secret scalar with the IETF {@code KeyGen} operation.
   *
   * <p>This delegates to blst's pinned HKDF-SHA256 implementation; it does not reimplement the
   * primitive. See {@code lode/research/mithril/bean-native-signer.md}.
   */
  public static BigInteger secretKeyFromIetfKeygen(byte[] ikm) {
    return use().secretKeyFromIetfKeygen(ikm);
  }

  /** The public key (96-byte compressed G2) for a secret key: {@code pk = sk · g2}. */
  public static byte[] publicKey(BigInteger secretKey) {
    return use().publicKey(secretKey);
  }

  /** Uncompressed G2 public-key size (bytes): {@code x ‖ y} over Fp2, big-endian. */
  public static final int UNCOMPRESSED_PUBLIC_KEY_SIZE = PUBLIC_KEY_SIZE_W49;

  /**
   * Compress a 192-byte uncompressed G2 public key to its 96-byte compressed form, checking
   * subgroup membership as cardano-base {@code blsUncompress} does. The rc-2026w49 ledger carries
   * pool keys uncompressed (dijkstra.cddl {@code bls_key = [bytes .size 192, bytes .size 96]},
   * cardano-ledger #6304); everything downstream of ingestion uses the compressed form. Throws
   * {@link IllegalArgumentException} on a non-point or off-subgroup input.
   */
  public static byte[] compressG2PublicKey(byte[] uncompressed) {
    return use().compressG2PublicKey(uncompressed);
  }

  /**
   * Serialize a 96-byte compressed G2 public key to its 192-byte uncompressed form ({@code x ‖ y}
   * over Fp2, big-endian) — the form the rc-2026w49 pool registration carries the key in. The proof
   * of possession still signs the 96-byte <em>compressed</em> key.
   */
  public static byte[] serializeG2PublicKey(byte[] compressed) {
    return use().serializeG2PublicKey(compressed);
  }

  // ---- Leios vote scheme (CIP-0164 §5; ouroboros-leios crypto-benchmarks.rs/src/bls_vote.rs) ----
  //
  // A vote signs under DST "Leios" with the election id (eid) as the hash-to-curve AUGMENTATION:
  //   sign(sk, eid, m) = sk · H_{"Leios"}(eid ‖ m)
  // A non-persistent vote is the pair (sigma_eid, sigma_m):
  //   sigma_eid = sign(sk, eid, "")        — the eligibility/sortition proof (gen_sigma_eid)
  //   sigma_m   = sign(sk, eid, eb_hash)   — the message signature (gen_sig)
  // A persistent committee member casts sigma_m alone. eb_hash is the hash of the RB header that
  // announces the EB (CIP-0164), not the EB body. Sigs are 48-byte G1 (min-sig); keys 96-byte G2.

  /**
   * The core Leios signature {@code sigma = sk · H_{"Leios"}(aug ‖ message)} (48-byte G1) — the
   * reference {@code bls_vote::sign(m, DST, aug=eid)}.
   */
  public static byte[] signLeios(BigInteger secretKey, byte[] aug, byte[] message) {
    return use().signLeios(secretKey, aug, message);
  }

  /**
   * Verify a Leios signature — the pairing equality {@code e(sig, g2) == e(H_{"Leios"}(aug ‖
   * message), pk)}. Both points are full-validated (encoding, on-curve, prime-order subgroup,
   * non-identity) before the pairing. Returns {@code false} (never throws) on malformed input.
   */
  public static boolean verifyLeios(
      byte[] publicKey, byte[] aug, byte[] message, byte[] signature) {
    return use().verifyLeios(publicKey, aug, message, signature);
  }

  /**
   * The eligibility / sortition signature {@code sigma_eid = sign(sk, eid, "")} (reference {@code
   * gen_sigma_eid}).
   */
  public static byte[] signEligibility(BigInteger secretKey, byte[] eid) {
    return signLeios(secretKey, eid, EMPTY);
  }

  /**
   * A vote's message signature {@code sigma_m = sign(sk, eid, eb_hash)} (reference {@code gen_sig})
   * — the whole signature of a <b>persistent</b> vote, and the second half of a non-persistent one.
   */
  public static byte[] signVoteMessage(BigInteger secretKey, byte[] eid, byte[] ebHash) {
    return signLeios(secretKey, eid, ebHash);
  }

  /**
   * A full <b>non-persistent</b> vote {@code (sigma_eid, sigma_m)} (reference {@code gen_vote}).
   */
  public static byte[][] genVote(BigInteger secretKey, byte[] eid, byte[] ebHash) {
    return new byte[][] {signEligibility(secretKey, eid), signVoteMessage(secretKey, eid, ebHash)};
  }

  /**
   * Verify a <b>persistent</b> vote: {@code sigma_m} over election {@code eid} and {@code ebHash}.
   */
  public static boolean verifyPersistentVote(
      byte[] publicKey, byte[] eid, byte[] ebHash, byte[] sigmaM) {
    return verifyLeios(publicKey, eid, ebHash, sigmaM);
  }

  /**
   * Verify a <b>non-persistent</b> vote (reference {@code verify_vote}): the eligibility signature
   * {@code sigma_eid} over {@code (eid, "")} AND the message signature {@code sigma_m} over {@code
   * (eid, ebHash)} — both must hold.
   */
  public static boolean verifyNonpersistentVote(
      byte[] publicKey, byte[] eid, byte[] ebHash, byte[] sigmaEid, byte[] sigmaM) {
    return verifyLeios(publicKey, eid, EMPTY, sigmaEid)
        && verifyLeios(publicKey, eid, ebHash, sigmaM);
  }

  // ---- Demo-wire prototype vote scheme (the LIVE Leios testnet, not the CIP) --------------------
  //
  // The deployed magic-164 prototype signs committee votes with cardano-base's
  // `BLS12381MinSigDSIGN`
  // under the IETF "POP" ciphersuite as the DST and NO augmentation. The vote key is NOT a
  // registered key: the prototype DERIVES each pool's signing key from its pool id (cold-key hash),
  // flagged "FIXME: REMOVE THIS" upstream. See lode/research/leios/testnet-wire.md §CONFIRMED.

  /** Standard Cardano pool ID (Blake2b-224 cold-key hash) length in bytes. */
  public static final int POOL_ID_SIZE = 28;

  /**
   * Derive a pool's <b>demo-wire</b> BLS voting secret key from its pool id (cold-key hash),
   * matching the prototype's {@code rawDeserialiseSignKeyDSIGN(poolId ‖ 0x00…)}: the 28-byte pool
   * id is zero-padded on the right to 32 bytes, read as a <b>big-endian</b> integer, and reduced
   * <b>mod the group order</b>. The zero scalar is rejected, as in cardano-base. <b>NOTE</b> this
   * key is derived from <em>public</em> data — the prototype's deliberate demo hack, not a secret;
   * the CIP end state uses a real registered key.
   */
  public static BigInteger demoVoteSecretKeyFromPoolId(byte[] poolId) {
    if (poolId == null || poolId.length != POOL_ID_SIZE) {
      throw new IllegalArgumentException(
          "pool id must be "
              + POOL_ID_SIZE
              + " bytes (Blake2b-224 cold-key hash), got "
              + (poolId == null ? "null" : poolId.length));
    }
    byte[] seed = new byte[32];
    System.arraycopy(poolId, 0, seed, 0, poolId.length); // high-order bytes; rest zero-padded
    BigInteger sk = new BigInteger(1, seed).mod(GROUP_ORDER);
    if (sk.signum() == 0) {
      throw new IllegalArgumentException("derived demo vote key is the zero scalar");
    }
    return sk;
  }

  /**
   * Sign a <b>demo-wire</b> committee vote: {@code sk · H_DST(message)} in G1 (48-byte compressed)
   * under the IETF min-sig POP ciphersuite, no augmentation.
   */
  public static byte[] signDemoVote(BigInteger secretKey, byte[] message) {
    return use().signDemoVote(secretKey, message);
  }

  /**
   * Whether {@code signature} decodes as a Leios vote signature the way upstream's decoder decodes
   * it (cardano-base {@code rawDecodeFixedSized @(SigDSIGN BLS12381MinSigDSIGN)}): 48 compressed
   * bytes, on the curve, in the prime-order subgroup. Rejects anything shorter, longer, off the
   * curve or outside the subgroup; costs one decompression and one subgroup check, no pairing.
   */
  public static boolean isSignaturePoint(byte[] signature) {
    return use().isSignaturePoint(signature);
  }

  /**
   * Verify a <b>demo-wire</b> committee vote — the pairing {@code e(sig, g2) == e(H_DST(message),
   * pk)}. Returns {@code false} (never throws) on malformed input.
   */
  public static boolean verifyDemoVote(byte[] publicKey, byte[] message, byte[] signature) {
    return use().verifyDemoVote(publicKey, message, signature);
  }

  /**
   * L-VFLOOD — a demo-vote verifier bound to ONE message and ONE ordered key list, for asking
   * "which of these keys signed this?" at the cost of a single verification rather than one per
   * key.
   *
   * <p>{@code prepare(sig).get().verifiesUnder(i)} answers exactly what {@code
   * verifyDemoVote(publicKeys[i], message, sig)} answers — the same pairing equation {@code e(sig,
   * g2) == e(H_DST(message), pk_i)}, the same point validation, {@code false} for a malformed key —
   * but {@code e(sig, g2)} is computed once per signature and each key's {@code e(H(m), pk_i)} once
   * per keyring. {@code prepare} returns empty when the signature is not a valid G1 subgroup point,
   * i.e. when no key could verify it. Not thread-safe: confine one keyring to one owner.
   */
  public interface DemoVoteKeyring {

    /** Prepare {@code signature} for comparison; empty when no key can verify it. */
    java.util.Optional<PreparedSignature> prepare(byte[] signature);

    /** A signature whose pairing value has been computed. */
    interface PreparedSignature {
      /** Whether the key at {@code index} verifies the prepared signature. */
      boolean verifiesUnder(int index);
    }
  }

  /** A {@link DemoVoteKeyring} over {@code publicKeys} (in order) and {@code message}. */
  public static DemoVoteKeyring demoVoteKeyring(List<byte[]> publicKeys, byte[] message) {
    return use().demoVoteKeyring(publicKeys, message);
  }

  // ---- Registered-key proof of possession (cardano-base DSIGNAggregatable) ----------------------
  //
  // Distinct from `makeLeiosPop`/`verifyLeiosPop` below, which implement the CIP-0164 reference
  // `make_pop`/`check_pop` (the 96-byte `mu1 ‖ mu2` pair under the "Leios" DST). What travels
  // on-chain in `pool_params.leios_key` — and what `mkLeiosCommittee` verifies before it will key a
  // committee seat — is cardano-base's single 48-byte compressed-G1 proof:
  //
  //   createPossessionProofDSIGN ctx sk = signDSIGN ctx (rawEncodeFixedSized vk) sk
  //   verifyPossessionProofDSIGN ctx vk pop = verifyDSIGN ctx vk (rawEncodeFixedSized vk) pop
  //
  // with `rawEncodeFixedSized vk` the 96-byte COMPRESSED G2 key. Only `ctx` — the
  // domain-separation tag — is in motion; see `PopDst` below.

  /**
   * The domain-separation tag a <b>proof of possession</b> is created and verified under.
   *
   * <p>cardano-base <a href="https://github.com/IntersectMBO/cardano-base/pull/695">#695</a> is a
   * domain-separation fix, not a cosmetic one: the pre-#695 code created and verified PoPs under
   * the <em>signing</em> ciphersuite DST (the removed {@code minSigPoPDST}), where
   * draft-irtf-cfrg-bls-signature-06 §4.2.3 mandates a distinct PoP ciphersuite. Every proof made
   * under one tag fails verification under the other, in both directions — there is no overlap
   * window.
   *
   * <p><b>#695 is still OPEN.</b> Flipping the tag changes the bytes bean puts on chain, so the
   * choice is a flag whose default is <em>today's</em> behaviour ({@link #SIGNING_SUITE}). The flip
   * at the respin is a one-line configuration change: {@code -Dcardano.bean.leios.pop.dst=pop}.
   * Flipping early would make bean register proofs the <em>current</em> network rejects, and judge
   * the current network's proofs invalid — the exact failure the flag exists to avoid.
   */
  public enum PopDst {
    /**
     * Pre-#695 (and today's magic-164): the min-sig <em>signing</em> ciphersuite DST, reused for
     * PoPs. cardano-base {@code 9c6078d9…} {@code Internal.hs} {@code minSigPoPDST}. Byte-identical
     * to the demo-wire vote DST, which is why {@code possessionProof} was originally just {@code
     * signDemoVote(sk, pk)}.
     */
    SIGNING_SUITE("BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"),

    /**
     * Post-#695: the dedicated PoP ciphersuite of draft-irtf-cfrg-bls-signature-06 §4.2.3. Leios is
     * the min-sig variant (signatures in G1, keys in G2), so upstream's {@code popDST} resolves to
     * the {@code G1} spelling — cardano-base {@code de557081…} {@code Internal.hs:255-259}.
     */
    POP_SUITE("BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_");

    private final byte[] dst;

    PopDst(String tag) {
      this.dst = tag.getBytes(StandardCharsets.US_ASCII);
    }

    /** The tag's ASCII bytes, as passed to hash-to-curve. <b>Returns a copy.</b> */
    public byte[] tag() {
      return dst.clone();
    }
  }

  /**
   * The system property selecting the PoP domain-separation tag: {@code sig} (default, pre-#695) or
   * {@code pop} (post-#695). Anything else is a hard error rather than a silent fallback — a typo
   * here decides whether our registrations are accepted, and the failure is otherwise invisible
   * until a seat sits keyless on chain.
   */
  public static final String POP_DST_PROPERTY = "cardano.bean.leios.pop.dst";

  /**
   * Parse the {@link #POP_DST_PROPERTY} value; {@code null}/empty selects the current default.
   *
   * <p>Public because the generation-driven resolution lives one module up ({@code
   * com.zw3rk.bean.consensus.leios.LeiosPopDst} — this module cannot see the Leios prototype
   * generation, and should not): the operator override is parsed here, the generation default is
   * chosen there.
   */
  public static PopDst resolvePopDst(String value) {
    if (value == null || value.isBlank()) {
      return PopDst.SIGNING_SUITE;
    }
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "sig", "signing", "bls_sig" -> PopDst.SIGNING_SUITE;
      case "pop", "bls_pop" -> PopDst.POP_SUITE;
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + POP_DST_PROPERTY
                  + " must be \"sig\" (pre-cardano-base#695, the default) or \"pop\""
                  + " (post-#695), but was \""
                  + value
                  + "\"");
    };
  }

  /**
   * The <b>registered-key</b> proof of possession for {@code secretKey} under an explicit PoP tag:
   * {@code sk · H_DST(pk96)} in G1, 48 bytes compressed. This is cardano-base's {@code
   * createPossessionProofDSIGN}, i.e. the exact value a pool registers.
   *
   * <p>NOT {@link #makeLeiosPop}, which is the 96-byte CIP-0164 {@code mu1 ‖ mu2} form.
   *
   * <p><b>Not generation-aware</b> (L-POPDST): this module cannot see the Leios prototype. No
   * production path may pass a hard-coded tag; route through {@code
   * LeiosPopDst.forPrototype(LeiosPrototype.active())} with an explicit tag. The explicit tag also
   * lets both arms of the #695 flip be tested against fixed vectors without touching global state.
   */
  public static byte[] possessionProof(BigInteger secretKey, PopDst dst) {
    return use().possessionProof(secretKey, dst);
  }

  /**
   * Verify a <b>registered-key</b> proof of possession under an explicit PoP tag — cardano-base's
   * {@code verifyPossessionProofDSIGN}. Returns {@code false} (never throws) on malformed input,
   * so one bad registration cannot take a committee down — the upstream {@code mkLeiosCommittee}
   * contract, which drops such a seat to keyless.
   */
  public static boolean verifyPossessionProof(byte[] publicKey, byte[] proof, PopDst dst) {
    if (publicKey == null
        || proof == null
        || publicKey.length != PUBLIC_KEY_SIZE
        || proof.length != POSSESSION_PROOF_SIZE) {
      return false;
    }
    return use().verifyPossessionProof(publicKey, proof, dst);
  }

  /**
   * Serialize a 48-byte compressed G1 point to its 96-byte uncompressed form ({@code x ‖ y} over
   * Fp, big-endian) — the form the rc-2026w49 pool registration carries the proof of possession in.
   * The message the proof signs stays the 96-byte <em>compressed</em> key.
   */
  public static byte[] serializeG1Point(byte[] compressed) {
    Objects.requireNonNull(compressed, "compressed");
    if (compressed.length != SIGNATURE_SIZE) {
      throw new IllegalArgumentException(
          "G1 point must be " + SIGNATURE_SIZE + " bytes, got " + compressed.length);
    }
    return use().serializeG1Point(compressed.clone());
  }

  /**
   * Compress a 96-byte uncompressed G1 point to its 48-byte compressed form, rejecting the point at
   * infinity and checking subgroup membership.
   */
  public static byte[] compressG1Point(byte[] uncompressed) {
    Objects.requireNonNull(uncompressed, "uncompressed");
    if (uncompressed.length != UNCOMPRESSED_POSSESSION_PROOF_SIZE) {
      throw new IllegalArgumentException(
          "uncompressed G1 point must be "
              + UNCOMPRESSED_POSSESSION_PROOF_SIZE
              + " bytes, got "
              + uncompressed.length);
    }
    return use().compressG1Point(uncompressed.clone());
  }

  /**
   * Verify a 96-byte <em>uncompressed</em> proof of possession against the 96-byte
   * <em>compressed</em> key under an explicit PoP tag — the rc-2026w49 wire form. Returns {@code
   * false} (never throws) on malformed input.
   */
  public static boolean verifyUncompressedPossessionProof(
      byte[] compressedPublicKey, byte[] uncompressedProof, PopDst dst) {
    if (compressedPublicKey == null
        || uncompressedProof == null
        || compressedPublicKey.length != PUBLIC_KEY_SIZE
        || uncompressedProof.length != UNCOMPRESSED_POSSESSION_PROOF_SIZE) {
      return false;
    }
    return use()
        .verifyUncompressedPossessionProof(
            compressedPublicKey.clone(), uncompressedProof.clone(), dst);
  }

  /**
   * The 192-byte <b>uncompressed</b> G2 public key for {@code secretKey} — the W49 {@code
   * bls_pubkey} (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>).
   */
  public static byte[] publicKeyW49(BigInteger secretKey) {
    return use().publicKeyUncompressed(secretKey);
  }

  /**
   * The W49 proof of possession for {@code secretKey} under an explicit PoP tag: {@code sk ·
   * H_DST(compressedKey96)} in G1, 96 bytes uncompressed. Same message and DST as {@link
   * #possessionProof(BigInteger, PopDst)}; only the signature encoding is uncompressed.
   */
  public static byte[] possessionProofW49(BigInteger secretKey, PopDst dst) {
    return use().possessionProofUncompressed(secretKey, dst);
  }

  /**
   * Verify a W49 proof of possession under an explicit PoP tag: {@code key} is the 192-byte
   * uncompressed G2 key, {@code proof} the 96-byte uncompressed G1 proof. Returns {@code false}
   * (never throws) on malformed input, so one bad registration cannot take a committee down.
   */
  public static boolean verifyPossessionProofW49(byte[] key, byte[] proof, PopDst dst) {
    if (key == null
        || proof == null
        || key.length != PUBLIC_KEY_SIZE_W49
        || proof.length != POSSESSION_PROOF_SIZE_W49) {
      return false;
    }
    // One convention, both generations: malformed input is false; a backend problem throws (no
    // backend installed, or a backend without the uncompressed arm). The ledger rule decides what
    // a missing W49 arm means (fail-open, logged once), and boot probes the round trip first, so
    // production never reaches the throw.
    return use().verifyPossessionProofUncompressed(key, proof, dst);
  }

  /**
   * The canonical 192-byte G2 encoding of an uncompressed W49 {@code bls_pubkey} (decode then
   * re-serialize). The duplicate-key rule hashes this, never the wire bytes. Throws (never false)
   * on undecodable input and on a backend without the uncompressed arm.
   */
  public static byte[] canonicalPublicKeyW49(byte[] key) {
    if (key == null || key.length != PUBLIC_KEY_SIZE_W49) {
      throw new IllegalArgumentException(
          "W49 bls_pubkey must be 192 bytes but found " + (key == null ? "null" : key.length));
    }
    return use().canonicalBlsPublicKeyW49(key);
  }

  /**
   * The 96-byte compressed G2 encoding of an uncompressed W49 {@code bls_pubkey} — the form a
   * committee seat carries (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a> seats the registered
   * key, and the vote path verifies 96-byte keys). Fully validating (on-curve, non-infinity,
   * subgroup); throws (never a partial key) on undecodable input and on a backend without the
   * uncompressed arm.
   */
  public static byte[] compressedPublicKeyW49(byte[] key) {
    if (key == null || key.length != PUBLIC_KEY_SIZE_W49) {
      throw new IllegalArgumentException(
          "W49 bls_pubkey must be 192 bytes but found " + (key == null ? "null" : key.length));
    }
    return use().compressedBlsPublicKeyW49(key);
  }

  /**
   * Verify a certificate's aggregated message signature {@code Σ sigma_m} under the aggregate of
   * the signers' public keys over {@code (eid, message)} — the reference {@code
   * verify_cert_fa_pure}. Returns {@code false} on malformed input or an empty key set.
   */
  public static boolean fastAggregateVerifyLeios(
      List<byte[]> publicKeys, byte[] eid, byte[] message, byte[] aggregateSignature) {
    if (publicKeys.isEmpty()) {
      return false;
    }
    return use().fastAggregateVerifyLeios(publicKeys, eid, message, aggregateSignature);
  }

  // ---- Fait-Accompli certificate aggregation (reference gen_cert_fa / verify_cert_fa) -----------
  //
  // A certificate over a mixed committee carries TWO logical signatures, but only one on the wire:
  //   sigma_tilde_m   = Σ sigma_m_i           — plain G1 sum over ALL signers' message sigs
  //                                             (= the CDDL `aggregated_vote_sig`, stored).
  //   sigma_tilde_eid = Σ (h_i · sigma_eid_i) — rogue-key-hardened sum over the NON-persistent
  //                                             voters' eligibility sigs; NOT stored — the verifier
  //                                             rebuilds it from the per-pool sigma_eids.
  // The per-signer scalar h_i = hashIndex(i, hashSigs(sigma_eids)) binds each contribution to the
  // exact multiset of eligibility sigs, so an attacker cannot substitute a rogue (key, sig) pair.
  // The non-persistent voters MUST be processed in the same canonical order on both sides.

  /**
   * {@code h = SHA256(‖ serialize(sigma_eid_i))} over the non-persistent eligibility signatures, in
   * the given order (reference {@code hash_sigs(sigma_eids, &[])}). Each signature is hashed in its
   * <b>96-byte uncompressed</b> form, the form blst-rust's {@code Signature::serialize()} produces
   * — not the 48-byte compressed wire bytes. Needs the curve (the serialization is blst's), so it
   * goes through the backend.
   */
  public static byte[] hashSigs(List<byte[]> sigmaEids) {
    return use().hashSigs(sigmaEids);
  }

  /**
   * The per-signer scalar {@code h_i = SHA256(h ‖ i_le4)} (reference {@code hash_index}). The index
   * is 4 bytes <b>little-endian</b> ({@code i32::to_ne_bytes} on x86_64/aarch64). The 32 SHA-256
   * bytes are blst's scalar, read <b>little-endian</b> by {@code blst_p{1,2}_mult}; we return its
   * integer value reduced {@code mod r}. Pure arithmetic — no curve operation, so no backend.
   */
  private static final ThreadLocal<MessageDigest> SHA256 =
      ThreadLocal.withInitial(BlsVote::newSha256);

  public static BigInteger hashIndexScalar(int index, byte[] h) {
    MessageDigest md = SHA256.get();
    md.reset();
    md.update(h, 0, h.length);
    // The index is 4 bytes little-endian (i32::to_ne_bytes on x86_64/aarch64), matching the layout
    // above: digest over h || index-le32.
    md.update((byte) index);
    md.update((byte) (index >>> 8));
    md.update((byte) (index >>> 16));
    md.update((byte) (index >>> 24));
    byte[] out = md.digest();
    // blst reads the 32 bytes little-endian; reverse to big-endian for BigInteger, then reduce.
    for (int l = 0, r = out.length - 1; l < r; l++, r--) {
      byte tmp = out[l];
      out[l] = out[r];
      out[r] = tmp;
    }
    return new BigInteger(1, out).mod(GROUP_ORDER);
  }

  /** SHA-256, the digest {@link #hashIndexScalar} is defined over. */
  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // JDK guarantees it
    }
  }

  /**
   * Build a Fait-Accompli certificate's two aggregate signatures (reference {@code gen_cert_fa}):
   * {@code {sigma_tilde_eid, sigma_tilde_m}}. Only {@code sigma_tilde_m} (index 1) goes on the
   * wire; {@code sigma_tilde_eid} (index 0) is returned for testing/symmetry.
   */
  public static byte[][] genCertFa(List<byte[]> sigmaEids, List<byte[]> sigmaMs) {
    return use().genCertFa(sigmaEids, sigmaMs);
  }

  /**
   * Verify a Fait-Accompli certificate (reference {@code verify_cert_fa}). Both pairings must hold:
   *
   * <ol>
   *   <li><b>eligibility:</b> the recomputed {@code sigma_tilde_eid = Σ h_i·sigma_eid_i} verifies
   *       over {@code (eid, "")} under {@code pk1 = Σ h_i·pk_i};
   *   <li><b>message:</b> {@code sigma_tilde_m} verifies over {@code (eid, eb)} under {@code Σ pk}.
   * </ol>
   *
   * @param allPublicKeys every signer's key (persistent + non-persistent), in any order
   * @param nonPersistentKeys the non-persistent voters' keys, in the SAME canonical order as {@code
   *     nonPersistentSigmaEids}
   * @param nonPersistentSigmaEids the non-persistent voters' eligibility sigs, canonical order
   * @param eid the election id (the signatures' augmentation)
   * @param ebHash the endorser-block hash the certificate certifies
   * @param sigmaTildeM the wire {@code aggregated_vote_sig}
   * @return {@code false} (never throws) on any malformed point or empty key set
   */
  public static boolean verifyCertFa(
      List<byte[]> allPublicKeys,
      List<byte[]> nonPersistentKeys,
      List<byte[]> nonPersistentSigmaEids,
      byte[] eid,
      byte[] ebHash,
      byte[] sigmaTildeM) {
    if (allPublicKeys.isEmpty()
        || nonPersistentKeys.isEmpty()
        || nonPersistentKeys.size() != nonPersistentSigmaEids.size()) {
      return false;
    }
    return use()
        .verifyCertFa(
            allPublicKeys, nonPersistentKeys, nonPersistentSigmaEids, eid, ebHash, sigmaTildeM);
  }

  // ---- Proof of possession (reference make_pop / check_pop) -------------------------------------

  /**
   * The Leios proof of possession {@code mu1 ‖ mu2} (96 bytes; reference {@code make_pop}): {@code
   * mu1 = sign(sk, pk.serialize()[192B], aug="PoP")} binds the key to itself, {@code mu2 = sign(sk,
   * "", aug="")} proves knowledge of {@code sk}.
   */
  public static byte[] makeLeiosPop(BigInteger secretKey, byte[] publicKey) {
    return use().makeLeiosPop(secretKey, publicKey);
  }

  /**
   * Verify a Leios proof of possession (reference {@code check_pop}): both {@code mu1} (over the
   * 192-byte serialized key, aug {@code "PoP"}) and {@code mu2} (over empty, aug empty) must verify
   * under {@code publicKey}. Returns {@code false} (never throws) on malformed input — registration
   * data reaches it from the chain, where a decode that yields no proof is a rejected registration,
   * not a crashed caller.
   */
  public static boolean verifyLeiosPop(byte[] publicKey, byte[] pop) {
    if (publicKey == null
        || pop == null
        || publicKey.length != PUBLIC_KEY_SIZE
        || pop.length != 2 * SIGNATURE_SIZE) {
      return false;
    }
    return use().verifyLeiosPop(publicKey, pop);
  }

  /**
   * Whether {@code publicKey} is a 96-byte compressed G2 point in the prime-order subgroup (the
   * identity included). No pairing. A backend without curve arithmetic cannot answer.
   */
  public static boolean isPublicKeyPoint(byte[] publicKey) {
    return use().isPublicKeyPoint(publicKey);
  }

  /**
   * Validating multi-scalar multiplication over G1, {@code Σ scalars[i]·points[i]}: the arrays
   * must have equal non-zero length, every scalar is reduced mod the group order by the backend,
   * and <b>every point is subgroup-checked and refused at the identity</b> (an invalid point
   * throws unchecked). Returns the 48-byte compressed point, or {@code null} when the sum
   * cancels to the identity (M-1 contract; never the compressed infinity encoding).
   */
  public static byte[] g1MultiScalarMul(BigInteger[] scalars, byte[][] points) {
    Objects.requireNonNull(scalars, "scalars");
    Objects.requireNonNull(points, "points");
    if (scalars.length == 0 || scalars.length != points.length) {
      throw new IllegalArgumentException(
          "G1 multi-scalar multiplication needs equal non-zero scalar/point counts");
    }
    return use().g1MultiScalarMul(scalars, points);
  }

  /**
   * Validating multi-scalar multiplication over G2, {@code Σ scalars[i]·points[i]}: same
   * contract as {@link #g1MultiScalarMul} (equal non-zero lengths, every point subgroup-checked
   * and refused at the identity, scalars reduced mod the group order). Returns the 96-byte
   * compressed point, or {@code null} when the sum cancels to the identity (M-1).
   */
  public static byte[] g2MultiScalarMul(BigInteger[] scalars, byte[][] points) {
    Objects.requireNonNull(scalars, "scalars");
    Objects.requireNonNull(points, "points");
    if (scalars.length == 0 || scalars.length != points.length) {
      throw new IllegalArgumentException(
          "G2 multi-scalar multiplication needs equal non-zero scalar/point counts");
    }
    return use().g2MultiScalarMul(scalars, points);
  }

  /** Aggregate signatures (same message) by point addition in G1. The list must be non-empty. */
  public static byte[] aggregateSignatures(List<byte[]> signatures) {
    return use().aggregateSignatures(signatures);
  }

  /** Aggregate public keys by point addition in G2. The list must be non-empty. */
  public static byte[] aggregatePublicKeys(List<byte[]> publicKeys) {
    return use().aggregatePublicKeys(publicKeys);
  }
}
