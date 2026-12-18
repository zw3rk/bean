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
package com.zw3rk.bean.node.wallet;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes;
import com.zw3rk.bean.crypto.pq.LavVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.crypto.pq.PqObject;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.node.Bech32Support;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.digests.Blake2bDigest;

/**
 * Post-quantum key generation, storage, address derivation, transaction signing and operational
 * certificate issuance for {@code bean-wallet}, interoperable with Blink Labs {@code bursa}
 * (pq-prototype). Keys are CIP-0206 {@link PqObject}s carried in cardano-cli TextEnvelope JSON
 * files whose types carry bursa's {@code _EXPERIMENTAL} suffixes: signing files hold the raw seed
 * (or, for KES, the CBOR array {@code [period, data]}), verification files hold the public key
 * object (or, for KES, the raw 32-byte root key).
 *
 * <p>Credentials are Blake2b-224 of the whole public key object, exactly as bursa's {@code
 * PQVerificationKeyHash} — addresses keep their usual CIP-0019 shapes. Deterministic derivation
 * from BIP39 entropy follows bursa/CIP-3 (Icarus): {@code root = PBKDF2-HMAC-SHA512("", entropy,
 * 4096, 96)} with Ed25519-BIP32 clamping, then {@code seed = BLAKE2b-512(key=root[0:64],
 * "bursa-pq-v1" || 0x00 || role || 0x00 || account BE32 || index BE32)[:seedSize]}.
 */
public final class PqWalletKeys {

  private PqWalletKeys() {}

  private static final HexFormat HEX = HexFormat.of();
  private static final SecureRandom RANDOM = new SecureRandom();

  public static final String KIND_PAYMENT = "payment";
  public static final String KIND_STAKE = "stake";
  public static final String KIND_COLD = "cold";
  public static final String KIND_VOTE = "vote";

  // ---- algorithm names ---------------------------------------------------

  /** Parse a CLI algorithm name: a signature scheme, {@code lav}, or a Sum6KES variant. */
  static PqAlgId parseAlg(String name) {
    return switch (name.trim().toLowerCase(Locale.ROOT)) {
      case "ml-dsa-44" -> PqAlgId.ML_DSA_44;
      case "ml-dsa-65" -> PqAlgId.ML_DSA_65;
      case "ml-dsa-87" -> PqAlgId.ML_DSA_87;
      case "slh-dsa-sha2-128s" -> PqAlgId.SLH_DSA_SHA2_128S;
      case "fn-dsa-512" -> PqAlgId.FN_DSA_512;
      case "lav", "lav-128-fs" -> PqAlgId.LAV_128_FS;
      case "sum6-kes", "sum6-kes-fn-dsa-512" -> PqAlgId.SUM6_KES_FN_DSA_512;
      case "hashed-compact-sum6-kes", "hashed-compact-sum6-kes-fn-dsa-512" ->
          PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512;
      case "hashed-compact-sum6-kes-ml-dsa-44" -> PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44;
      default ->
          throw new IllegalArgumentException(
              "unknown post-quantum algorithm: "
                  + name
                  + " (want ml-dsa-44|ml-dsa-65|ml-dsa-87|slh-dsa-sha2-128s|fn-dsa-512|lav|"
                  + "sum6-kes-fn-dsa-512|hashed-compact-sum6-kes-fn-dsa-512)");
    };
  }

  /** The CLI name {@link #parseAlg} accepts for an algorithm. */
  static String algCliName(PqAlgId alg) {
    return switch (alg) {
      case ML_DSA_44 -> "ml-dsa-44";
      case ML_DSA_65 -> "ml-dsa-65";
      case ML_DSA_87 -> "ml-dsa-87";
      case SLH_DSA_SHA2_128S -> "slh-dsa-sha2-128s";
      case FN_DSA_512 -> "fn-dsa-512";
      case LAV_128_FS -> "lav";
      case SUM6_KES_FN_DSA_512 -> "sum6-kes-fn-dsa-512";
      case HASHED_COMPACT_SUM6_KES_FN_DSA_512 -> "hashed-compact-sum6-kes-fn-dsa-512";
      case HASHED_COMPACT_SUM6_KES_ML_DSA_44 -> "hashed-compact-sum6-kes-ml-dsa-44";
      case FN_DSA_512_VOTE_LIST -> "fn-dsa-512-vote-list";
    };
  }

  static boolean isSignatureAlg(PqAlgId alg) {
    return alg == PqAlgId.ML_DSA_44
        || alg == PqAlgId.ML_DSA_65
        || alg == PqAlgId.ML_DSA_87
        || alg == PqAlgId.SLH_DSA_SHA2_128S
        || alg == PqAlgId.FN_DSA_512;
  }

  static boolean isKesAlg(PqAlgId alg) {
    return PqSum6Kes.Variant.ofAlg(alg) != null;
  }

  /** Seed size for any supported scheme (32 bytes except SLH-DSA's 48). */
  static int seedSize(PqAlgId alg) {
    if (isSignatureAlg(alg)) {
      return PqSignatures.seedSize(alg);
    }
    if (alg == PqAlgId.LAV_128_FS
        || alg == PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44
        || isKesAlg(alg)) {
      return 32;
    }
    throw new IllegalArgumentException(alg.displayName() + " takes no seed");
  }

  static byte[] randomSeed(PqAlgId alg) {
    byte[] seed = new byte[seedSize(alg)];
    RANDOM.nextBytes(seed);
    return seed;
  }

  private static void checkSeed(PqAlgId alg, byte[] seed) {
    int want = seedSize(alg);
    if (seed.length != want) {
      throw new IllegalArgumentException(
          algCliName(alg) + " seed must be " + want + " bytes, got " + seed.length);
    }
  }

  // ---- deterministic derivation from BIP39 entropy (bursa/CIP-3) ----------

  /** The bursa derivation domain separator. */
  private static final byte[] DERIVATION_DOMAIN = "bursa-pq-v1".getBytes(StandardCharsets.UTF_8);

  /**
   * The CIP-3 Icarus root private key (64 bytes of {@code kL || kR}) for {@code entropy} with an
   * empty password: PBKDF2-HMAC-SHA512("", entropy, 4096, 96) with Ed25519-BIP32 clamping of {@code
   * kL}. This is bursa's {@code bip32.FromBip39Entropy(entropy, nil)} — the same root its mnemonic
   * path derives (the mnemonic words themselves only encode this entropy).
   */
  static byte[] rootPrivateKey(byte[] entropy) {
    return rootPrivateKey(entropy, new byte[0]);
  }

  /**
   * The CIP-3 Icarus root private key for {@code entropy} under an explicit password (bursa's
   * {@code FromBip39Entropy(entropy, password)}; bursa passes the mnemonic password bytes as-is).
   */
  static byte[] rootPrivateKey(byte[] entropy, byte[] password) {
    byte[] master = pbkdf2HmacSha512(password, entropy, 4096, 96);
    master[0] &= (byte) 0xF8;
    master[31] &= (byte) 0x1F;
    master[31] |= (byte) 0x40;
    return Arrays.copyOf(master, 64);
  }

  /** PBKDF2-HMAC-SHA512 written out so an empty password needs no provider quirk. */
  private static byte[] pbkdf2HmacSha512(byte[] password, byte[] salt, int iterations, int dkLen) {
    try {
      // HMAC zero-pads keys shorter than the 128-byte block size, so an empty
      // password is exactly a 128-byte all-zero key.
      byte[] key = password.length == 0 ? new byte[128] : password;
      Mac mac = Mac.getInstance("HmacSHA512");
      mac.init(new SecretKeySpec(key, "HmacSHA512"));
      byte[] out = new byte[dkLen];
      byte[] block = new byte[salt.length + 4];
      System.arraycopy(salt, 0, block, 0, salt.length);
      int written = 0;
      for (int index = 1; written < dkLen; index++) {
        block[salt.length] = (byte) (index >>> 24);
        block[salt.length + 1] = (byte) (index >>> 16);
        block[salt.length + 2] = (byte) (index >>> 8);
        block[salt.length + 3] = (byte) index;
        byte[] u = mac.doFinal(block);
        byte[] t = u.clone();
        for (int round = 1; round < iterations; round++) {
          u = mac.doFinal(u);
          for (int i = 0; i < t.length; i++) {
            t[i] ^= u[i];
          }
        }
        int take = Math.min(t.length, dkLen - written);
        System.arraycopy(t, 0, out, written, take);
        written += take;
      }
      return out;
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException("PBKDF2-HMAC-SHA512 unavailable", e);
    }
  }

  /**
   * Bursa's {@code DerivePQSeed}: {@code BLAKE2b-512(key = root, "bursa-pq-v1" || 0x00 || role ||
   * 0x00 || account BE32 || index BE32)[:seedSize]}. {@code role} is a bursa role string ({@code
   * payment}, {@code stake}, {@code pool-cold}, {@code vrf}, {@code kes}, …); account and index
   * must stay below 2^31.
   */
  static byte[] deriveSeed(byte[] rootPrivate64, String role, long account, long index, int size) {
    if (account < 0 || account >= 0x8000_0000L || index < 0 || index >= 0x8000_0000L) {
      throw new IllegalArgumentException("account and index must be below 2^31");
    }
    // The key-only constructor is the keyed 512-bit form.
    Blake2bDigest digest = new Blake2bDigest(rootPrivate64);
    byte[] roleBytes = role.getBytes(StandardCharsets.UTF_8);
    byte[] numbers = new byte[8];
    numbers[0] = (byte) (account >>> 24);
    numbers[1] = (byte) (account >>> 16);
    numbers[2] = (byte) (account >>> 8);
    numbers[3] = (byte) account;
    numbers[4] = (byte) (index >>> 24);
    numbers[5] = (byte) (index >>> 16);
    numbers[6] = (byte) (index >>> 8);
    numbers[7] = (byte) index;
    digest.update(DERIVATION_DOMAIN, 0, DERIVATION_DOMAIN.length);
    digest.update(new byte[] {0}, 0, 1);
    digest.update(roleBytes, 0, roleBytes.length);
    digest.update(new byte[] {0}, 0, 1);
    digest.update(numbers, 0, numbers.length);
    byte[] full = new byte[64];
    digest.doFinal(full, 0);
    return Arrays.copyOf(full, size);
  }

  /** Derive a scheme seed straight from BIP39 entropy (bursa {@code DerivePQSeed} composition). */
  static byte[] deriveSeedFromEntropy(
      byte[] entropy, String role, long account, long index, int size) {
    return deriveSeed(rootPrivateKey(entropy), role, account, index, size);
  }

  /** Derive a scheme seed from entropy under a mnemonic password (empty = the plain form). */
  static byte[] deriveSeedFromEntropy(
      byte[] entropy, String role, long account, long index, int size, byte[] password) {
    return deriveSeed(rootPrivateKey(entropy, password), role, account, index, size);
  }

  /**
   * Decode a BIP39 mnemonic phrase to its entropy — the same entropy bursa's {@code
   * EntropyFromMnemonic} (go-bip39) decodes, checksum verified. Composing this with {@link
   * #deriveSeedFromEntropy} is exactly bursa's {@code GetRootKeyFromMnemonic} path.
   */
  static byte[] entropyFromMnemonic(String phrase) {
    return Bip39English.entropyFromMnemonic(phrase);
  }

  /** Encode entropy as a BIP39 mnemonic phrase (checksum included). */
  static String mnemonicFromEntropy(byte[] entropy) {
    return Bip39English.mnemonicFromEntropy(entropy);
  }

  /** The bursa role string for a wallet key kind (vote keys are a local extension). */
  static String roleForKind(String kind) {
    return switch (kind) {
      case KIND_PAYMENT -> "payment";
      case KIND_STAKE -> "stake";
      case KIND_COLD -> "pool-cold";
      case KIND_VOTE -> "leios-vote";
      default -> throw new IllegalArgumentException("unknown key kind: " + kind);
    };
  }

  // ---- key material -------------------------------------------------------

  /** A signature signing key held as its seed, with the role it was minted for. */
  public record SigSkey(PqAlgId alg, String kind, byte[] seed) {
    public SigSkey {
      if (!isSignatureAlg(alg)) {
        throw new IllegalArgumentException(alg.displayName() + " is not a signature scheme");
      }
      checkSeed(alg, seed);
      seed = seed.clone();
    }

    public byte[] verificationKeyObject() {
      return PqSignatures.publicKeyObject(alg, seed);
    }

    /** The 28-byte credential: Blake2b-224 of the public key object. */
    public byte[] keyHash() {
      return credentialHash(verificationKeyObject());
    }

    public byte[] signObject(byte[] msg) {
      return PqSignatures.signObject(alg, seed, msg);
    }
  }

  /** A Sum6KES signing key rebuilt from its stored bytes at its period. */
  public record KesSkey(PqSum6Kes.Variant variant, long period, byte[] data) {
    public KesSkey {
      data = data.clone();
    }

    public PqSum6Kes key() {
      return PqSum6Kes.fromStoredBytes(variant, period, data);
    }

    public byte[] verificationKey() {
      return key().publicKey();
    }
  }

  public static SigSkey sigKey(PqAlgId alg, String kind, byte[] seed) {
    return new SigSkey(alg, kind, seed);
  }

  /** The LaV verification key object for a proving seed under a network parameter seed. */
  public static byte[] lavVerificationKeyObject(byte[] paramsSeed, byte[] seed) {
    checkSeed(PqAlgId.LAV_128_FS, seed);
    return new LavVrf.Params(paramsSeed).publicKeyObject(seed);
  }

  /** A freshly derived Sum6KES key at period 0 from its 32-byte seed. */
  public static PqSum6Kes kesKey(PqAlgId alg, byte[] seed) {
    checkSeed(alg, seed);
    return PqSum6Kes.keyGen(alg, seed);
  }

  /** Blake2b-224 of a whole public key object — the payment/stake/pool credential. */
  public static byte[] credentialHash(byte[] verificationKeyObject) {
    PqObject.decodeAs(verificationKeyObject, PqObject.Kind.PUBLIC_KEY);
    return Blake2b.hash224(verificationKeyObject);
  }

  /** Blake2b-256 of a LaV verification key object — the VRF key hash a pool carries. */
  public static byte[] vrfKeyHash(byte[] lavVerificationKeyObject) {
    PqObject obj = PqObject.decodeAs(lavVerificationKeyObject, PqObject.Kind.PUBLIC_KEY);
    if (obj.alg() != PqAlgId.LAV_128_FS) {
      throw new IllegalArgumentException(obj.alg().displayName() + " is not a LaV key");
    }
    return Blake2b.hash256(lavVerificationKeyObject);
  }

  // ---- addresses ----------------------------------------------------------

  private static byte[] checkedHash(byte[] hash, String what) {
    if (hash.length != 28) {
      throw new IllegalArgumentException(what + " must be 28 bytes, got " + hash.length);
    }
    return hash;
  }

  private static void checkedNetwork(int networkId) {
    if (networkId != 0 && networkId != 1) {
      throw new IllegalArgumentException("network id must be 0 (testnet) or 1 (mainnet)");
    }
  }

  /** Base address bytes {@code [0x00|net, paymentHash, stakeHash]} (57 bytes). */
  static byte[] baseAddressBytes(byte[] paymentObject, byte[] stakeObject, int networkId) {
    return baseAddressBytesFromHashes(
        credentialHash(paymentObject), credentialHash(stakeObject), networkId);
  }

  /** Enterprise address bytes {@code [0x60|net, paymentHash]} (29 bytes). */
  static byte[] enterpriseAddressBytes(byte[] paymentObject, int networkId) {
    return enterpriseAddressBytesFromHashes(credentialHash(paymentObject), networkId);
  }

  /** Reward address bytes {@code [0xE0|net, stakeHash]} (29 bytes). */
  static byte[] rewardAddressBytes(byte[] stakeObject, int networkId) {
    return rewardAddressBytesFromHashes(credentialHash(stakeObject), networkId);
  }

  /** Base address bytes from 28-byte credential hashes (the IOG profile's raw-key hashes). */
  static byte[] baseAddressBytesFromHashes(byte[] paymentHash, byte[] stakeHash, int networkId) {
    checkedNetwork(networkId);
    byte[] out = new byte[57];
    out[0] = (byte) networkId;
    System.arraycopy(checkedHash(paymentHash, "payment hash"), 0, out, 1, 28);
    System.arraycopy(checkedHash(stakeHash, "stake hash"), 0, out, 29, 28);
    return out;
  }

  /** Enterprise address bytes from a 28-byte credential hash. */
  static byte[] enterpriseAddressBytesFromHashes(byte[] paymentHash, int networkId) {
    checkedNetwork(networkId);
    byte[] out = new byte[29];
    out[0] = (byte) (0x60 | networkId);
    System.arraycopy(checkedHash(paymentHash, "payment hash"), 0, out, 1, 28);
    return out;
  }

  /** Reward address bytes from a 28-byte credential hash. */
  static byte[] rewardAddressBytesFromHashes(byte[] stakeHash, int networkId) {
    checkedNetwork(networkId);
    byte[] out = new byte[29];
    out[0] = (byte) (0xE0 | networkId);
    System.arraycopy(checkedHash(stakeHash, "stake hash"), 0, out, 1, 28);
    return out;
  }

  static String baseAddressFromHashes(byte[] paymentHash, byte[] stakeHash, int networkId) {
    return bech32(
        networkId == 1 ? "addr" : "addr_test",
        baseAddressBytesFromHashes(paymentHash, stakeHash, networkId));
  }

  static String enterpriseAddressFromHashes(byte[] paymentHash, int networkId) {
    return bech32(
        networkId == 1 ? "addr" : "addr_test",
        enterpriseAddressBytesFromHashes(paymentHash, networkId));
  }

  static String rewardAddressFromHashes(byte[] stakeHash, int networkId) {
    return bech32(
        networkId == 1 ? "stake" : "stake_test",
        rewardAddressBytesFromHashes(stakeHash, networkId));
  }

  static String baseAddress(byte[] paymentObject, byte[] stakeObject, int networkId) {
    return bech32(
        networkId == 1 ? "addr" : "addr_test",
        baseAddressBytes(paymentObject, stakeObject, networkId));
  }

  static String enterpriseAddress(byte[] paymentObject, int networkId) {
    return bech32(
        networkId == 1 ? "addr" : "addr_test", enterpriseAddressBytes(paymentObject, networkId));
  }

  static String rewardAddress(byte[] stakeObject, int networkId) {
    return bech32(
        networkId == 1 ? "stake" : "stake_test", rewardAddressBytes(stakeObject, networkId));
  }

  /** The {@code pool1…} bech32 form of a 28-byte pool key hash. */
  static String poolIdBech32(byte[] poolKeyHash) {
    checkedHash(poolKeyHash, "pool key hash");
    return bech32("pool", poolKeyHash);
  }

  private static String bech32(String hrp, byte[] payload) {
    int[] data = Bech32Support.bits8to5(payload);
    int[] checksum = Bech32Support.createChecksum(Bech32Support.hrpExpand(hrp), data);
    StringBuilder out = new StringBuilder(hrp).append('1');
    for (int v : data) {
      out.append(Bech32Support.CHARSET.charAt(v));
    }
    for (int v : checksum) {
      out.append(Bech32Support.CHARSET.charAt(v));
    }
    return out.toString();
  }

  // ---- TextEnvelope files (bursa-compatible types) -------------------------

  private static String kindPrefix(String kind) {
    return switch (kind) {
      case KIND_PAYMENT -> "Payment";
      case KIND_STAKE -> "Stake";
      case KIND_COLD -> "StakePool";
      case KIND_VOTE -> "LeiosVote";
      default -> throw new IllegalArgumentException("unknown key kind: " + kind);
    };
  }

  private static String kindDisplay(String kind) {
    return switch (kind) {
      case KIND_PAYMENT -> "Payment";
      case KIND_STAKE -> "Stake";
      case KIND_COLD -> "Stake Pool Cold";
      case KIND_VOTE -> "Leios Vote";
      default -> throw new IllegalArgumentException("unknown key kind: " + kind);
    };
  }

  private static String kindFromPrefix(String prefix, String type) {
    return switch (prefix) {
      case "Payment" -> KIND_PAYMENT;
      case "Stake" -> KIND_STAKE;
      case "StakePool" -> KIND_COLD;
      case "LeiosVote" -> KIND_VOTE;
      default ->
          throw new IllegalArgumentException(
              "\"" + type + "\" is not a post-quantum signing key type");
    };
  }

  private static String algTag(PqAlgId alg) {
    return switch (alg) {
      case ML_DSA_44 -> "mldsa44";
      case ML_DSA_65 -> "mldsa65";
      case ML_DSA_87 -> "mldsa87";
      case SLH_DSA_SHA2_128S -> "slhdsa_sha2_128s";
      case FN_DSA_512 -> "fndsa512";
      default ->
          throw new IllegalArgumentException(alg.displayName() + " is not a signature scheme");
    };
  }

  private static PqAlgId algFromTag(String tag, String type) {
    return switch (tag) {
      case "mldsa44" -> PqAlgId.ML_DSA_44;
      case "mldsa65" -> PqAlgId.ML_DSA_65;
      case "mldsa87" -> PqAlgId.ML_DSA_87;
      case "slhdsa_sha2_128s" -> PqAlgId.SLH_DSA_SHA2_128S;
      case "fndsa512" -> PqAlgId.FN_DSA_512;
      default ->
          throw new IllegalArgumentException(
              "\"" + type + "\" names no known post-quantum algorithm");
    };
  }

  static String sigSigningType(String kind, PqAlgId alg) {
    return kindPrefix(kind) + "SigningKeyPQ_" + algTag(alg) + "_EXPERIMENTAL";
  }

  static String sigVerificationType(String kind, PqAlgId alg) {
    return kindPrefix(kind) + "VerificationKeyPQ_" + algTag(alg) + "_EXPERIMENTAL";
  }

  public static final String LAV_SIGNING_TYPE = "VrfSigningKeyPQ_lav128_EXPERIMENTAL";
  public static final String LAV_VERIFICATION_TYPE = "VrfVerificationKeyPQ_lav128_EXPERIMENTAL";
  public static final String KES_SIGNING_TYPE = "KesSigningKeyPQ_sum6kes_fndsa512_EXPERIMENTAL";
  public static final String KES_VERIFICATION_TYPE = "KesVerificationKeyPQ_sum6kes_fndsa512_EXPERIMENTAL";

  // ---- IOG profile (raw ML-DSA-44; no CIP-0206 framing) -----------------------------
  //
  // Envelope types for IOG-profile key files. Payloads are raw: signing files hold the
  // 32-byte ML-DSA-44 seed, verification files the raw 1,312-byte public key, KES files the
  // [period, data] array of HashedCompactSum6KES(ML-DSA-44) and its raw 32-byte root key.
  // The credential hash is Blake2b-224 of the raw public key, matching the ledger's
  // IOG-profile keyHash.

  /** IOG KES signing envelope type ({@code HashedCompactSum6KES(ML-DSA-44)}). */
  public static final String IOG_KES_SIGNING_TYPE =
      "KesSigningKeyPQ_hashed_compact_sum6kes_mldsa44_EXPERIMENTAL";

  /** IOG KES verification envelope type (raw 32-byte root key). */
  public static final String IOG_KES_VERIFICATION_TYPE =
      "KesVerificationKeyPQ_hashed_compact_sum6kes_mldsa44_EXPERIMENTAL";

  static String iogSigSigningType(String kind) {
    return kindPrefix(kind) + "SigningKeyMLDSA44";
  }

  static String iogSigVerificationType(String kind) {
    return kindPrefix(kind) + "VerificationKeyMLDSA44";
  }

  private static String iogKindFromType(String type, String marker) {
    if (!type.endsWith("MLDSA44")) {
      throw new IllegalArgumentException("\"" + type + "\" is not an IOG-profile key type");
    }
    String prefix = type.substring(0, type.indexOf(marker));
    return kindFromPrefix(prefix, type);
  }

  /** The raw ML-DSA-44 public key for {@code key} (profile IOG form: no object framing). */
  public static byte[] rawPublicKey(SigSkey key) {
    return PqSignatures.publicKey(key.alg(), key.seed());
  }

  /** The IOG credential hash: Blake2b-224 of the raw public key. */
  public static byte[] rawCredentialHash(byte[] rawPublicKey) {
    return Blake2b.hash224(rawPublicKey);
  }

  /** Parse a CLI {@code --profile} value (default {@code dingo}); invalid values refuse. */
  static PqProfile parseProfileFlag(String value, String flag) {
    try {
      return PqProfile.parse(value);
    } catch (IllegalArgumentException badProfile) {
      throw new Refusal(flag + " must be iog|dingo, got: " + value);
    }
  }

  /** Write signing + verification envelopes for an IOG-profile ML-DSA-44 key (raw payloads). */
  public static void writeSigKeyFilesIog(Path skeyOut, Path vkeyOut, SigSkey key)
      throws IOException {
    if (key.alg() != PqAlgId.ML_DSA_44) {
      throw new IllegalArgumentException(
          "IOG-profile signature keys are ML-DSA-44, not " + key.alg().displayName());
    }
    writeKeyEnvelope(
        skeyOut,
        iogSigSigningType(key.kind()),
        kindDisplay(key.kind()) + " Signing Key (ML-DSA-44, IOG profile)",
        key.seed());
    writeKeyEnvelope(
        vkeyOut,
        iogSigVerificationType(key.kind()),
        kindDisplay(key.kind()) + " Verification Key (ML-DSA-44, IOG profile)",
        rawPublicKey(key));
  }

  /** Write signing + verification envelopes for an IOG {@code HashedCompactSum6KES} key. */
  public static void writeIogKesKeyFiles(Path skeyOut, Path vkeyOut, IogMlDsaSum6Kes key)
      throws IOException {
    byte[] secret =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(key.period())
            .writeBytes(key.storedBytes())
            .toByteArray();
    writeEnvelope(
        skeyOut, IOG_KES_SIGNING_TYPE, "KES Signing Key (ML-DSA-44, IOG profile)", secret);
    writeKeyEnvelope(
        vkeyOut,
        IOG_KES_VERIFICATION_TYPE,
        "KES Verification Key (ML-DSA-44, IOG profile)",
        key.publicKey());
  }

  /** Parse an IOG-profile signature signing key file (raw 32-byte ML-DSA-44 seed). */
  public static SigSkey parseSigSkeyFileIog(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    String kind = iogKindFromType(env.type(), "SigningKeyMLDSA44");
    try {
      return new SigSkey(PqAlgId.ML_DSA_44, kind, env.payload());
    } catch (IllegalArgumentException badSeed) {
      throw new IOException(file + " (" + env.type() + "): " + badSeed.getMessage(), badSeed);
    }
  }

  /** Parse an IOG-profile signature verification key file; returns the raw 1,312-byte key. */
  public static byte[] parseSigVkeyFileIog(Path file, PqAlgId[] algOut, String[] kindOut)
      throws IOException {
    Envelope env = readEnvelope(file);
    String kind = iogKindFromType(env.type(), "VerificationKeyMLDSA44");
    byte[] raw = env.payload();
    if (raw.length != 1312) {
      throw new IOException(
          file + ": IOG-profile verification key must be 1312 raw bytes, got " + raw.length);
    }
    algOut[0] = PqAlgId.ML_DSA_44;
    kindOut[0] = kind;
    return raw;
  }

  /** Parse an IOG KES verification key file and return the raw 32-byte root key. */
  public static byte[] parseIogKesVkeyFile(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    if (!env.type().equals(IOG_KES_VERIFICATION_TYPE)) {
      throw new IOException(
          file
              + " has type \""
              + env.type()
              + "\", not the IOG-profile KES verification key type");
    }
    byte[] vk = env.payload();
    if (vk.length != 32) {
      throw new IOException(file + ": IOG KES verification key must be 32 bytes, got " + vk.length);
    }
    return vk;
  }

  /**
   * One raw IOG-profile vkey witness over a 32-byte transaction hash: {@code [rawVkey1312,
   * rawSig2420]}, self-verified before return.
   */
  public static byte[][] witnessIog(SigSkey key, byte[] txHash) {
    if (txHash.length != 32) {
      throw new IllegalArgumentException("transaction hash must be 32 bytes, got " + txHash.length);
    }
    if (key.alg() != PqAlgId.ML_DSA_44) {
      throw new IllegalArgumentException(
          "IOG-profile witnesses are ML-DSA-44, not " + key.alg().displayName());
    }
    byte[] vkey = rawPublicKey(key);
    byte[] signature = PqSignatures.sign(PqAlgId.ML_DSA_44, key.seed(), txHash);
    if (!PqSignatures.verify(PqAlgId.ML_DSA_44, vkey, txHash, signature)) {
      throw new IllegalStateException("self-check: the new witness does not verify");
    }
    return new byte[][] {vkey, signature};
  }

  /** One parsed TextEnvelope: its {@code type} and the CBOR bytes its {@code cborHex} holds. */
  public record Envelope(String type, byte[] cbor) {
    public Envelope {
      cbor = cbor.clone();
    }

    /** The payload of a key envelope: the single byte string the CBOR holds. */
    public byte[] payload() {
      CborReader reader = new CborReader(MemorySegment.ofArray(cbor));
      byte[] payload = CborSegments.bytes(reader.readByteString());
      if (reader.hasRemaining()) {
        throw new IllegalArgumentException(
            "trailing bytes after the key byte string in \"" + type + "\"");
      }
      return payload;
    }
  }

  public static Envelope readEnvelope(Path file) throws IOException {
    String json = Files.readString(file, StandardCharsets.UTF_8);
    Map<String, Object> env;
    try {
      env = Json.object(Json.parse(json), "envelope " + file);
    } catch (RuntimeException malformed) {
      throw new IOException(
          "cannot parse TextEnvelope " + file + ": " + malformed.getMessage(), malformed);
    }
    String type = Json.string(env.get("type"), "type");
    String cborHex = Json.string(env.get("cborHex"), "cborHex");
    try {
      return new Envelope(type, HEX.parseHex(cborHex));
    } catch (IllegalArgumentException notHex) {
      throw new IOException("cborHex in " + file + " is not hex", notHex);
    }
  }

  /** Write an envelope whose {@code cborHex} is {@code cbor} itself; refuses to replace a file. */
  public static void writeEnvelope(Path file, String type, String description, byte[] cbor)
      throws IOException {
    String json =
        "{\n    \"type\": \""
            + type
            + "\",\n    \"description\": \""
            + description
            + "\",\n    \"cborHex\": \""
            + HEX.formatHex(cbor)
            + "\"\n}\n";
    Files.writeString(
        file,
        json,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE);
  }

  /**
   * Write a key envelope whose {@code cborHex} holds the CBOR byte string wrapping {@code payload}.
   */
  public static void writeKeyEnvelope(Path file, String type, String description, byte[] payload)
      throws IOException {
    writeEnvelope(file, type, description, new CborWriter().writeBytes(payload).toByteArray());
  }

  /** Write signing + verification envelopes for a signature key. */
  public static void writeSigKeyFiles(Path skeyOut, Path vkeyOut, SigSkey key) throws IOException {
    writeKeyEnvelope(
        skeyOut,
        sigSigningType(key.kind(), key.alg()),
        kindDisplay(key.kind()) + " Signing Key (post-quantum, experimental)",
        key.seed());
    writeKeyEnvelope(
        vkeyOut,
        sigVerificationType(key.kind(), key.alg()),
        kindDisplay(key.kind()) + " Verification Key (post-quantum, experimental)",
        key.verificationKeyObject());
  }

  /** Write signing + verification envelopes for a LaV key (seed + public key object). */
  public static void writeLavKeyFiles(Path skeyOut, Path vkeyOut, byte[] seed, byte[] paramsSeed)
      throws IOException {
    writeKeyEnvelope(
        skeyOut, LAV_SIGNING_TYPE, "VRF Signing Key (post-quantum, experimental)", seed);
    writeKeyEnvelope(
        vkeyOut,
        LAV_VERIFICATION_TYPE,
        "VRF Verification Key (post-quantum, experimental)",
        lavVerificationKeyObject(paramsSeed, seed));
  }

  /**
   * Write signing + verification envelopes for a KES key: {@code [period, data]} and the raw root
   * key.
   */
  public static void writeKesKeyFiles(Path skeyOut, Path vkeyOut, PqSum6Kes key) throws IOException {
    byte[] secret =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(key.period())
            .writeBytes(key.storedBytes())
            .toByteArray();
    writeEnvelope(
        skeyOut, KES_SIGNING_TYPE, "KES Signing Key (post-quantum, experimental)", secret);
    writeKeyEnvelope(
        vkeyOut,
        KES_VERIFICATION_TYPE,
        "KES Verification Key (post-quantum, experimental)",
        key.publicKey());
  }

  /** Split a bursa signature-key envelope type into {@code [prefix, tag]}. */
  private static String[] splitSigType(String type, String marker) {
    int at = type.indexOf(marker);
    if (at < 0 || !type.endsWith("_EXPERIMENTAL")) {
      throw new IllegalArgumentException("\"" + type + "\" is not a post-quantum key type");
    }
    String tag = type.substring(at + marker.length(), type.length() - "_EXPERIMENTAL".length());
    return new String[] {type.substring(0, at), tag};
  }

  /** Parse a bursa PQ signature signing key file; the kind and algorithm come from its type. */
  public static SigSkey parseSigSkeyFile(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    String[] parts = splitSigType(env.type(), "SigningKeyPQ_");
    String kind = kindFromPrefix(parts[0], env.type());
    PqAlgId alg = algFromTag(parts[1], env.type());
    try {
      return new SigSkey(alg, kind, env.payload());
    } catch (IllegalArgumentException badSeed) {
      throw new IOException(file + " (" + env.type() + "): " + badSeed.getMessage(), badSeed);
    }
  }

  /** Parse a bursa PQ signature verification key file and return its public key object. */
  public static byte[] parseSigVkeyFile(Path file, PqAlgId[] algOut, String[] kindOut) throws IOException {
    Envelope env = readEnvelope(file);
    String[] parts = splitSigType(env.type(), "VerificationKeyPQ_");
    String kind = kindFromPrefix(parts[0], env.type());
    PqAlgId alg = algFromTag(parts[1], env.type());
    byte[] object = env.payload();
    PqObject parsed = PqObject.decodeAs(object, PqObject.Kind.PUBLIC_KEY);
    if (parsed.alg() != alg) {
      throw new IOException(
          file + " holds a " + parsed.alg().displayName() + " key, not " + alg.displayName());
    }
    algOut[0] = alg;
    kindOut[0] = kind;
    return object;
  }

  /** Parse a LaV signing key file and return its 32-byte proving seed. */
  public static byte[] parseLavSkeyFile(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    if (!env.type().equals(LAV_SIGNING_TYPE)) {
      throw new IOException(
          file + " has type \"" + env.type() + "\", not the post-quantum VRF signing key type");
    }
    byte[] seed = env.payload();
    if (seed.length != 32) {
      throw new IOException(file + ": LaV seed must be 32 bytes, got " + seed.length);
    }
    return seed;
  }

  /** Parse a LaV verification key file and return its public key object. */
  public static byte[] parseLavVkeyFile(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    if (!env.type().equals(LAV_VERIFICATION_TYPE)) {
      throw new IOException(
          file
              + " has type \""
              + env.type()
              + "\", not the post-quantum VRF verification key type");
    }
    byte[] object = env.payload();
    PqObject parsed = PqObject.decodeAs(object, PqObject.Kind.PUBLIC_KEY);
    if (parsed.alg() != PqAlgId.LAV_128_FS) {
      throw new IOException(
          file + " holds a " + parsed.alg().displayName() + " key, not a LaV key");
    }
    return object;
  }

  private static int kesVkSize(PqSum6Kes.Variant variant, int depth) {
    return variant == PqSum6Kes.Variant.PLAIN && depth == 0 ? 897 : 32;
  }

  private static int kesSkSize(PqSum6Kes.Variant variant, int depth) {
    int size = 32;
    for (int d = 1; d <= depth; d++) {
      size += 32 + 2 * kesVkSize(variant, d - 1);
    }
    return size;
  }

  /**
   * Parse a KES signing key file: the CBOR array {@code [period, data]}; the variant follows the
   * size.
   */
  public static KesSkey parseKesSkeyFile(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    if (!env.type().equals(KES_SIGNING_TYPE)) {
      throw new IOException(
          file + " has type \"" + env.type() + "\", not the post-quantum KES signing key type");
    }
    CborReader reader = new CborReader(MemorySegment.ofArray(env.cbor()));
    long period;
    byte[] data;
    try {
      if (reader.readArrayHeader() != 2) {
        throw new IOException(file + ": KES secret must be the array [period, data]");
      }
      period = reader.readUInt();
      data = CborSegments.bytes(reader.readByteString());
    } catch (IllegalArgumentException malformed) {
      throw new IOException(file + ": malformed KES secret: " + malformed.getMessage(), malformed);
    }
    if (reader.hasRemaining()) {
      throw new IOException(file + ": trailing bytes after KES secret");
    }
    if (period > 64) {
      throw new IOException(file + ": KES period " + period + " out of range");
    }
    for (PqSum6Kes.Variant variant : PqSum6Kes.Variant.values()) {
      if (data.length == kesSkSize(variant, PqSum6Kes.DEPTH)) {
        return new KesSkey(variant, period, data);
      }
    }
    throw new IOException(
        file
            + ": KES secret data is "
            + data.length
            + " bytes, want "
            + kesSkSize(PqSum6Kes.Variant.PLAIN, PqSum6Kes.DEPTH)
            + " (plain) or "
            + kesSkSize(PqSum6Kes.Variant.HASHED_COMPACT, PqSum6Kes.DEPTH)
            + " (hashed compact)");
  }

  /** Parse a KES verification key file and return the raw 32-byte root key. */
  public static byte[] parseKesVkeyFile(Path file) throws IOException {
    Envelope env = readEnvelope(file);
    if (!env.type().equals(KES_VERIFICATION_TYPE)) {
      throw new IOException(
          file
              + " has type \""
              + env.type()
              + "\", not the post-quantum KES verification key type");
    }
    byte[] vk = env.payload();
    if (vk.length != 32) {
      throw new IOException(file + ": KES verification key must be 32 bytes, got " + vk.length);
    }
    return vk;
  }

  // ---- transaction signing -------------------------------------------------

  /**
   * One vkey witness over a 32-byte transaction hash: {@code [verificationKeyObject,
   * signatureObject]}, both CIP-0206 objects. The witness is self-verified before it is returned,
   * as bursa's {@code CreatePQWitness} requires.
   */
  public static byte[][] witness(SigSkey key, byte[] txHash) {
    if (txHash.length != 32) {
      throw new IllegalArgumentException("transaction hash must be 32 bytes, got " + txHash.length);
    }
    byte[] vkey = key.verificationKeyObject();
    byte[] signature = key.signObject(txHash);
    if (!PqSignatures.verifyObject(vkey, txHash, signature)) {
      throw new IllegalStateException("self-check: the new witness does not verify");
    }
    return new byte[][] {vkey, signature};
  }

  /** Alias for {@link #witness}: one vkey witness {@code [vkeyObject, signatureObject]} over a tx hash. */
  public static byte[][] signTxHash(SigSkey key, byte[] txHash) {
    return witness(key, txHash);
  }

  /**
   * The CBOR array of vkey witnesses {@code [[vkey, signature], …]} a signed transaction carries.
   */
  public static byte[] witnessesCbor(List<byte[][]> witnesses) {
    CborWriter w = new CborWriter().writeArrayHeader(witnesses.size());
    for (byte[][] witness : witnesses) {
      w.writeArrayHeader(2).writeBytes(witness[0]).writeBytes(witness[1]);
    }
    return w.toByteArray();
  }

  // ---- operational certificates ---------------------------------------------

  /**
   * The bytes a pool cold key signs for an operational certificate: KES (hot) verification key (raw
   * 32 bytes) || issue counter BE64 || KES period BE64 — the raw OCertSignable representation, not
   * CBOR (gouroboros {@code OpCertSignableBytes}).
   */
  public static byte[] opCertSignable(byte[] hotKesVk, long issueCounter, long kesPeriod) {
    if (hotKesVk.length != 32) {
      throw new IllegalArgumentException(
          "KES verification key must be 32 bytes, got " + hotKesVk.length);
    }
    if (issueCounter < 0 || kesPeriod < 0) {
      throw new IllegalArgumentException("issue counter and KES period are non-negative");
    }
    byte[] out = new byte[48];
    System.arraycopy(hotKesVk, 0, out, 0, 32);
    for (int i = 0; i < 8; i++) {
      out[32 + i] = (byte) (issueCounter >>> (56 - 8 * i));
      out[40 + i] = (byte) (kesPeriod >>> (56 - 8 * i));
    }
    return out;
  }

  /**
   * An issued operational certificate: its envelope CBOR plus the cold key object and signature.
   */
  public record OpCertIssued(byte[] certCbor, byte[] coldVkeyObject, byte[] signatureObject) {
    public OpCertIssued {
      certCbor = certCbor.clone();
      coldVkeyObject = coldVkeyObject.clone();
      signatureObject = signatureObject.clone();
    }
  }

  /**
   * Issue a PQ operational certificate: the cold key signs {@link #opCertSignable}, and the
   * certificate is the CBOR {@code [[hotKesVk, issueCounter, kesPeriod, signatureObject],
   * coldVkeyObject]} a {@code NodeOperationalCertificate} envelope carries.
   */
  public static OpCertIssued issueOpCert(
      SigSkey cold, byte[] hotKesVk, long issueCounter, long kesPeriod) {
    byte[] signable = opCertSignable(hotKesVk, issueCounter, kesPeriod);
    byte[] coldVkey = cold.verificationKeyObject();
    byte[] signature = cold.signObject(signable);
    if (!verifyOpCert(coldVkey, hotKesVk, issueCounter, kesPeriod, signature)) {
      throw new IllegalStateException(
          "self-check: the new operational certificate does not verify");
    }
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(hotKesVk)
            .writeUInt(issueCounter)
            .writeUInt(kesPeriod)
            .writeBytes(signature)
            .writeBytes(coldVkey)
            .toByteArray();
    return new OpCertIssued(cert, coldVkey, signature);
  }

  /**
   * Issue an IOG-profile operational certificate: the raw ML-DSA-44 cold key signs {@link
   * #opCertSignable}, and the certificate is {@code [[hotKesVk, issueCounter, kesPeriod,
   * rawSig2420], rawColdVk1312]}. The returned {@link OpCertIssued} components carry the raw
   * cold key and signature (no CIP-0206 framing on this profile).
   */
  public static OpCertIssued issueOpCertIog(
      SigSkey cold, byte[] hotKesVk, long issueCounter, long kesPeriod) {
    if (cold.alg() != PqAlgId.ML_DSA_44) {
      throw new IllegalArgumentException(
          "IOG-profile cold keys are ML-DSA-44, not " + cold.alg().displayName());
    }
    byte[] signable = opCertSignable(hotKesVk, issueCounter, kesPeriod);
    byte[] coldVkey = rawPublicKey(cold);
    byte[] signature = PqSignatures.sign(PqAlgId.ML_DSA_44, cold.seed(), signable);
    if (!verifyOpCertIog(coldVkey, hotKesVk, issueCounter, kesPeriod, signature)) {
      throw new IllegalStateException("self-check: the new operational certificate does not verify");
    }
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(hotKesVk)
            .writeUInt(issueCounter)
            .writeUInt(kesPeriod)
            .writeBytes(signature)
            .writeBytes(coldVkey)
            .toByteArray();
    return new OpCertIssued(cert, coldVkey, signature);
  }

  /** Verify an IOG-profile operational certificate signature over the OCertSignable bytes. */
  public static boolean verifyOpCertIog(
      byte[] coldVkeyRaw, byte[] hotKesVk, long issueCounter, long kesPeriod, byte[] signatureRaw) {
    return PqSignatures.verify(
        PqAlgId.ML_DSA_44,
        coldVkeyRaw,
        opCertSignable(hotKesVk, issueCounter, kesPeriod),
        signatureRaw);
  }

  /** Verify a PQ operational certificate signature over the OCertSignable bytes. */
  public static boolean verifyOpCert(
      byte[] coldVkeyObject,
      byte[] hotKesVk,
      long issueCounter,
      long kesPeriod,
      byte[] signatureObject) {
    return PqSignatures.verifyObject(
        coldVkeyObject, opCertSignable(hotKesVk, issueCounter, kesPeriod), signatureObject);
  }

  // ---- CLI verbs ------------------------------------------------------------

  /** An operator-facing refusal, printed after {@code error:} and answered with exit 2. */
  private static final class Refusal extends RuntimeException {
    Refusal(String message) {
      super(message);
    }
  }

  private static String value(List<String> args, int i, String flag) {
    if (i >= args.size()) {
      throw new Refusal(flag + " needs a value");
    }
    return args.get(i);
  }

  private static byte[] hexBytes(String text, String flag) {
    try {
      return HEX.parseHex(text.trim().toLowerCase(Locale.ROOT));
    } catch (IllegalArgumentException notHex) {
      throw new Refusal(flag + " is not hex: " + text);
    }
  }

  private static long unsigned(String text, String flag) {
    try {
      long value = Long.parseUnsignedLong(text);
      if (value < 0) {
        throw new NumberFormatException("negative");
      }
      return value;
    } catch (NumberFormatException notNumber) {
      throw new Refusal(flag + " is a non-negative integer, not " + text);
    }
  }

  private static int pqError(PrintStream err, String verb, RuntimeException refusal) {
    err.println("error: " + verb + ": " + refusal.getMessage());
    return 2;
  }

  /**
   * {@code pq-keygen --alg ALG [--kind payment|stake|cold|vote] [--seed-hex HEX | --entropy-hex HEX
   * | --mnemonic-phrase PHRASE | --mnemonic-file FILE [--mnemonic-password PW]] [--account N]
   * [--index N]] [--vrf-seed-hex HEX] --skey-out FILE --vkey-out FILE}. Without a seed source the
   * seed is random. Entropy derivation is bursa's (see the class doc); a mnemonic phrase decodes to
   * its BIP39 entropy first, exactly as bursa's mnemonic path does. {@code --vrf-seed-hex} is the
   * network's LaV parameter seed and is required for {@code lav}.
   */
  static int keygen(List<String> args, PrintStream out, PrintStream err) throws IOException {
    try {
      String algName = null;
      PqProfile profile = PqProfile.DINGO;
      String kind = null;
      String seedHex = null;
      String entropyHex = null;
      String mnemonicPhrase = null;
      Path mnemonicFile = null;
      String mnemonicPassword = "";
      String vrfSeedHex = null;
      long account = 0;
      long index = 0;
      boolean accountGiven = false;
      boolean indexGiven = false;
      Path skeyOut = null;
      Path vkeyOut = null;
      for (int i = 0; i < args.size(); i++) {
        String flag = args.get(i);
        switch (flag) {
          case "--alg" -> algName = value(args, ++i, flag);
          case "--profile" -> profile = parseProfileFlag(value(args, ++i, flag), flag);
          case "--kind" -> kind = value(args, ++i, flag);
          case "--seed-hex" -> seedHex = value(args, ++i, flag);
          case "--entropy-hex" -> entropyHex = value(args, ++i, flag);
          case "--mnemonic-phrase" -> mnemonicPhrase = value(args, ++i, flag);
          case "--mnemonic-file" -> mnemonicFile = Path.of(value(args, ++i, flag));
          case "--mnemonic-password" -> mnemonicPassword = value(args, ++i, flag);
          case "--vrf-seed-hex" -> vrfSeedHex = value(args, ++i, flag);
          case "--account" -> {
            account = unsigned(value(args, ++i, flag), flag);
            accountGiven = true;
          }
          case "--index" -> {
            index = unsigned(value(args, ++i, flag), flag);
            indexGiven = true;
          }
          case "--skey-out" -> skeyOut = Path.of(value(args, ++i, flag));
          case "--vkey-out" -> vkeyOut = Path.of(value(args, ++i, flag));
          default -> throw new Refusal("unknown pq-keygen flag: " + flag);
        }
      }
      if (algName == null) {
        throw new Refusal("--alg is required");
      }
      PqAlgId alg = parseAlg(algName);
      if (skeyOut == null) {
        throw new Refusal("--skey-out is required");
      }
      if (vkeyOut == null) {
        throw new Refusal("--vkey-out is required");
      }
      boolean mnemonicGiven = mnemonicPhrase != null || mnemonicFile != null;
      if (mnemonicPhrase != null && mnemonicFile != null) {
        throw new Refusal("--mnemonic-phrase and --mnemonic-file are exclusive");
      }
      int sources =
          (seedHex != null ? 1 : 0) + (entropyHex != null ? 1 : 0) + (mnemonicGiven ? 1 : 0);
      if (sources > 1) {
        throw new Refusal(
            "--seed-hex, --entropy-hex and --mnemonic-phrase/--mnemonic-file are exclusive");
      }
      if (!mnemonicGiven && !mnemonicPassword.isEmpty()) {
        throw new Refusal("--mnemonic-password needs --mnemonic-phrase or --mnemonic-file");
      }
      if ((accountGiven || indexGiven) && entropyHex == null && !mnemonicGiven) {
        throw new Refusal("--account/--index need --entropy-hex or a mnemonic phrase");
      }
      if (alg == PqAlgId.LAV_128_FS && vrfSeedHex == null) {
        throw new Refusal("--alg lav needs --vrf-seed-hex (the network LaV parameter seed)");
      }
      if (alg != PqAlgId.LAV_128_FS && vrfSeedHex != null) {
        throw new Refusal("--vrf-seed-hex is only for --alg lav");
      }
      // Profile/algorithm pairing: iog is raw ML-DSA-44 (signature keys and its KES) with a
      // classical VRF (no lav keygen); the ML-DSA-44 KES exists only under --profile iog.
      if (profile == PqProfile.IOG && alg == PqAlgId.LAV_128_FS) {
        throw new Refusal("--profile iog has no lav key: its VRF is the classical Praos VRF");
      }
      if (profile == PqProfile.IOG && isSignatureAlg(alg) && alg != PqAlgId.ML_DSA_44) {
        throw new Refusal(
            "--profile iog signature keys are ml-dsa-44, not " + algCliName(alg));
      }
      if (profile == PqProfile.DINGO && alg == PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44) {
        throw new Refusal(
            "--alg hashed-compact-sum6-kes-ml-dsa-44 needs --profile iog (the dingo profile's"
                + " KES schemes are the FN-DSA-512 Sum6KES variants)");
      }
      byte[] vrfSeed = vrfSeedHex == null ? null : hexBytes(vrfSeedHex, "--vrf-seed-hex");
      if (vrfSeed != null && vrfSeed.length != 32) {
        throw new Refusal("--vrf-seed-hex must be 32 bytes");
      }
      if (isSignatureAlg(alg)) {
        if (kind == null) {
          throw new Refusal("--kind payment|stake|cold|vote is required for " + algCliName(alg));
        }
        if (!kind.equals(KIND_PAYMENT)
            && !kind.equals(KIND_STAKE)
            && !kind.equals(KIND_COLD)
            && !kind.equals(KIND_VOTE)) {
          throw new Refusal("--kind must be payment|stake|cold|vote, not " + kind);
        }
        if (kind.equals(KIND_VOTE) && alg != PqAlgId.FN_DSA_512) {
          throw new Refusal("the Leios vote key is fn-dsa-512, not " + algCliName(alg));
        }
      } else if (kind != null) {
        throw new Refusal("--kind applies only to signature algorithms, not " + algCliName(alg));
      }
      String role =
          isSignatureAlg(alg) ? roleForKind(kind) : alg == PqAlgId.LAV_128_FS ? "vrf" : "kes";
      byte[] seed;
      if (seedHex != null) {
        seed = hexBytes(seedHex, "--seed-hex");
        checkSeed(alg, seed);
      } else if (entropyHex != null) {
        byte[] entropy = hexBytes(entropyHex, "--entropy-hex");
        if (entropy.length < 16) {
          throw new Refusal("--entropy-hex must be at least 16 bytes");
        }
        seed = deriveSeedFromEntropy(entropy, role, account, index, seedSize(alg));
      } else if (mnemonicGiven) {
        String phrase =
            mnemonicPhrase != null
                ? mnemonicPhrase
                : Files.readString(mnemonicFile, StandardCharsets.UTF_8).trim();
        byte[] entropy;
        try {
          entropy = Bip39English.entropyFromMnemonic(phrase);
        } catch (IllegalArgumentException badMnemonic) {
          throw new Refusal(badMnemonic.getMessage());
        }
        seed =
            deriveSeedFromEntropy(
                entropy,
                role,
                account,
                index,
                seedSize(alg),
                mnemonicPassword.getBytes(StandardCharsets.UTF_8));
        Arrays.fill(entropy, (byte) 0);
      } else {
        seed = randomSeed(alg);
      }
      try {
        if (isSignatureAlg(alg)) {
          SigSkey key = new SigSkey(alg, kind, seed);
          if (profile == PqProfile.IOG) {
            writeSigKeyFilesIog(skeyOut, vkeyOut, key);
            out.println("alg       " + algCliName(alg));
            out.println("profile   iog");
            out.println("kind      " + kind);
            out.println("key_hash  " + HEX.formatHex(rawCredentialHash(rawPublicKey(key))));
          } else {
            writeSigKeyFiles(skeyOut, vkeyOut, key);
            out.println("alg       " + algCliName(alg));
            out.println("kind      " + kind);
            out.println("key_hash  " + HEX.formatHex(key.keyHash()));
          }
        } else if (alg == PqAlgId.LAV_128_FS) {
          writeLavKeyFiles(skeyOut, vkeyOut, seed, vrfSeed);
          out.println("alg       lav");
          out.println(
              "vrf_key_hash " + HEX.formatHex(vrfKeyHash(lavVerificationKeyObject(vrfSeed, seed))));
        } else if (alg == PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44) {
          IogMlDsaSum6Kes key = IogMlDsaSum6Kes.keyGen(seed);
          writeIogKesKeyFiles(skeyOut, vkeyOut, key);
          out.println("alg       " + algCliName(alg));
          out.println("profile   iog");
          out.println("kes_vk    " + HEX.formatHex(key.publicKey()));
          out.println("period    " + key.period());
        } else {
          PqSum6Kes key = kesKey(alg, seed);
          writeKesKeyFiles(skeyOut, vkeyOut, key);
          out.println("alg       " + algCliName(alg));
          out.println("kes_vk    " + HEX.formatHex(key.publicKey()));
          out.println("period    " + key.period());
        }
        out.println("skey      " + skeyOut);
        out.println("vkey      " + vkeyOut);
        return 0;
      } catch (java.nio.file.FileAlreadyExistsException exists) {
        throw new Refusal("refusing to replace an existing key file: " + exists.getFile());
      }
    } catch (Refusal | IllegalArgumentException | IllegalStateException refused) {
      return pqError(err, "pq-keygen", refused);
    }
  }

  /**
   * {@code pq-address --type base|enterprise|reward --payment-vkey-file FILE --stake-vkey-file FILE
   * --network-id 0|1}. Base needs both keys, enterprise the payment key, reward the stake key.
   */
  static int address(List<String> args, PrintStream out, PrintStream err) throws IOException {
    try {
      String type = "base";
      PqProfile profile = PqProfile.DINGO;
      Path paymentFile = null;
      Path stakeFile = null;
      int networkId = 0;
      for (int i = 0; i < args.size(); i++) {
        String flag = args.get(i);
        switch (flag) {
          case "--profile" -> profile = parseProfileFlag(value(args, ++i, flag), flag);
          case "--type" -> type = value(args, ++i, flag);
          case "--payment-vkey-file" -> paymentFile = Path.of(value(args, ++i, flag));
          case "--stake-vkey-file" -> stakeFile = Path.of(value(args, ++i, flag));
          case "--network-id" -> {
            String v = value(args, ++i, flag);
            if (!v.equals("0") && !v.equals("1")) {
              throw new Refusal("--network-id needs 0 (testnet) or 1 (mainnet)");
            }
            networkId = Integer.parseInt(v);
          }
          default -> throw new Refusal("unknown pq-address flag: " + flag);
        }
      }
      if (!type.equals("base") && !type.equals("enterprise") && !type.equals("reward")) {
        throw new Refusal("--type must be base|enterprise|reward, not " + type);
      }
      PqAlgId[] algOut = new PqAlgId[1];
      String[] kindOut = new String[1];
      byte[] paymentObject = null;
      byte[] stakeObject = null;
      boolean iog = profile == PqProfile.IOG;
      if (!type.equals("reward")) {
        if (paymentFile == null) {
          throw new Refusal("--payment-vkey-file is required for a " + type + " address");
        }
        paymentObject =
            iog
                ? parseSigVkeyFileIog(paymentFile, algOut, kindOut)
                : parseSigVkeyFile(paymentFile, algOut, kindOut);
      }
      if (!type.equals("enterprise")) {
        if (stakeFile == null) {
          throw new Refusal("--stake-vkey-file is required for a " + type + " address");
        }
        stakeObject =
            iog
                ? parseSigVkeyFileIog(stakeFile, algOut, kindOut)
                : parseSigVkeyFile(stakeFile, algOut, kindOut);
      }
      if (iog) {
        // IOG credentials hash the raw key bytes, never a CIP-0206 object.
        String iogAddress;
        if (type.equals("base")) {
          iogAddress =
              baseAddressFromHashes(
                  rawCredentialHash(paymentObject), rawCredentialHash(stakeObject), networkId);
          out.println("payment_hash " + HEX.formatHex(rawCredentialHash(paymentObject)));
          out.println("stake_hash   " + HEX.formatHex(rawCredentialHash(stakeObject)));
        } else if (type.equals("enterprise")) {
          iogAddress = enterpriseAddressFromHashes(rawCredentialHash(paymentObject), networkId);
          out.println("payment_hash " + HEX.formatHex(rawCredentialHash(paymentObject)));
        } else {
          iogAddress = rewardAddressFromHashes(rawCredentialHash(stakeObject), networkId);
          out.println("stake_hash   " + HEX.formatHex(rawCredentialHash(stakeObject)));
        }
        out.println("address " + iogAddress);
        return 0;
      }
      String address;
      if (type.equals("base")) {
        address = baseAddress(paymentObject, stakeObject, networkId);
        out.println("payment_hash " + HEX.formatHex(credentialHash(paymentObject)));
        out.println("stake_hash   " + HEX.formatHex(credentialHash(stakeObject)));
      } else if (type.equals("enterprise")) {
        address = enterpriseAddress(paymentObject, networkId);
        out.println("payment_hash " + HEX.formatHex(credentialHash(paymentObject)));
      } else {
        address = rewardAddress(stakeObject, networkId);
        out.println("stake_hash   " + HEX.formatHex(credentialHash(stakeObject)));
      }
      out.println("address " + address);
      return 0;
    } catch (Refusal | IllegalArgumentException | IllegalStateException refused) {
      return pqError(err, "pq-address", refused);
    }
  }

  /**
   * {@code pq-sign --tx-hash HEX32 --skey FILE … --out-file FILE}: sign the 32-byte transaction
   * hash with each PQ signing key and write the CBOR witness array {@code [[vkey, signature], …]}
   * (hex) to the out file. Every witness is self-verified before writing.
   */
  static int sign(List<String> args, PrintStream out, PrintStream err) throws IOException {
    try {
      String txHashHex = null;
      PqProfile profile = PqProfile.DINGO;
      List<Path> skeys = new ArrayList<>();
      Path outFile = null;
      for (int i = 0; i < args.size(); i++) {
        String flag = args.get(i);
        switch (flag) {
          case "--profile" -> profile = parseProfileFlag(value(args, ++i, flag), flag);
          case "--tx-hash" -> txHashHex = value(args, ++i, flag);
          case "--skey" -> skeys.add(Path.of(value(args, ++i, flag)));
          case "--out-file" -> outFile = Path.of(value(args, ++i, flag));
          default -> throw new Refusal("unknown pq-sign flag: " + flag);
        }
      }
      if (txHashHex == null) {
        throw new Refusal("--tx-hash is required");
      }
      byte[] txHash = hexBytes(txHashHex, "--tx-hash");
      if (txHash.length != 32) {
        throw new Refusal("--tx-hash must be 32 bytes, got " + txHash.length);
      }
      if (skeys.isEmpty()) {
        throw new Refusal("at least one --skey is required");
      }
      if (outFile == null) {
        throw new Refusal("--out-file is required");
      }
      List<byte[][]> witnesses = new ArrayList<>();
      List<String> lines = new ArrayList<>();
      for (Path skeyFile : skeys) {
        SigSkey key;
        try {
          key =
              profile == PqProfile.IOG ? parseSigSkeyFileIog(skeyFile) : parseSigSkeyFile(skeyFile);
        } catch (IllegalArgumentException notSig) {
          throw new Refusal(
              skeyFile + " is not a post-quantum signature signing key: " + notSig.getMessage());
        }
        if (profile == PqProfile.IOG) {
          witnesses.add(witnessIog(key, txHash));
          lines.add(
              "witness "
                  + HEX.formatHex(rawCredentialHash(rawPublicKey(key)))
                  + " "
                  + algCliName(key.alg()));
        } else {
          witnesses.add(witness(key, txHash));
          lines.add("witness " + HEX.formatHex(key.keyHash()) + " " + algCliName(key.alg()));
        }
      }
      try {
        Files.writeString(
            outFile,
            HEX.formatHex(witnessesCbor(witnesses)) + System.lineSeparator(),
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE);
      } catch (java.nio.file.FileAlreadyExistsException exists) {
        throw new Refusal("refusing to replace an existing witness file: " + outFile);
      }
      out.println("tx_hash " + HEX.formatHex(txHash));
      for (String line : lines) {
        out.println(line);
      }
      out.println("witnesses " + witnesses.size() + " written to " + outFile);
      return 0;
    } catch (Refusal | IllegalArgumentException | IllegalStateException refused) {
      return pqError(err, "pq-sign", refused);
    }
  }

  /**
   * {@code pq-opcert --cold-skey FILE (--kes-vkey-hex HEX32 | --kes-vkey-file FILE) --issue-counter
   * N --kes-period N --out-file FILE}: issue a PQ operational certificate into a {@code
   * NodeOperationalCertificate} TextEnvelope.
   */
  static int opcert(List<String> args, PrintStream out, PrintStream err) throws IOException {
    try {
      Path coldSkey = null;
      PqProfile profile = PqProfile.DINGO;
      String kesVkHex = null;
      Path kesVkFile = null;
      Long issueCounter = null;
      Long kesPeriod = null;
      Path outFile = null;
      for (int i = 0; i < args.size(); i++) {
        String flag = args.get(i);
        switch (flag) {
          case "--profile" -> profile = parseProfileFlag(value(args, ++i, flag), flag);
          case "--cold-skey" -> coldSkey = Path.of(value(args, ++i, flag));
          case "--kes-vkey-hex" -> kesVkHex = value(args, ++i, flag);
          case "--kes-vkey-file" -> kesVkFile = Path.of(value(args, ++i, flag));
          case "--issue-counter" -> issueCounter = unsigned(value(args, ++i, flag), flag);
          case "--kes-period" -> kesPeriod = unsigned(value(args, ++i, flag), flag);
          case "--out-file" -> outFile = Path.of(value(args, ++i, flag));
          default -> throw new Refusal("unknown pq-opcert flag: " + flag);
        }
      }
      if (coldSkey == null) {
        throw new Refusal("--cold-skey is required");
      }
      if ((kesVkHex == null) == (kesVkFile == null)) {
        throw new Refusal("exactly one of --kes-vkey-hex and --kes-vkey-file is required");
      }
      if (issueCounter == null) {
        throw new Refusal("--issue-counter is required");
      }
      if (kesPeriod == null) {
        throw new Refusal("--kes-period is required");
      }
      if (outFile == null) {
        throw new Refusal("--out-file is required");
      }
      SigSkey cold;
      try {
        cold =
            profile == PqProfile.IOG ? parseSigSkeyFileIog(coldSkey) : parseSigSkeyFile(coldSkey);
      } catch (IllegalArgumentException notSig) {
        throw new Refusal(
            coldSkey + " is not a post-quantum signature signing key: " + notSig.getMessage());
      }
      byte[] hotVk;
      if (kesVkHex != null) {
        hotVk = hexBytes(kesVkHex, "--kes-vkey-hex");
        if (hotVk.length != 32) {
          throw new Refusal("--kes-vkey-hex must be 32 bytes");
        }
      } else {
        hotVk =
            profile == PqProfile.IOG ? parseIogKesVkeyFile(kesVkFile) : parseKesVkeyFile(kesVkFile);
      }
      OpCertIssued issued =
          profile == PqProfile.IOG
              ? issueOpCertIog(cold, hotVk, issueCounter, kesPeriod)
              : issueOpCert(cold, hotVk, issueCounter, kesPeriod);
      try {
        writeEnvelope(
            outFile,
            "NodeOperationalCertificate",
            "Node Operational Certificate",
            issued.certCbor());
      } catch (java.nio.file.FileAlreadyExistsException exists) {
        throw new Refusal("refusing to replace an existing certificate file: " + outFile);
      }
      out.println(
          "pool          "
              + HEX.formatHex(
                  profile == PqProfile.IOG
                      ? rawCredentialHash(issued.coldVkeyObject())
                      : credentialHash(issued.coldVkeyObject())));
      out.println("cold_alg      " + algCliName(cold.alg()));
      out.println("issue_counter " + issueCounter);
      out.println("kes_period    " + kesPeriod);
      out.println("certificate   " + outFile);
      return 0;
    } catch (Refusal | IllegalArgumentException | IllegalStateException refused) {
      return pqError(err, "pq-opcert", refused);
    }
  }
}
