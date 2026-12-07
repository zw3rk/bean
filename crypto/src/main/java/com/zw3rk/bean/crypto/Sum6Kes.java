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

import java.util.Arrays;

/**
 * {@code Sum6KES Ed25519 Blake2b_256} — Cardano's StandardCrypto KES. This is <em>not</em> a
 * primitive: it is the Malkin–Micciancio–Miner (MMM) binary-tree sum composition over a
 * single-period Ed25519 leaf, exactly as cardano-base builds it (we compose vetted primitives —
 * Ed25519 and Blake2b — per rule 10).
 *
 * <p>A {@code Sum_n} key spans {@code 2^n} evolving periods; {@code Sum6} gives {@code 64}. Forward
 * security comes from <em>evolution</em>: {@link #update} advances to the next period and drops the
 * spent subtree's key, so an earlier period can no longer be signed. The verification key of a node
 * is {@code Blake2b256(vk0 ‖ vk1)}; a signature is {@code sigma ‖ vk0 ‖ vk1} recursively, so a
 * {@code Sum6} signature is {@code 448} bytes ({@code 64}-byte Ed25519 signature + 6 × two 32-byte
 * verification keys). Layout and seed expansion verified against cardano-base ({@code
 * Cardano.Crypto.KES.Sum} / {@code Single}); see lode/research/crypto/vrf-kes.md.
 *
 * <p><b>Forward-secure erasure:</b> {@link #update} and {@link #genKey} <em>do</em> zeroize spent
 * secret material in place — the consumed left subtree and the seeds used to derive it — so an
 * evolved key cannot reconstruct an earlier period (see {@code zeroize}). The residual gap versus
 * cardano-base is that keys live on the <em>GC-managed Java heap</em> rather than mlocked memory,
 * so a garbage-collector relocation may leave a copy the in-place {@code Arrays.fill} cannot reach;
 * off-heap (MemorySegment) zeroizable storage for KES secrets is a hardening tracked for the
 * storage milestone (CRY-7). On-disk {@code kes.skey} is loaded at period 0 and not rewritten as
 * the in-memory key evolves, so operators must rotate KES keys per the SPO runbook.
 */
public final class Sum6Kes {

  private Sum6Kes() {}

  /** Tree depth: {@code Sum6}. */
  public static final int LEVEL = 6;

  /** Number of evolving periods, {@code 2^LEVEL}. */
  public static final int PERIODS = 1 << LEVEL; // 64

  /** Seed and verification-key size (bytes). */
  public static final int SEED_SIZE = 32;

  public static final int VERIFICATION_KEY_SIZE = 32;

  /** Serialized signature size: {@code 64 + 64*LEVEL}. */
  public static final int SIGNATURE_SIZE =
      Ed25519.SIGNATURE_SIZE + 2 * VERIFICATION_KEY_SIZE * LEVEL;

  /**
   * Serialized signing-key size, {@code 32 + LEVEL*96 = 608} — cardano-base's {@code
   * rawSerialiseSignKeyKES} layout: a 32-byte leaf seed followed by, per level, the right subtree's
   * 32-byte seed and the two 32-byte child verification keys.
   */
  public static final int SIGNING_KEY_SIZE =
      SEED_SIZE + LEVEL * (SEED_SIZE + 2 * VERIFICATION_KEY_SIZE);

  /**
   * An opaque KES signing key, positioned at some period.
   *
   * <p><b>Important:</b> Byte arrays returned by record accessors ({@code secretKey()}, {@code
   * rightSeed()}, {@code vk0()}, {@code vk1()}) are <em>internal references</em> and <b>MUST NOT be
   * modified by callers</b>. Forward security depends on in-place zeroization of spent material —
   * any external mutation corrupts this guarantee and may let a spent key produce valid signatures.
   * Callers that need to inspect these arrays should {@code .clone()} them first.
   */
  public sealed interface SignKey permits Leaf, Node {}

  /**
   * A single-period leaf: the Ed25519 secret key (the period's key). The returned {@code
   * secretKey()} array is an internal reference — do not modify it.
   */
  private record Leaf(byte[] secretKey) implements SignKey {}

  /**
   * A sum node: the active subtree key, the right subtree's seed, and both child vkeys. The
   * returned arrays are internal references — do not modify them.
   */
  private record Node(SignKey sub, byte[] rightSeed, byte[] vk0, byte[] vk1) implements SignKey {}

  /** Generate a fresh {@code Sum6} key (at period 0) from a 32-byte seed. */
  public static SignKey genKey(byte[] seed) {
    if (seed.length != SEED_SIZE) {
      throw new IllegalArgumentException(
          "seed must be " + SEED_SIZE + " bytes, was " + seed.length);
    }
    return genKey(LEVEL, seed);
  }

  /** The 32-byte verification key for a signing key. */
  public static byte[] verificationKey(SignKey key) {
    return deriveVerKey(LEVEL, key);
  }

  /**
   * Sign {@code message} at the key's current {@code period} (the key must be at that period).
   *
   * <p>HC77: a period outside {@code [0, PERIODS)} throws {@link IllegalArgumentException}. The
   * recursion halves the period per level and the Ed25519 leaf never reads what is left, so an
   * out-of-range period used to yield a signature no verifier accepts ({@link #verify} refuses the
   * same range). Upstream's leaf asserts {@code t == 0} (cardano-base fbfb3f05 cardano-crypto-class
   * Cardano/Crypto/KES/Single.hs:124-126, {@code signKES}).
   */
  public static byte[] sign(SignKey key, int period, byte[] message) {
    if (period < 0 || period >= PERIODS) {
      throw new IllegalArgumentException(
          "KES period " + period + " is outside [0, " + PERIODS + ")");
    }
    return sign(LEVEL, key, period, message);
  }

  /** Verify a {@code Sum6} signature against {@code verKey} for {@code period}. */
  public static boolean verify(byte[] verKey, int period, byte[] message, byte[] signature) {
    if (signature == null || verKey == null || message == null) {
      return false; // AD188: never throw, as the Ed25519 verifier
    }
    if (signature.length != SIGNATURE_SIZE || verKey.length != VERIFICATION_KEY_SIZE) {
      return false;
    }
    if (period < 0 || period >= PERIODS) {
      return false;
    }
    return verify(LEVEL, verKey, period, message, signature);
  }

  /**
   * Evolve {@code key} from {@code period} to {@code period + 1}, returning the new key, or {@code
   * null} once the final period ({@code PERIODS - 1}) is exhausted.
   *
   * <p><b>This consumes {@code key}:</b> the spent secret material it shared is zeroized in place
   * for forward security, so the passed key must be discarded — only the returned key is valid, and
   * the spent period can no longer be signed (matching cardano-base's {@code updateKES}).
   */
  public static SignKey update(SignKey key, int period) {
    return update(LEVEL, key, period);
  }

  /**
   * Serialize a signing key to cardano-base's {@code rawSerialiseSignKeyKES} layout ({@link
   * #SIGNING_KEY_SIZE} bytes) — the inverse of {@link #deserialize}. Lets us export a key in the
   * format a cardano-node {@code kes.skey} uses.
   */
  public static byte[] serialize(SignKey key) {
    byte[] out = new byte[SIGNING_KEY_SIZE];
    serialize(LEVEL, key, out, 0);
    return out;
  }

  /**
   * Load a signing key from cardano-base's {@code rawSerialiseSignKeyKES} layout — e.g. the bytes
   * inside a cardano-node {@code kes.skey} (a freshly issued key is at period 0). Lets cardano-bean
   * forge as a pool whose KES key was generated by cardano-cli.
   */
  public static SignKey deserialize(byte[] bytes) {
    if (bytes.length != SIGNING_KEY_SIZE) {
      throw new IllegalArgumentException(
          "KES signing key must be " + SIGNING_KEY_SIZE + " bytes, was " + bytes.length);
    }
    return deserialize(LEVEL, bytes, 0);
  }

  // ----- recursive composition (level 0 = Ed25519 leaf, level n = sum node) -----

  private static int serialize(int level, SignKey key, byte[] out, int off) {
    if (level == 0) {
      byte[] sk = ((Leaf) key).secretKey();
      System.arraycopy(sk, 0, out, off, SEED_SIZE);
      return off + SEED_SIZE;
    }
    Node node = (Node) key;
    int p = serialize(level - 1, node.sub(), out, off);
    System.arraycopy(node.rightSeed(), 0, out, p, SEED_SIZE);
    p += SEED_SIZE;
    System.arraycopy(node.vk0(), 0, out, p, VERIFICATION_KEY_SIZE);
    p += VERIFICATION_KEY_SIZE;
    System.arraycopy(node.vk1(), 0, out, p, VERIFICATION_KEY_SIZE);
    return p + VERIFICATION_KEY_SIZE;
  }

  private static SignKey deserialize(int level, byte[] bytes, int off) {
    if (level == 0) {
      return new Leaf(Arrays.copyOfRange(bytes, off, off + SEED_SIZE));
    }
    int subSize = SEED_SIZE + (level - 1) * (SEED_SIZE + 2 * VERIFICATION_KEY_SIZE);
    SignKey sub = deserialize(level - 1, bytes, off);
    int p = off + subSize;
    byte[] rightSeed = Arrays.copyOfRange(bytes, p, p + SEED_SIZE);
    byte[] vk0 = Arrays.copyOfRange(bytes, p + SEED_SIZE, p + SEED_SIZE + VERIFICATION_KEY_SIZE);
    byte[] vk1 =
        Arrays.copyOfRange(
            bytes,
            p + SEED_SIZE + VERIFICATION_KEY_SIZE,
            p + SEED_SIZE + 2 * VERIFICATION_KEY_SIZE);
    return new Node(sub, rightSeed, vk0, vk1);
  }

  private static SignKey genKey(int level, byte[] seed) {
    if (level == 0) {
      return new Leaf(seed.clone());
    }
    byte[][] seeds = expandSeed(seed);
    SignKey sub = genKey(level - 1, seeds[0]);
    byte[] vk0 = deriveVerKey(level - 1, sub);
    // The right subtree is built only to derive vk1; its secrets are not retained (only the seed
    // is, to regenerate it on evolution), so wipe the throwaway subtree and the spent left seed —
    // none of these are referenced by the node we return (forward security at keygen).
    SignKey rightForVk1 = genKey(level - 1, seeds[1]);
    byte[] vk1 = deriveVerKey(level - 1, rightForVk1);
    zeroize(rightForVk1);
    byte[] rightSeed = seeds[1].clone();
    Arrays.fill(seeds[0], (byte) 0);
    Arrays.fill(seeds[1], (byte) 0);
    return new Node(sub, rightSeed, vk0, vk1);
  }

  private static byte[] deriveVerKey(int level, SignKey key) {
    if (level == 0) {
      return Ed25519.derivePublicKey(((Leaf) key).secretKey());
    }
    Node node = (Node) key;
    return hashPair(node.vk0(), node.vk1());
  }

  private static byte[] sign(int level, SignKey key, int t, byte[] message) {
    if (level == 0) {
      return Ed25519.sign(((Leaf) key).secretKey(), message);
    }
    Node node = (Node) key;
    int half = 1 << (level - 1);
    byte[] sigma = sign(level - 1, node.sub(), t < half ? t : t - half, message);
    return concat(sigma, node.vk0(), node.vk1());
  }

  private static boolean verify(int level, byte[] verKey, int t, byte[] message, byte[] signature) {
    // Iterative descent from the root: at each level the signature carries the two child
    // verification keys right after the sub-signature, and the active verification key is either
    // the root key (first level) or one of those slices — no recursive array slicing. The (t,
    // activeVk) updates below select exactly the child the recursion took (halving t past each
    // level), so the verdict — including the leaf Ed25519 verify — is identical.
    byte[] pair = new byte[2 * VERIFICATION_KEY_SIZE];
    byte[] activeVkBuf = verKey;
    int activeVkOff = 0;
    for (int l = level; l >= 1; l--) {
      int subSigSize = signatureSize(l - 1);
      int vk0Off = subSigSize;
      int vk1Off = subSigSize + VERIFICATION_KEY_SIZE;
      System.arraycopy(signature, vk0Off, pair, 0, VERIFICATION_KEY_SIZE);
      System.arraycopy(signature, vk1Off, pair, VERIFICATION_KEY_SIZE, VERIFICATION_KEY_SIZE);
      byte[] expectedVk = Blake2b.hash256(pair);
      if (!Arrays.equals(
          expectedVk,
          0,
          VERIFICATION_KEY_SIZE,
          activeVkBuf,
          activeVkOff,
          activeVkOff + VERIFICATION_KEY_SIZE)) {
        return false;
      }
      int half = 1 << (l - 1);
      if (t < half) {
        activeVkBuf = signature;
        activeVkOff = vk0Off;
      } else {
        activeVkBuf = signature;
        activeVkOff = vk1Off;
        t = t - half;
      }
    }
    byte[] leafVk =
        Arrays.copyOfRange(activeVkBuf, activeVkOff, activeVkOff + VERIFICATION_KEY_SIZE);
    byte[] sig0 = Arrays.copyOfRange(signature, 0, Ed25519.SIGNATURE_SIZE);
    return Ed25519.verify(leafVk, message, sig0);
  }

  /** The serialized size of a level-{@code l} sum signature. */
  private static int signatureSize(int l) {
    return Ed25519.SIGNATURE_SIZE + 2 * VERIFICATION_KEY_SIZE * l;
  }

  private static SignKey update(int level, SignKey key, int t) {
    if (level == 0) {
      zeroize(key); // final exhaustion consumes the leaf, including retained aliases
      return null; // a single-period leaf cannot evolve
    }
    Node node = (Node) key;
    int half = 1 << (level - 1);
    if (t + 1 == half) {
      // Cross into the right subtree: regenerate it from its seed, then destroy the spent material
      // so a memory disclosure cannot recover a passed period's key (forward security — as
      // cardano-base's updateKES forgets the old key). genKey derives from the seed without
      // retaining it, and the new node references neither the old left subtree nor the old seed, so
      // both are unshared and safe to wipe; the old key is consumed by this call.
      SignKey right = genKey(level - 1, node.rightSeed());
      zeroize(node.sub()); // the left subtree is fully spent
      Arrays.fill(node.rightSeed(), (byte) 0); // the right seed has been consumed
      return new Node(right, new byte[SEED_SIZE], node.vk0(), node.vk1());
    }
    SignKey sub = update(level - 1, node.sub(), t < half ? t : t - half);
    // Carry the still-unspent right seed and the (public) child vkeys forward BY REFERENCE, not by
    // cloning. This call consumes the passed key (its structure is discarded per the contract), so
    // there is no aliasing hazard, and cloning the right seed on every evolution only multiplied
    // un-wipeable heap copies of live secret seed material (LOWLVL-10). The right seed stays shared
    // by the current key until this level's crossing regenerates from it and wipes it in place (the
    // crossing branch above), so exactly one copy exists at any time. The crossing branch already
    // reuses node.vk0()/node.vk1() by reference — match it. Signatures are byte-identical: the seed
    // value and the vkeys are unchanged; only their sharing is.
    return sub == null ? null : new Node(sub, node.rightSeed(), node.vk0(), node.vk1());
  }

  /**
   * Recursively wipe the <em>secret</em> material of a spent signing-key subtree — leaf secret keys
   * and the still-unused right-subtree seeds. The verification keys are public (and may be shared
   * with the retained key), so they are left untouched.
   */
  private static void zeroize(SignKey key) {
    if (key instanceof Leaf leaf) {
      Arrays.fill(leaf.secretKey(), (byte) 0);
    } else if (key instanceof Node node) {
      zeroize(node.sub());
      Arrays.fill(node.rightSeed(), (byte) 0);
    }
  }

  /** Seed expansion: {@code (Blake2b256(0x01 ‖ seed), Blake2b256(0x02 ‖ seed))}. */
  private static byte[][] expandSeed(byte[] seed) {
    return new byte[][] {
      Blake2b.hash256(prepend((byte) 1, seed)), Blake2b.hash256(prepend((byte) 2, seed))
    };
  }

  private static byte[] hashPair(byte[] vk0, byte[] vk1) {
    byte[] pair = new byte[2 * VERIFICATION_KEY_SIZE];
    System.arraycopy(vk0, 0, pair, 0, VERIFICATION_KEY_SIZE);
    System.arraycopy(vk1, 0, pair, VERIFICATION_KEY_SIZE, VERIFICATION_KEY_SIZE);
    return Blake2b.hash256(pair);
  }

  private static byte[] prepend(byte b, byte[] tail) {
    byte[] out = new byte[tail.length + 1];
    out[0] = b;
    System.arraycopy(tail, 0, out, 1, tail.length);
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] p : parts) {
      total += p.length;
    }
    byte[] out = new byte[total];
    int off = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, off, p.length);
      off += p.length;
    }
    return out;
  }
}
