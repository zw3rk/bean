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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.BlsVote;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link LeiosOperatorBlsKey} — bean's {@code --shelley-bls-key} equivalent.
 *
 * <p>The key material contract is pinned to cardano-base {@code
 * 9c6078d9c39c542abcb5912d0d7c222b7ba8a03d}: {@code FixedSizeCodec (SignKeyDSIGN (BLS12381DSIGN
 * curve))} is {@code CARDANO_BLST_SCALAR_SIZE = 32} bytes, decoded by {@code scalarFromBS} ({@code
 * blst_scalar_from_be_bytes}, which fails at or above the group order) and then rejected if zero
 * ({@code Cardano/Crypto/DSIGN/BLS12381/Internal.hs:414-428}).
 */
final class LeiosOperatorBlsKeyTest {

  /** The BLS12-381 group order r. */
  private static final BigInteger R =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  private static byte[] envelope(String cborHex) {
    return ("{\n    \"type\": \"LeiosBlsSigningKey_bls12381\",\n"
            + "    \"description\": \"x\",\n    \"cborHex\": \""
            + cborHex
            + "\"\n}\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  /** A TextEnvelope whose payload is the given raw bytes as a CBOR byte string. */
  private static byte[] envelopeOf(byte[] payload) {
    String header =
        payload.length < 24
            ? String.format("4%x", payload.length)
            : String.format("58%02x", payload.length);
    return envelope(header + HexFormat.of().formatHex(payload));
  }

  private static byte[] scalarBytes(BigInteger v) {
    byte[] out = new byte[32];
    byte[] be = v.toByteArray();
    int from = Math.max(0, be.length - 32);
    int len = be.length - from;
    System.arraycopy(be, from, out, 32 - len, len);
    return out;
  }

  /** (+) A written key loads back to the identical scalar, verification key and proof. */
  @Test
  void roundTripsThroughItsTextEnvelope(@TempDir Path dir) throws IOException {
    BigInteger secret =
        BlsVote.secretKeyFromIetfKeygen(
            "operator-key-seed-material-32b!!".getBytes(StandardCharsets.US_ASCII));
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(secret);
    Path file = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    key.writeTo(file);

    LeiosOperatorBlsKey loaded = LeiosOperatorBlsKey.loadFile(file);
    assertEquals(secret, loaded.secretKey());
    assertArrayEquals(BlsVote.publicKey(secret), loaded.verificationKey());
    assertArrayEquals(BlsVote.possessionProof(secret, BlsVote.PopDst.SIGNING_SUITE), loaded.possessionProof());
  }

  /**
   * (+) The key's own proof of possession verifies under its own verification key — i.e. the pair
   * an operator registers as {@code pool_params.leios_key} is self-consistent, which is the
   * precondition for the pool's committee seat being keyed at all.
   */
  @Test
  void producesARegistrableKeyAndProof() {
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(0x5eed_1234L));
    assertEquals(96, key.verificationKey().length, "leios_pubkey is 96 bytes");
    assertEquals(48, key.possessionProof().length, "leios_possessionproof is 48 bytes");
    assertTrue(BlsVote.verifyPossessionProof(key.verificationKey(), key.possessionProof(), BlsVote.PopDst.SIGNING_SUITE));
  }

  /**
   * (+) The operator key's on-chain registration slot is the CBOR {@code [bstr96, bstr48]} the
   * ledger's {@code pool_params.leios_key} expects, and the proof inside it is the registered
   * 48-byte {@code createPossessionProofDSIGN} form — verified against the key it travels with.
   */
  @Test
  void producesTheOnChainRegistrationSlot() {
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(0x5eed_1234L));
    byte[] slot = key.leiosKeyRegistrationSlot();

    CborReader r = new CborReader(MemorySegment.ofArray(slot));
    assertEquals(2, r.readArrayHeader(), "leios_key is a 2-field group");
    byte[] vkey = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] pop = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);

    assertArrayEquals(key.verificationKey(), vkey);
    assertEquals(48, pop.length, "the registered proof is one compressed G1 point");
    assertTrue(BlsVote.verifyPossessionProof(vkey, pop, BlsVote.PopDst.SIGNING_SUITE));
  }

  /**
   * (+) Under W49 the on-chain slot carries the key and the proof uncompressed ({@code
   * [bstr192, bstr96]}, dijkstra.cddl {@code bls_key}, cardano-ledger #6290): both halves
   * compress back to the verification key and the proof, and the proof verifies against the key
   * — through the operator and through the process-wide verifier the ledger binds.
   */
  @Test
  void producesTheUncompressedOnChainSlotUnderW49() {
    com.zw3rk.bean.ledger.conway.LeiosPrototype.arm(
        com.zw3rk.bean.ledger.conway.LeiosPrototype.W49);
    try {
      LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(0x5eed_1234L));
      byte[] slot = key.leiosKeyRegistrationSlot();

      CborReader r = new CborReader(MemorySegment.ofArray(slot));
      assertEquals(2, r.readArrayHeader(), "leios_key is a 2-field group");
      byte[] vkey = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      byte[] pop = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);

      assertEquals(192, vkey.length, "W49 carries the key uncompressed");
      assertEquals(96, pop.length, "W49 carries the proof uncompressed");
      byte[] compressed = BlsVote.compressG2PublicKey(vkey);
      assertArrayEquals(key.verificationKey(), compressed, "key round-trips");
      assertArrayEquals(
          key.possessionProof(), BlsVote.compressG1Point(pop), "proof round-trips");
      // The operator signs under the generation's PoP tag (POP_SUITE on W49): the no-argument
      // overload pins the pre-#695 default tag, so verify with the explicit one.
      assertTrue(
          BlsVote.verifyUncompressedPossessionProof(
              compressed, pop, BlsVote.PopDst.POP_SUITE));
      assertTrue(LeiosPopVerifier.verifies(vkey, pop), "ledger verifier accepts the slot");
      assertFalse(
          LeiosPopVerifier.verifies(compressed, pop), "the compressed form is not the wire form");
    } finally {
      com.zw3rk.bean.ledger.conway.LeiosPrototype.resetForTesting();
    }
  }

  // ---- BEAN-ADR-20260817-26: a signing key is not written with the bare umask
  // -----------------

  /**
   * (-) The key file must be owner-only. Before the fix {@code writeTo} used {@code
   * Files.write(..., CREATE_NEW, WRITE)} with no permission attribute, so it inherited the ambient
   * umask — typically {@code 0644}. This file is a BLS signing scalar: anyone who can read it can
   * forge this pool's Leios votes for as long as the key is registered on-chain.
   *
   * <p>Asserted as "no group or other bit is set", not as an exact literal, so the test states the
   * property rather than restating the constant.
   */
  @Test
  void theKeyFileIsNotReadableByGroupOrOther(@TempDir Path dir) throws IOException {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
        "POSIX permissions are the thing under test");

    Path file = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    new LeiosOperatorBlsKey(BigInteger.valueOf(0x5eed_1234L)).writeTo(file);

    java.util.Set<java.nio.file.attribute.PosixFilePermission> actual =
        Files.getPosixFilePermissions(file);
    for (java.nio.file.attribute.PosixFilePermission p : actual) {
      assertFalse(
          p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"),
          "a Leios BLS signing key must not be " + p + " — it forges this pool's votes");
    }
    assertEquals(
        LeiosOperatorBlsKey.KEY_FILE_PERMISSIONS, actual, "the key file must be exactly 0600");
  }

  /**
   * (+) Hardening the permissions must not change what is written: the key still loads back to the
   * identical scalar, and the clobber guard still fires.
   */
  @Test
  void theHardenedKeyFileStillLoadsAndStillRefusesToBeClobbered(@TempDir Path dir)
      throws IOException {
    BigInteger secret = BigInteger.valueOf(0x5eed_1234L);
    Path file = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(secret);
    key.writeTo(file);

    assertArrayEquals(
        key.toTextEnvelope(), Files.readAllBytes(file), "the envelope bytes are unchanged");
    assertEquals(secret, LeiosOperatorBlsKey.loadFile(file).secretKey(), "and still load back");
    assertThrows(
        FileAlreadyExistsException.class,
        () -> key.writeTo(file),
        "the clobber guard must still fire");
  }

  // ---- BEAN-ADR-20260817-13: the registration boundary verifies the proof, not just its length
  // ---

  /**
   * (-) The whole point of the finding: {@code mu1} — the first half of the CIP-0164 {@code
   * makeLeiosPop} proof — is exactly 48 bytes. It is the right LENGTH and the wrong SCHEME, so
   * every structural check passes and the ledger encoder writes it. On-chain that pool is seated
   * and permanently mute.
   *
   * <p>{@link PoolParameters#encodeLeiosKey} still accepts it (it cannot verify — wrong module),
   * which is asserted here too so the layering gap is explicit rather than assumed. The verifying
   * boundary is what must refuse it.
   */
  @Test
  void aWellSizedButUnverifiableProofIsRefusedAtTheRegistrationBoundary() {
    BigInteger sk = BigInteger.valueOf(0x5eed_1234L);
    byte[] vkey = BlsVote.publicKey(sk);
    byte[] mu1 = java.util.Arrays.copyOf(BlsVote.makeLeiosPop(sk, vkey), 48);

    assertEquals(48, mu1.length, "the right length — that is precisely the trap");
    assertFalse(
        BlsVote.verifyPossessionProof(vkey, mu1, BlsVote.PopDst.SIGNING_SUITE),
        "and the wrong scheme: upstream's mkLeiosCommittee would never key this seat");

    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosOperatorBlsKey.verifiedRegistrationSlot(vkey, mu1),
        "the registration boundary must refuse a proof that does not verify");

    // The ledger encoder cannot catch it — crypto-ffi-sodium is not on ledger-conway's classpath.
    // Pinned so the reason the verifying check lives in node-app stays visible, and so a future
    // attempt to move it into ledger-conway shows up here.
    assertEquals(
        149,
        com.zw3rk.bean.ledger.conway.PoolParameters.encodeLeiosKey(vkey, mu1).length,
        "the structural encoder still accepts it: 1 array head + 2+96 + 2+48");
  }

  /**
   * (-) A proof that is a perfectly valid possession proof for a DIFFERENT key must be refused too:
   * length and scheme are both right, only the binding is wrong.
   */
  @Test
  void aValidProofForAnotherKeyIsRefused() {
    BigInteger mine = BigInteger.valueOf(0x5eed_1234L);
    BigInteger theirs = BigInteger.valueOf(0x5eed_9999L);
    byte[] myKey = BlsVote.publicKey(mine);
    byte[] theirProof = BlsVote.possessionProof(theirs, BlsVote.PopDst.SIGNING_SUITE);

    assertEquals(
        48, theirProof.length, "a real createPossessionProofDSIGN proof — for another key");
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosOperatorBlsKey.verifiedRegistrationSlot(myKey, theirProof),
        "a proof must be bound to the key it is registered with");
  }

  /** (-) The 96-byte CIP-0164 form is still refused by the structural gate, before verification. */
  @Test
  void theCip164ProofIsStillRefusedAtTheRegistrationBoundary() {
    BigInteger sk = BigInteger.valueOf(0x5eed_1234L);
    byte[] vkey = BlsVote.publicKey(sk);
    byte[] cipPop = BlsVote.makeLeiosPop(sk, vkey);
    assertEquals(2 * BlsVote.SIGNATURE_SIZE, cipPop.length, "mu1 ‖ mu2");
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosOperatorBlsKey.verifiedRegistrationSlot(vkey, cipPop));
  }

  /**
   * (+) A genuine pair still encodes to exactly the same slot the structural encoder produces — the
   * verification is an added gate, not a changed encoding. And the operator key's own path, the
   * only production producer of a registration, goes through it.
   */
  @Test
  void aGenuinePairStillProducesTheSameSlot() {
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(0x5eed_1234L));
    byte[] vkey = key.verificationKey();
    byte[] pop = key.possessionProof();

    assertArrayEquals(
        com.zw3rk.bean.ledger.conway.PoolParameters.encodeLeiosKey(vkey, pop),
        LeiosOperatorBlsKey.verifiedRegistrationSlot(vkey, pop),
        "verification must not change the bytes a valid pair encodes to");
    assertArrayEquals(
        LeiosOperatorBlsKey.verifiedRegistrationSlot(vkey, pop),
        key.leiosKeyRegistrationSlot(),
        "the operator key's own registration path routes through the verifying boundary");
  }

  /**
   * (+) The payload is a 32-byte BIG-ENDIAN scalar. Pinned explicitly because the wrong endianness
   * round-trips perfectly through bean's own writer and reader while producing a key nobody else
   * computes.
   */
  @Test
  void thePayloadIsABigEndianScalar(@TempDir Path dir) throws IOException {
    BigInteger secret = BigInteger.valueOf(1);
    Path file = dir.resolve("k.skey");
    new LeiosOperatorBlsKey(secret).writeTo(file);
    String json = Files.readString(file);
    assertTrue(
        json.contains("5820" + "0000000000000000000000000000000000000000000000000000000000000001"),
        "sk = 1 must serialise as 31 zero bytes then 0x01, not the reverse; got " + json);
  }

  /** (+) A pool directory without the file means "this pool does not vote", not an error. */
  @Test
  void aPoolWithoutTheFileSimplyDoesNotVote(@TempDir Path dir) throws IOException {
    assertTrue(LeiosOperatorBlsKey.loadFromPoolDir(dir).isEmpty());
  }

  /** (+) A pool directory with the file resolves the per-pool key by location alone. */
  @Test
  void aPoolDirectoryCarriesItsOwnKey(@TempDir Path dir) throws IOException {
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(7));
    key.writeTo(dir.resolve(LeiosOperatorBlsKey.FILE_NAME));
    assertEquals(key, LeiosOperatorBlsKey.loadFromPoolDir(dir).orElseThrow());
  }

  /**
   * (+) Two pool directories yield two independent keys. This is the whole reason the key lives
   * beside the pool rather than behind one global {@code --shelley-bls-key}: bean runs 20 producers
   * in one process and each registers its own {@code leios_key}.
   */
  @Test
  void perPoolKeysAreIndependent(@TempDir Path root) throws IOException {
    Path a = Files.createDirectories(root.resolve("pool-a"));
    Path b = Files.createDirectories(root.resolve("pool-b"));
    new LeiosOperatorBlsKey(BigInteger.valueOf(11))
        .writeTo(a.resolve(LeiosOperatorBlsKey.FILE_NAME));
    new LeiosOperatorBlsKey(BigInteger.valueOf(22))
        .writeTo(b.resolve(LeiosOperatorBlsKey.FILE_NAME));
    LeiosOperatorBlsKey ka = LeiosOperatorBlsKey.loadFromPoolDir(a).orElseThrow();
    LeiosOperatorBlsKey kb = LeiosOperatorBlsKey.loadFromPoolDir(b).orElseThrow();
    assertNotEquals(ka, kb);
    assertFalse(
        java.util.Arrays.equals(ka.verificationKey(), kb.verificationKey()),
        "distinct pools must register distinct keys");
  }

  /** (-) The zero scalar is rejected — cardano-base's explicit "zero scalar" check. */
  @Test
  void rejectsTheZeroScalar(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("zero.skey");
    Files.write(file, envelopeOf(new byte[32]));
    IOException e = assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(file));
    assertTrue(e.getMessage().contains("zero scalar"), e.getMessage());
  }

  /**
   * (-) A scalar at or above the group order is rejected, NOT silently reduced. {@code
   * blst_scalar_from_be_bytes} fails on it, so reducing would accept a file upstream refuses and
   * make bean sign under a key the operator never registered.
   */
  @Test
  void rejectsAScalarAtOrAboveTheGroupOrder(@TempDir Path dir) throws IOException {
    Path atOrder = dir.resolve("r.skey");
    Files.write(atOrder, envelopeOf(scalarBytes(R)));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(atOrder));

    Path allOnes = dir.resolve("max.skey");
    byte[] max = new byte[32];
    java.util.Arrays.fill(max, (byte) 0xFF);
    Files.write(allOnes, envelopeOf(max));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(allOnes));

    // One below the order is the largest legal key and must still load.
    Path justBelow = dir.resolve("r-1.skey");
    Files.write(justBelow, envelopeOf(scalarBytes(R.subtract(BigInteger.ONE))));
    assertEquals(R.subtract(BigInteger.ONE), LeiosOperatorBlsKey.loadFile(justBelow).secretKey());
  }

  /** (-) A payload that is not exactly 32 bytes is rejected, not padded or truncated. */
  @Test
  void rejectsAWrongLengthPayload(@TempDir Path dir) throws IOException {
    Path short31 = dir.resolve("s.skey");
    byte[] p31 = new byte[31];
    p31[30] = 3;
    Files.write(short31, envelopeOf(p31));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(short31));

    Path long33 = dir.resolve("l.skey");
    byte[] p33 = new byte[33];
    p33[32] = 3;
    Files.write(long33, envelopeOf(p33));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(long33));
  }

  /** (-) Malformed envelopes fail closed rather than yielding a partial key. */
  @Test
  void rejectsMalformedEnvelopes(@TempDir Path dir) throws IOException {
    Path noHex = dir.resolve("a.skey");
    Files.write(noHex, "{\"type\":\"x\"}".getBytes(StandardCharsets.UTF_8));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(noHex));

    Path notBytes = dir.resolve("b.skey");
    Files.write(notBytes, envelope("1903e8")); // a CBOR uint, not a byte string
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(notBytes));

    Path trailing = dir.resolve("c.skey");
    Files.write(
        trailing,
        envelope("5820" + HexFormat.of().formatHex(scalarBytes(BigInteger.valueOf(9))) + "00"));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(trailing));

    Path empty = dir.resolve("d.skey");
    Files.write(empty, new byte[0]);
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFile(empty));
  }

  /**
   * (-) A malformed file present in a pool directory is a hard error, NOT a silent downgrade to
   * "this pool does not vote". The two look identical on a running node otherwise, and the second
   * is what an operator is usually trying to diagnose.
   */
  @Test
  void aMalformedPerPoolKeyIsAnErrorNotSilentNonVoting(@TempDir Path dir) throws IOException {
    Files.write(dir.resolve(LeiosOperatorBlsKey.FILE_NAME), envelopeOf(new byte[32]));
    assertThrows(IOException.class, () -> LeiosOperatorBlsKey.loadFromPoolDir(dir));
  }

  /** (-) An out-of-range scalar is refused by the constructor too, not only by the loader. */
  @Test
  void theConstructorRefusesAnOutOfRangeScalar() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosOperatorBlsKey(null));
    assertThrows(IllegalArgumentException.class, () -> new LeiosOperatorBlsKey(BigInteger.ZERO));
    assertThrows(
        IllegalArgumentException.class, () -> new LeiosOperatorBlsKey(BigInteger.valueOf(-1)));
    assertThrows(IllegalArgumentException.class, () -> new LeiosOperatorBlsKey(R));
  }

  /** (-) Writing never clobbers an existing key file. */
  @Test
  void refusesToClobberAnExistingKey(@TempDir Path dir) throws IOException {
    Path file = dir.resolve(LeiosOperatorBlsKey.FILE_NAME);
    new LeiosOperatorBlsKey(BigInteger.valueOf(5)).writeTo(file);
    assertThrows(
        FileAlreadyExistsException.class,
        () -> new LeiosOperatorBlsKey(BigInteger.valueOf(6)).writeTo(file));
    assertEquals(BigInteger.valueOf(5), LeiosOperatorBlsKey.loadFile(file).secretKey());
  }

  /** (-) The secret never appears in {@code toString}. */
  @Test
  void doesNotPrintTheSecret() {
    LeiosOperatorBlsKey key = new LeiosOperatorBlsKey(BigInteger.valueOf(0xdead_beefL));
    String s = key.toString();
    assertTrue(s.contains("redacted"), s);
    assertFalse(s.contains("deadbeef"), s);
  }
}
