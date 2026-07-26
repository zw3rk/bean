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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Leios committee <b>BLS12-381 voting key</b> (CIP-0164). The Leios testnet signs committee votes
 * with BLS in the <b>min-sig</b> variant — 48-byte G1 signatures, 96-byte G2 public keys (verified
 * live; see {@code LeiosVoteBlsTest}) — and bean's {@link BlsVote} implements exactly that scheme,
 * so this key can both <em>cast</em> votes ({@code LeiosVoter}) and be registered with a relay.
 *
 * <p>Persisted as cardano-style <b>TextEnvelope</b> JSON files in a directory: {@code
 * leios-vote.skey} (the 32-byte seed), {@code leios-vote.vkey} (the G2 public key), {@code
 * leios-vote.pop} (the proof of possession, which defends aggregate verification against rogue-key
 * attacks). The TextEnvelope {@code type} strings are descriptive — the upstream Leios key format
 * is <b>pre-freeze</b>; revisit when IOG settles it.
 *
 * <p><b>Never clobbers existing keys:</b> {@link #writeTo} fails with {@link
 * FileAlreadyExistsException} if any target file already exists, and the secret-key file is written
 * {@code 0600} where the filesystem supports POSIX permissions.
 */
public record LeiosVotingKey(
    byte[] seed, BigInteger secretKey, byte[] publicKey, byte[] proofOfPossession) {

  /** The BLS seed length (bytes) — the IETF BLS KeyGen ikm. */
  public static final int SEED_LENGTH = 32;

  private static final String SKEY = "leios-vote.skey";
  private static final String VKEY = "leios-vote.vkey";
  private static final String POP = "leios-vote.pop";
  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

  public LeiosVotingKey {
    Objects.requireNonNull(seed, "seed");
    Objects.requireNonNull(secretKey, "secretKey");
    Objects.requireNonNull(publicKey, "publicKey");
    Objects.requireNonNull(proofOfPossession, "proofOfPossession");
    if (seed.length != SEED_LENGTH) {
      throw new IllegalArgumentException(
          "Leios voting-key seed must be " + SEED_LENGTH + " bytes, got " + seed.length);
    }
    if (publicKey.length != BlsVote.PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException(
          "Leios voting public key must be "
              + BlsVote.PUBLIC_KEY_SIZE
              + " bytes, got "
              + publicKey.length);
    }
    int popLength = 2 * BlsVote.SIGNATURE_SIZE;
    if (proofOfPossession.length != popLength) {
      throw new IllegalArgumentException(
          "Leios proof of possession must be "
              + popLength
              + " bytes, got "
              + proofOfPossession.length);
    }
    if (secretKey.signum() <= 0) {
      throw new IllegalArgumentException("Leios voting secret key must be positive");
    }
    BigInteger expectedSecret = BlsVote.secretKeyFromSeed(seed);
    if (!secretKey.equals(expectedSecret)) {
      throw new IllegalArgumentException("Leios voting secret key does not match its seed");
    }
    byte[] expectedPublic = BlsVote.publicKey(secretKey);
    if (!Arrays.equals(publicKey, expectedPublic)) {
      throw new IllegalArgumentException("Leios voting public key does not match its secret key");
    }
    byte[] expectedPop = BlsVote.makeLeiosPop(secretKey, publicKey);
    if (!Arrays.equals(proofOfPossession, expectedPop)) {
      throw new IllegalArgumentException("Leios proof of possession does not match its voting key");
    }
    seed = seed.clone();
    publicKey = publicKey.clone();
    proofOfPossession = proofOfPossession.clone();
  }

  /** Derive the full key (secret, public, PoP) deterministically from a 32-byte seed. */
  public static LeiosVotingKey fromSeed(byte[] seed) {
    Objects.requireNonNull(seed, "seed");
    if (seed.length != SEED_LENGTH) {
      throw new IllegalArgumentException("Leios voting-key seed must be " + SEED_LENGTH + " bytes");
    }
    BigInteger sk = BlsVote.secretKeyFromSeed(seed);
    byte[] pk = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.makeLeiosPop(sk, pk);
    return new LeiosVotingKey(seed, sk, pk, pop);
  }

  /** Generate a fresh key from cryptographically secure randomness. */
  public static LeiosVotingKey generate(SecureRandom rng) {
    byte[] seed = new byte[SEED_LENGTH];
    rng.nextBytes(seed);
    return fromSeed(seed);
  }

  /** Whether this key's proof of possession verifies (a self-consistency check). */
  public boolean verifiesPoP() {
    return BlsVote.verifyLeiosPop(publicKey, proofOfPossession);
  }

  /**
   * Write the three TextEnvelope files into {@code dir}. Refuses to overwrite: throws {@link
   * FileAlreadyExistsException} if {@code leios-vote.skey/.vkey/.pop} already exist there.
   */
  public void writeTo(Path dir) throws IOException {
    for (String f : new String[] {SKEY, VKEY, POP}) {
      if (Files.exists(dir.resolve(f))) {
        throw new FileAlreadyExistsException(
            "refusing to clobber existing Leios key " + dir.resolve(f));
      }
    }
    Files.createDirectories(dir);
    writeEnvelope(
        dir.resolve(SKEY),
        "LeiosVoteSigningKey_bls12381",
        "Leios committee BLS vote signing key (32-byte seed)",
        seed,
        true);
    writeEnvelope(
        dir.resolve(VKEY),
        "LeiosVoteVerificationKey_bls12381",
        "Leios committee BLS vote verification key (G2, 96 bytes)",
        publicKey,
        false);
    writeEnvelope(
        dir.resolve(POP),
        "LeiosVoteKeyProofOfPossession_bls12381",
        "Leios committee BLS vote key proof of possession (mu1 ‖ mu2, 96 bytes)",
        proofOfPossession,
        false);
  }

  /** Load the key from {@code dir} (re-deriving the public key + PoP from the stored seed). */
  public static LeiosVotingKey loadFrom(Path dir) throws IOException {
    return fromSeed(byteString(dir.resolve(SKEY)));
  }

  /** A fresh copy of the seed. */
  @Override
  public byte[] seed() {
    return seed.clone();
  }

  /** A fresh copy of the public key. */
  @Override
  public byte[] publicKey() {
    return publicKey.clone();
  }

  /** A fresh copy of the proof of possession. */
  @Override
  public byte[] proofOfPossession() {
    return proofOfPossession.clone();
  }

  /** Redacts the secret material — the public key + PoP are safe to print. */
  @Override
  public String toString() {
    return "LeiosVotingKey[secret=redacted, publicKey="
        + HexFormat.of().formatHex(publicKey)
        + ", proofOfPossession="
        + HexFormat.of().formatHex(proofOfPossession)
        + "]";
  }

  private static void writeEnvelope(
      Path file, String type, String description, byte[] payload, boolean secret)
      throws IOException {
    String cborHex = HexFormat.of().formatHex(new CborWriter().writeBytes(payload).toByteArray());
    String json =
        "{\n    \"type\": \""
            + type
            + "\",\n    \"description\": \""
            + description
            + "\",\n    \"cborHex\": \""
            + cborHex
            + "\"\n}\n";
    // CREATE_NEW makes the no-clobber guarantee atomic: the write itself fails with
    // FileAlreadyExistsException rather than overwriting, even if the pre-check raced or was
    // bypassed
    // (writeString's default options truncate-and-overwrite — never use them for a key file).
    Files.writeString(
        file,
        json,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE);
    if (secret) {
      trySetOwnerOnly(file);
    }
  }

  /** The bytes inside a TextEnvelope whose {@code cborHex} is a single CBOR byte string. */
  private static byte[] byteString(Path file) throws IOException {
    String text = Files.readString(file, StandardCharsets.UTF_8);
    Matcher m = CBOR_HEX.matcher(text);
    if (!m.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    CborReader r = new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(m.group(1))));
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static void trySetOwnerOnly(Path file) {
    try {
      Set<PosixFilePermission> ownerOnly =
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
      Files.setPosixFilePermissions(file, ownerOnly);
    } catch (UnsupportedOperationException | IOException ignored) {
      // non-POSIX filesystem — best effort
    }
  }

  // Record's generated equals/hashCode compare byte[] by reference; provide value semantics.
  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosVotingKey k
        && secretKey.equals(k.secretKey)
        && Arrays.equals(seed, k.seed)
        && Arrays.equals(publicKey, k.publicKey)
        && Arrays.equals(proofOfPossession, k.proofOfPossession);
  }

  @Override
  public int hashCode() {
    int h = secretKey.hashCode();
    h = 31 * h + Arrays.hashCode(seed);
    h = 31 * h + Arrays.hashCode(publicKey);
    return 31 * h + Arrays.hashCode(proofOfPossession);
  }
}
