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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.EnumSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Leios committee <b>BLS voting key</b> (CIP-0164; the testnet's votes are 48-byte BLS12-381 G1
 * sigs — see {@code LeiosVoteBlsTest}). Generation is deterministic from a 32-byte seed; the key
 * carries a proof of possession; it signs a vote message that verifies under its public key; and it
 * round-trips through TextEnvelope files <b>without ever clobbering existing keys</b>.
 */
final class LeiosVotingKeyTest {

  @Test
  void fromSeedIsDeterministic() {
    byte[] seed = new byte[32];
    for (int i = 0; i < 32; i++) {
      seed[i] = (byte) (i + 1);
    }
    LeiosVotingKey a = LeiosVotingKey.fromSeed(seed);
    LeiosVotingKey b = LeiosVotingKey.fromSeed(seed);
    assertEquals(a.secretKey(), b.secretKey());
    assertArrayEquals(a.publicKey(), b.publicKey());
    assertArrayEquals(a.proofOfPossession(), b.proofOfPossession());
    assertEquals(96, a.publicKey().length, "BLS G2 public key is 96 bytes (min-sig)");
    assertEquals(
        96, a.proofOfPossession().length, "Leios PoP is 96 bytes (mu1 ‖ mu2, CIP-0164 §5)");
  }

  @Test
  void proofOfPossessionVerifies() {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(7));
    assertTrue(key.verifiesPoP(), "the generated key's proof of possession must verify");
  }

  @Test
  void signsAVoteThatVerifiesUnderThePublicKey() {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(9));
    byte[] eid = new byte[8];
    byte[] ebHash = new byte[32];
    byte[] sig = BlsVote.signVoteMessage(key.secretKey(), eid, ebHash);
    assertEquals(48, sig.length, "a Leios vote signature is a 48-byte BLS12-381 G1 point");
    assertTrue(
        BlsVote.verifyPersistentVote(key.publicKey(), eid, ebHash, sig),
        "vote signature verifies under the vkey");
  }

  @Test
  void writeAndLoadRoundTrips(@TempDir Path dir) throws Exception {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(13));
    Path keyDir = dir.resolve("leios-keys");
    key.writeTo(keyDir);
    LeiosVotingKey loaded = LeiosVotingKey.loadFrom(keyDir);
    assertEquals(key.secretKey(), loaded.secretKey());
    assertArrayEquals(key.publicKey(), loaded.publicKey());
    assertArrayEquals(key.proofOfPossession(), loaded.proofOfPossession());
  }

  @Test
  void refusesToClobberExistingKeys(@TempDir Path dir) throws Exception {
    Path keyDir = dir.resolve("leios-keys");
    LeiosVotingKey.fromSeed(seed(1)).writeTo(keyDir);
    // A different key must NOT overwrite the existing one.
    assertThrows(
        FileAlreadyExistsException.class, () -> LeiosVotingKey.fromSeed(seed(2)).writeTo(keyDir));
    // The original key is intact.
    assertEquals(
        LeiosVotingKey.fromSeed(seed(1)).secretKey(), LeiosVotingKey.loadFrom(keyDir).secretKey());
  }

  @Test
  void textEnvelopesCarryTheExactCborByteStrings(@TempDir Path dir) throws Exception {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(0x13));
    key.writeTo(dir);

    assertTrue(
        Files.readString(dir.resolve("leios-vote.skey"))
            .contains("\"cborHex\": \"5820" + "13".repeat(32) + "\""));
    assertTrue(
        Files.readString(dir.resolve("leios-vote.vkey"))
            .contains("\"type\": \"LeiosVoteVerificationKey_bls12381\""));
    assertTrue(
        Files.readString(dir.resolve("leios-vote.pop"))
            .contains("\"type\": \"LeiosVoteKeyProofOfPossession_bls12381\""));
  }

  @Test
  void secretEnvelopeIsOwnerOnlyWherePosixIsAvailable(@TempDir Path dir) throws Exception {
    LeiosVotingKey.fromSeed(seed(3)).writeTo(dir);
    Path secret = dir.resolve("leios-vote.skey");
    FileStore store = Files.getFileStore(secret);
    if (store.supportsFileAttributeView("posix")) {
      assertEquals(
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
          Files.getPosixFilePermissions(secret));
    }
  }

  @Test
  void constructorCopiesArraysAndEqualityIsByValue() {
    byte[] seed = seed(4);
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed);
    byte[] expectedPublic = key.publicKey().clone();
    seed[0] ^= 0x7f;

    assertEquals(LeiosVotingKey.fromSeed(seed(4)), key);
    assertEquals(LeiosVotingKey.fromSeed(seed(4)).hashCode(), key.hashCode());
    assertTrue(Arrays.equals(expectedPublic, key.publicKey()));
  }

  @Test
  void accessorsReturnDefensiveCopies() {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(6));
    byte[] expectedSeed = key.seed().clone();
    byte[] expectedPublic = key.publicKey().clone();
    byte[] expectedPop = key.proofOfPossession().clone();

    key.seed()[0] ^= 0x7f;
    key.publicKey()[0] ^= 0x7f;
    key.proofOfPossession()[0] ^= 0x7f;

    assertArrayEquals(expectedSeed, key.seed());
    assertArrayEquals(expectedPublic, key.publicKey());
    assertArrayEquals(expectedPop, key.proofOfPossession());
    assertEquals(LeiosVotingKey.fromSeed(seed(6)), key, "accessor mutation cannot change value");
  }

  @Test
  void publicConstructorRejectsInvalidOrInconsistentKeyMaterial() {
    LeiosVotingKey valid = LeiosVotingKey.fromSeed(seed(8));
    byte[] validSeed = valid.seed();
    byte[] validPublic = valid.publicKey();
    byte[] validPop = valid.proofOfPossession();

    assertThrows(
        NullPointerException.class,
        () -> new LeiosVotingKey(null, valid.secretKey(), validPublic, validPop));
    assertThrows(
        NullPointerException.class,
        () -> new LeiosVotingKey(validSeed, null, validPublic, validPop));
    assertThrows(
        NullPointerException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey(), null, validPop));
    assertThrows(
        NullPointerException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey(), validPublic, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(new byte[31], valid.secretKey(), validPublic, validPop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(validSeed, BigInteger.ZERO, validPublic, validPop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey().negate(), validPublic, validPop));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosVotingKey(
                validSeed, valid.secretKey().add(BigInteger.ONE), validPublic, validPop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey(), new byte[95], validPop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey(), validPublic, new byte[95]));

    byte[] wrongSeed = validSeed.clone();
    wrongSeed[0] ^= 1;
    byte[] wrongPublic = validPublic.clone();
    wrongPublic[0] ^= 1;
    byte[] wrongPop = validPop.clone();
    wrongPop[0] ^= 1;
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(wrongSeed, valid.secretKey(), validPublic, validPop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey(), wrongPublic, validPop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(validSeed, valid.secretKey(), validPublic, wrongPop));
  }

  @Test
  void loadFromEmptyDirThrows(@TempDir Path dir) {
    assertThrows(Exception.class, () -> LeiosVotingKey.loadFrom(dir));
  }

  @Test
  void toStringRedactsTheSecret() {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(5));
    String s = key.toString();
    assertTrue(
        s.contains("redacted") || !s.contains(key.secretKey().toString()), "secret not leaked");
  }

  private static byte[] seed(int n) {
    byte[] s = new byte[32];
    java.util.Arrays.fill(s, (byte) n);
    return s;
  }
}
