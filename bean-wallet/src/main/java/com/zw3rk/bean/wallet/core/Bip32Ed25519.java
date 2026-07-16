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
package com.zw3rk.bean.wallet.core;

import com.zw3rk.bean.crypto.sodium.SodiumBip32Ed25519;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator;
import org.bouncycastle.crypto.params.KeyParameter;

/**
 * BIP32-Ed25519 hierarchical deterministic key derivation — the <b>real</b> Cardano
 * CIP-1852 / Icarus (V2) scheme, byte-for-byte with the reference (cardano-crypto
 * {@code cbits/encrypted_sign.c} / {@code ed25519.c} → cardano-addresses).
 *
 * <p>Unlike standard BIP-32, keys are <b>64-byte extended keys</b> {@code kL‖kR} (a clamped Ed25519
 * scalar plus a nonce seed), not 32-byte RFC-8032 seeds. The public key is the point
 * {@code A = [kL]·B} (not {@code SHA-512(seed)}). Child derivation adds a scaled HMAC output onto the
 * parent scalar; indices are serialized <b>little-endian</b>. These are the exact properties a
 * predecessor bespoke implementation got wrong (WALLET-2 / D4), producing addresses no other Cardano
 * wallet could reproduce.
 *
 * <p><b>Master (Icarus).</b> From BIP-39 <em>entropy</em> (not the mnemonic seed):
 * {@code out = PBKDF2-HMAC-SHA512(password = passphrase, salt = entropy, c = 4096, dkLen = 96)};
 * {@code kL = out[0..32]} clamped ({@code &= 0xF8}; {@code [31] &= 0x1F}; {@code [31] |= 0x40} — the
 * Icarus "force-3rd-bit" clamp), {@code kR = out[32..64]}, {@code chainCode = out[64..96]}.
 *
 * <p><b>Child.</b> With {@code Z = HMAC-SHA512(cc, T_Z ‖ P ‖ LE32(i))} and
 * {@code C = HMAC-SHA512(cc, T_C ‖ P ‖ LE32(i))}:
 * <ul>
 *   <li>hardened ({@code i ≥ 2^31}): {@code P = kL‖kR}, tags {@code T_Z=0x00}, {@code T_C=0x01};
 *   <li>non-hardened: {@code P = A} (parent public key), tags {@code T_Z=0x02}, {@code T_C=0x03};
 * </ul>
 * {@code kL' = kL + 8·trunc28(Z[0..32])} (256-bit LE add, carry-out dropped),
 * {@code kR' = Z[32..64] + kR (mod 2^256)}, {@code cc' = C[32..64]}.
 *
 * <p>The curve operations ({@code [kL]·B}, extended signing) that BouncyCastle cannot express are
 * confined to {@link SodiumBip32Ed25519} (libsodium, rule 10); everything here is HMAC / PBKDF2 /
 * SHA-512 (JCA + BouncyCastle) and integer scalar arithmetic.
 *
 * <p>References: Ed25519_BIP.pdf (BIP32-Ed25519); CIP-0003 (Icarus); CIP-1852; reference
 * input-output-hk/cardano-crypto. See {@code lode/research/crypto/bip32-ed25519-hd-derivation.md}.
 */
public final class Bip32Ed25519 {

  private Bip32Ed25519() {}

  // HMAC message tags (cardano-crypto encrypted_sign.c TAG_DERIVE_*).
  private static final byte TAG_Z_HARDENED = 0x00;
  private static final byte TAG_CC_HARDENED = 0x01;
  private static final byte TAG_Z_NORMAL = 0x02;
  private static final byte TAG_CC_NORMAL = 0x03;

  /** Icarus master-key iteration count / output length. */
  private static final int PBKDF2_ITERATIONS = 4096;
  private static final int MASTER_KEY_LEN = 96; // kL(32) ‖ kR(32) ‖ chainCode(32)

  /**
   * Derive the Icarus master extended key from BIP-39 entropy and a generation passphrase (the
   * "second factor"; empty for the common case and for the cardano-addresses vectors).
   */
  public static ExtendedKey fromEntropy(byte[] entropy, String passphrase) {
    if (entropy == null || entropy.length < 16) {
      throw new IllegalArgumentException("entropy must be at least 16 bytes");
    }
    byte[] pw = (passphrase == null ? "" : passphrase).getBytes(StandardCharsets.UTF_8);
    byte[] out = pbkdf2HmacSha512(pw, entropy, PBKDF2_ITERATIONS, MASTER_KEY_LEN);
    byte[] key = new byte[64];
    System.arraycopy(out, 0, key, 0, 64);
    // Icarus clamp: clear low 3 bits of kL[0]; clear the 3 highest bits of kL[31]; set bit 6.
    key[0] &= (byte) 0xF8;
    key[31] &= (byte) 0x1F;
    key[31] |= (byte) 0x40;
    byte[] chainCode = new byte[32];
    System.arraycopy(out, 64, chainCode, 0, 32);
    return new ExtendedKey(key, chainCode);
  }

  /** Derive the Icarus master key with an empty generation passphrase. */
  public static ExtendedKey fromEntropy(byte[] entropy) {
    return fromEntropy(entropy, "");
  }

  /** Derive a hardened child (path components ending with {@code '} — purpose/coin_type/account). */
  public static ExtendedKey deriveHardened(ExtendedKey parent, long index) {
    if (index < 0 || index >= (1L << 31)) {
      throw new IllegalArgumentException("hardened index must be in [0, 2^31): " + index);
    }
    long hardened = index | 0x80000000L;
    byte[] le = le32(hardened);
    // P = kL‖kR (the 64-byte extended private key).
    byte[] z = hmac(parent.chainCode(), TAG_Z_HARDENED, parent.key(), le);
    byte[] c = hmac(parent.chainCode(), TAG_CC_HARDENED, parent.key(), le);
    return combine(parent, z, c);
  }

  /** Derive a non-hardened child (role / address index) via the parent public key. */
  public static ExtendedKey deriveNonHardened(ExtendedKey parent, long index) {
    if (index < 0 || index >= (1L << 31)) {
      throw new IllegalArgumentException("non-hardened index must be in [0, 2^31): " + index);
    }
    byte[] a = derivePublicKey(parent); // A = [kL]·B
    byte[] le = le32(index);
    byte[] z = hmac(parent.chainCode(), TAG_Z_NORMAL, a, le);
    byte[] c = hmac(parent.chainCode(), TAG_CC_NORMAL, a, le);
    return combine(parent, z, c);
  }

  /** The 32-byte Ed25519 public key {@code A = [kL]·B} for this extended key. */
  public static byte[] derivePublicKey(ExtendedKey key) {
    return SodiumBip32Ed25519.pointFromScalar(key.kL());
  }

  /** A 64-byte Ed25519 signature over {@code message} under this extended key's public key. */
  public static byte[] sign(ExtendedKey key, byte[] message) {
    return SodiumBip32Ed25519.signExtended(key.kL(), key.kR(), message);
  }

  // ---- internals -----------------------------------------------------------

  /** Assemble a child from the two HMAC outputs Z (scalar/right add) and C (chain code). */
  private static ExtendedKey combine(ExtendedKey parent, byte[] z, byte[] c) {
    byte[] childKey = new byte[64];
    addLeft(childKey, z, parent.key()); // kL' = 8·trunc28(Z_L) + kL
    addRight(childKey, z, parent.key()); // kR' = Z_R + kR (mod 2^256)
    byte[] childCc = new byte[32];
    System.arraycopy(c, 32, childCc, 0, 32); // right half of C
    return new ExtendedKey(childKey, childCc);
  }

  /**
   * {@code res[0..32] = 8·trunc28(z) + parentKey[0..32]} (mod 2^256, carry-out dropped). Mirrors
   * cardano-crypto {@code multiply8_v2(_, z, 28)} + {@code scalar_add_no_overflow}.
   */
  private static void addLeft(byte[] res, byte[] z, byte[] parentKey) {
    byte[] zl8 = new byte[32];
    int prevAcc = 0;
    for (int i = 0; i < 28; i++) {
      int zi = z[i] & 0xff;
      zl8[i] = (byte) ((zi << 3) + (prevAcc & 0x7));
      prevAcc = zi >> 5;
    }
    zl8[28] = (byte) ((z[27] & 0xff) >> 5);
    int carry = 0;
    for (int i = 0; i < 32; i++) {
      int r = (zl8[i] & 0xff) + (parentKey[i] & 0xff) + carry;
      res[i] = (byte) r;
      carry = r >>> 8;
    }
  }

  /**
   * {@code res[32..64] = z[32..64] + parentKey[32..64]} (mod 2^256). Mirrors cardano-crypto
   * {@code add_256bits_v2}.
   */
  private static void addRight(byte[] res, byte[] z, byte[] parentKey) {
    int carry = 0;
    for (int i = 0; i < 32; i++) {
      int r = (z[32 + i] & 0xff) + (parentKey[32 + i] & 0xff) + carry;
      res[32 + i] = (byte) r;
      carry = r >>> 8;
    }
  }

  /** HMAC-SHA512(chainCode, tag ‖ body ‖ indexLE). */
  private static byte[] hmac(byte[] chainCode, byte tag, byte[] body, byte[] indexLe) {
    try {
      Mac mac = Mac.getInstance("HmacSHA512");
      mac.init(new SecretKeySpec(chainCode, "HmacSHA512"));
      mac.update(tag);
      mac.update(body);
      mac.update(indexLe);
      return mac.doFinal();
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException("HMAC-SHA512 not available", e);
    }
  }

  /** Little-endian 4-byte serialization of a 32-bit index (V2 derivation). */
  private static byte[] le32(long value) {
    return new byte[] {
      (byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)
    };
  }

  private static byte[] pbkdf2HmacSha512(byte[] password, byte[] salt, int iterations, int dkLen) {
    // BouncyCastle PBKDF2 over raw bytes — unlike JCA's PBEKeySpec it accepts an empty password
    // (the Icarus/cardano-addresses default) and takes byte[] password directly.
    PKCS5S2ParametersGenerator gen = new PKCS5S2ParametersGenerator(new SHA512Digest());
    gen.init(password, salt, iterations);
    return ((KeyParameter) gen.generateDerivedParameters(dkLen * 8)).getKey();
  }
}
