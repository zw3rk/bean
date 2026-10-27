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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Leios committee <b>BLS voting key</b> (CIP-0164; the testnet's votes are 48-byte BLS12-381 G1
 * sigs — see {@code LeiosVoteBlsTest}). Generation is deterministic from a 32-byte seed; the key
 * carries a proof of possession; it signs a vote message that verifies under its public key; and it
 * round-trips through TextEnvelope files <b>without ever clobbering existing keys</b>.
 */
final class LeiosVotingKeyTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] IETF_IKM =
      HEX.parseHex("76b8e0ada0f13d90405d6ae55386bd28bdd219b8a08ded1aa836efcc8b770dc7");
  private static final BigInteger IETF_SECRET =
      new BigInteger("408157791befddd702672dcfcfc99da3512f9c0ea818890fcb6ab749580ef2cf", 16);

  @Test
  void fromSeedAndPublicConstructorUsePinnedIetfKeygen() {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(IETF_IKM);

    assertEquals(IETF_SECRET, key.secretKey(), "must match the mithril-stm blst KeyGen golden");
    assertNotEquals(
        BlsVote.secretKeyFromSeed(IETF_IKM),
        key.secretKey(),
        "the legacy Blake2b-reduce devnet helper is not production BLS KeyGen");

    byte[] ietfPublic = BlsVote.publicKey(IETF_SECRET);
    byte[] ietfPop = BlsVote.makeLeiosPop(IETF_SECRET, ietfPublic);
    assertDoesNotThrow(
        () -> new LeiosVotingKey(IETF_IKM, IETF_SECRET, ietfPublic, ietfPop),
        "the public constructor must validate against IETF KeyGen");

    BigInteger legacySecret = BlsVote.secretKeyFromSeed(IETF_IKM);
    byte[] legacyPublic = BlsVote.publicKey(legacySecret);
    byte[] legacyPop = BlsVote.makeLeiosPop(legacySecret, legacyPublic);
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotingKey(IETF_IKM, legacySecret, legacyPublic, legacyPop),
        "an ambiguous legacy devnet derivation must not enter the production key DTO");
  }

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
  void generateRejectsNullRngAtTheBoundary() {
    NullPointerException failure =
        assertThrows(NullPointerException.class, () -> LeiosVotingKey.generate(null));
    assertEquals("rng", failure.getMessage());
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
  void aPreexistingPartialBundleIsLeftUntouched(@TempDir Path dir) throws Exception {
    Path keyDir = dir.resolve("partial");
    Files.createDirectories(keyDir);
    Path publicKey = keyDir.resolve("leios-vote.vkey");
    Files.writeString(publicKey, "operator-owned partial bundle");

    assertThrows(
        FileAlreadyExistsException.class, () -> LeiosVotingKey.fromSeed(seed(2)).writeTo(keyDir));
    assertFalse(Files.exists(keyDir.resolve("leios-vote.skey")));
    assertEquals("operator-owned partial bundle", Files.readString(publicKey));
  }

  @Test
  void textEnvelopesCarryTheExactCborByteStrings(@TempDir Path dir) throws Exception {
    LeiosVotingKey key = LeiosVotingKey.fromSeed(seed(0x13));
    key.writeTo(dir);

    assertTrue(
        Files.readString(dir.resolve("leios-vote.skey"))
            .contains("\"cborHex\": \"5820" + "13".repeat(32) + "\""));
    assertTrue(
        Files.readString(dir.resolve("leios-vote.skey"))
            .contains("\"type\": \"LeiosVoteSigningKey_bls12381_ietf_v1\""));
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
  void secretEnvelopeFailsClosedWhenAtomicOwnerOnlyCreationIsUnsupported(@TempDir Path dir)
      throws Exception {
    URI zipUri = URI.create("jar:" + dir.resolve("keys.zip").toUri());
    try (FileSystem zip = FileSystems.newFileSystem(zipUri, Map.of("create", "true"))) {
      Path keyDir = zip.getPath("/leios-keys");

      assertThrows(IOException.class, () -> LeiosVotingKey.fromSeed(seed(3)).writeTo(keyDir));
      assertFalse(
          Files.exists(keyDir.resolve("leios-vote.skey")),
          "an unsupported filesystem must not receive a best-effort secret");
    }
  }

  @Test
  void loadRejectsWrongEnvelopeTypes(@TempDir Path dir) throws Exception {
    Path wrongSecret = writeKey(dir.resolve("wrong-secret"), 21);
    replaceRequired(
        wrongSecret.resolve("leios-vote.skey"),
        "LeiosVoteSigningKey_bls12381_ietf_v1",
        "LeiosVoteSigningKey_bls12381");
    assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(wrongSecret));

    Path wrongPublic = writeKey(dir.resolve("wrong-public"), 22);
    replaceRequired(
        wrongPublic.resolve("leios-vote.vkey"),
        "LeiosVoteVerificationKey_bls12381",
        "WrongVerificationKey");
    assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(wrongPublic));

    Path wrongPop = writeKey(dir.resolve("wrong-pop"), 23);
    replaceRequired(
        wrongPop.resolve("leios-vote.pop"),
        "LeiosVoteKeyProofOfPossession_bls12381",
        "WrongProofOfPossession");
    assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(wrongPop));
  }

  @Test
  void loadRejectsTamperedPublicKeyAndProofOfPossession(@TempDir Path dir) throws Exception {
    Path wrongPublic = writeKey(dir.resolve("wrong-public"), 24);
    flipFirstPayloadNibble(wrongPublic.resolve("leios-vote.vkey"));
    assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(wrongPublic));

    Path wrongPop = writeKey(dir.resolve("wrong-pop"), 25);
    flipFirstPayloadNibble(wrongPop.resolve("leios-vote.pop"));
    assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(wrongPop));
  }

  @Test
  void loadRejectsTrailingCborInsideEveryEnvelope(@TempDir Path dir) throws Exception {
    for (String file : List.of("leios-vote.skey", "leios-vote.vkey", "leios-vote.pop")) {
      Path keyDir = writeKey(dir.resolve(file), 26);
      appendTrailingCbor(keyDir.resolve(file));
      assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(keyDir), file);
    }
  }

  @Test
  void loadRejectsAnOversizedEnvelopeWithoutReadingPastTheBound(@TempDir Path dir)
      throws Exception {
    Path keyDir = writeKey(dir.resolve("oversized"), 27);
    Path secret = keyDir.resolve("leios-vote.skey");
    Files.writeString(secret, Files.readString(secret) + " ".repeat(8_192));

    assertThrows(IOException.class, () -> LeiosVotingKey.loadFrom(keyDir));
  }

  @Test
  void loadRejectsValidFieldsEmbeddedOutsideOneRootObject(@TempDir Path dir) throws Exception {
    Path garbage = writeKey(dir.resolve("garbage"), 28);
    rewriteSecret(garbage, text -> "not-json\n" + text + "\nmore-garbage");
    Path array = writeKey(dir.resolve("array"), 29);
    rewriteSecret(array, text -> "[" + text + "]");

    assertAll(
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(garbage),
                "valid fields inside a garbage wrapper"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(array),
                "an array is not a TextEnvelope root object"));
  }

  @Test
  void loadRejectsTrailingJsonOrJunk(@TempDir Path dir) throws Exception {
    Path trailingObject = writeKey(dir.resolve("trailing-object"), 30);
    rewriteSecret(trailingObject, text -> text + "{}");
    Path trailingJunk = writeKey(dir.resolve("trailing-junk"), 31);
    rewriteSecret(trailingJunk, text -> text + "junk");

    assertAll(
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(trailingObject),
                "a second JSON value must be rejected"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(trailingJunk),
                "non-whitespace after the root object must be rejected"));
  }

  @Test
  void loadRequiresTheExactEnvelopeSchema(@TempDir Path dir) throws Exception {
    Path missing = writeKey(dir.resolve("missing"), 32);
    rewriteSecret(missing, text -> removeFieldLine(text, "description"));
    Path duplicate = writeKey(dir.resolve("duplicate"), 33);
    rewriteSecret(
        duplicate,
        text -> insertBeforeField(text, "cborHex", "    \"description\": \"duplicate\",\n"));
    Path unknown = writeKey(dir.resolve("unknown"), 34);
    rewriteSecret(
        unknown, text -> insertBeforeField(text, "cborHex", "    \"unexpected\": \"value\",\n"));
    Path wrongType = writeKey(dir.resolve("wrong-type"), 35);
    rewriteSecret(
        wrongType, text -> replaceFieldLine(text, "description", "    \"description\": 42,\n"));

    assertAll(
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(missing),
                "description is required"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(duplicate),
                "every duplicate field must be rejected"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(unknown),
                "unknown fields must be rejected"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(wrongType),
                "every field value must be a JSON string"));
  }

  @Test
  void loadRejectsMalformedJsonStringsAndUtf8(@TempDir Path dir) throws Exception {
    Path badEscape = writeKey(dir.resolve("bad-escape"), 36);
    rewriteSecret(
        badEscape,
        text ->
            replaceFieldLine(
                text, "description", "    \"description\": \"invalid \\q escape\",\n"));
    Path unpairedSurrogate = writeKey(dir.resolve("unpaired-surrogate"), 37);
    rewriteSecret(
        unpairedSurrogate,
        text ->
            replaceFieldLine(
                text, "description", "    \"description\": \"invalid \\uD800 value\",\n"));
    Path invalidUtf8 = writeKey(dir.resolve("invalid-utf8"), 38);
    prependInvalidUtf8(invalidUtf8);
    Path nonAsciiHex = writeKey(dir.resolve("non-ascii-hex"), 40);
    rewriteSecret(
        nonAsciiHex,
        text ->
            replaceFieldLine(
                text, "description", "    \"description\": \"invalid \\u１041 value\",\n"));

    assertAll(
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(badEscape),
                "unknown string escapes must be rejected"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(unpairedSurrogate),
                "unpaired Unicode surrogates must be rejected"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(invalidUtf8),
                "malformed UTF-8 must be rejected"),
        () ->
            assertThrows(
                IOException.class,
                () -> LeiosVotingKey.loadFrom(nonAsciiHex),
                "Unicode escapes accept ASCII hexadecimal digits only"));
  }

  @Test
  void loadAcceptsJsonStringEscapesInDescription(@TempDir Path dir) throws Exception {
    Path escaped = writeKey(dir.resolve("escaped"), 39);
    rewriteSecret(
        escaped,
        text ->
            replaceFieldLine(
                text,
                "description",
                "    \"description\": \"line one\\nline two; unicode: \\u0041\",\n"));

    assertDoesNotThrow(() -> LeiosVotingKey.loadFrom(escaped));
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

  private static Path writeKey(Path dir, int seedByte) throws Exception {
    LeiosVotingKey.fromSeed(seed(seedByte)).writeTo(dir);
    return dir;
  }

  private static void replaceRequired(Path file, String expected, String replacement)
      throws IOException {
    String text = Files.readString(file);
    assertTrue(text.contains(expected), "test fixture must contain " + expected);
    Files.writeString(file, text.replace(expected, replacement));
  }

  private static void flipFirstPayloadNibble(Path file) throws IOException {
    String text = Files.readString(file);
    String marker = "\"cborHex\": \"";
    int markerStart = text.indexOf(marker);
    assertTrue(markerStart >= 0, "test fixture must contain cborHex");
    int payload = markerStart + marker.length() + 4;
    char original = text.charAt(payload);
    char replacement = original == '0' ? '1' : '0';
    Files.writeString(file, text.substring(0, payload) + replacement + text.substring(payload + 1));
  }

  private static void appendTrailingCbor(Path file) throws IOException {
    String text = Files.readString(file);
    String marker = "\"cborHex\": \"";
    int valueStart = text.indexOf(marker) + marker.length();
    int valueEnd = text.indexOf('"', valueStart);
    assertTrue(valueStart >= marker.length() && valueEnd > valueStart, "invalid cborHex fixture");
    Files.writeString(file, text.substring(0, valueEnd) + "00" + text.substring(valueEnd));
  }

  private static void rewriteSecret(Path keyDir, UnaryOperator<String> rewrite) throws IOException {
    Path secret = keyDir.resolve("leios-vote.skey");
    Files.writeString(secret, rewrite.apply(Files.readString(secret)));
  }

  private static void prependInvalidUtf8(Path keyDir) throws IOException {
    Path secret = keyDir.resolve("leios-vote.skey");
    byte[] valid = Files.readAllBytes(secret);
    byte[] invalid = new byte[valid.length + 2];
    invalid[0] = (byte) 0xc3;
    invalid[1] = (byte) 0x28;
    System.arraycopy(valid, 0, invalid, 2, valid.length);
    Files.write(secret, invalid);
  }

  private static String removeFieldLine(String text, String field) {
    int start = fieldLineStart(text, field);
    int end = text.indexOf('\n', start);
    assertTrue(end >= 0, "field line must end with a newline");
    return text.substring(0, start) + text.substring(end + 1);
  }

  private static String replaceFieldLine(String text, String field, String replacement) {
    int start = fieldLineStart(text, field);
    int end = text.indexOf('\n', start);
    assertTrue(end >= 0, "field line must end with a newline");
    return text.substring(0, start) + replacement + text.substring(end + 1);
  }

  private static String insertBeforeField(String text, String field, String insertion) {
    int start = fieldLineStart(text, field);
    return text.substring(0, start) + insertion + text.substring(start);
  }

  private static int fieldLineStart(String text, String field) {
    int start = text.indexOf("    \"" + field + "\":");
    assertTrue(start >= 0, "test fixture must contain " + field);
    return start;
  }

  // ---- T157: the secret-envelope channel-write loop --------------------------------------

  /** A channel answering every write with the next queued transfer count, then EOF (-1). */
  private static final class ScriptedWriteChannel implements java.nio.channels.SeekableByteChannel {
    private final java.util.Queue<Integer> script = new java.util.ArrayDeque<>();
    private final java.nio.ByteBuffer sink = java.nio.ByteBuffer.allocate(1 << 16);
    private boolean open = true;

    ScriptedWriteChannel(int... transfers) {
      for (int t : transfers) {
        script.add(t);
      }
    }

    @Override
    public int write(java.nio.ByteBuffer src) {
      Integer n = script.poll();
      if (n == null || n < 0) {
        return -1;
      }
      int take = Math.min(n, src.remaining());
      for (int i = 0; i < take; i++) {
        sink.put(src.get());
      }
      return n == 0 ? 0 : take;
    }

    @Override
    public int read(java.nio.ByteBuffer dst) {
      return -1;
    }

    byte[] written() {
      byte[] out = new byte[sink.position()];
      sink.flip();
      sink.get(out);
      return out;
    }

    @Override
    public boolean isOpen() {
      return open;
    }

    @Override
    public void close() {
      open = false;
    }

    @Override
    public long position() {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.SeekableByteChannel position(long newPosition) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long size() {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.nio.channels.SeekableByteChannel truncate(long size) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void secretEnvelopeWriteRefusesZeroProgress(@TempDir Path dir) {
    ScriptedWriteChannel stalled = new ScriptedWriteChannel(0);
    IOException thrown =
        assertThrows(
            IOException.class,
            () ->
                LeiosVotingKey.writeAll(
                    stalled,
                    java.nio.ByteBuffer.wrap(new byte[] {1, 2, 3}),
                    dir.resolve("leios-vote.skey")));
    assertTrue(thrown.getMessage().contains("short write"), thrown.getMessage());
  }

  @Test
  void secretEnvelopeWriteCompletesAcrossShortWrites(@TempDir Path dir) throws Exception {
    byte[] payload = new byte[] {1, 2, 3, 4, 5, 6, 7};
    ScriptedWriteChannel partial = new ScriptedWriteChannel(1, 2, 4);
    LeiosVotingKey.writeAll(
        partial, java.nio.ByteBuffer.wrap(payload), dir.resolve("leios-vote.skey"));
    assertArrayEquals(payload, partial.written(), "legal short writes still drain fully");
  }
}
