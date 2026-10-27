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
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * A Leios committee <b>BLS12-381 voting key</b> (CIP-0164). The Leios testnet signs committee votes
 * with BLS in the <b>min-sig</b> variant — 48-byte G1 signatures, 96-byte G2 public keys (verified
 * live; see {@code LeiosVoteBlsTest}) — and bean's {@link BlsVote} implements exactly that scheme,
 * so this key can both <em>cast</em> votes ({@code LeiosVoter}) and be registered with a relay.
 *
 * <p>Persisted as cardano-style <b>TextEnvelope</b> JSON files in a directory: {@code
 * leios-vote.skey} (the 32-byte seed), {@code leios-vote.vkey} (the G2 public key), {@code
 * leios-vote.pop} (the proof of possession, which defends aggregate verification against rogue-key
 * attacks). The signing envelope's {@code _ietf_v1} type pins its seed to the IETF BLS KeyGen
 * derivation; the unversioned legacy devnet type is deliberately not reinterpreted.
 *
 * <p><b>Never clobbers existing keys:</b> {@link #writeTo} fails with {@link
 * FileAlreadyExistsException} if any target file already exists. The secret-key file is created
 * atomically with {@code 0600} POSIX permissions; filesystems that cannot provide that guarantee
 * are rejected before any secret bytes are written.
 */
public record LeiosVotingKey(
    byte[] seed, BigInteger secretKey, byte[] publicKey, byte[] proofOfPossession) {

  /** The BLS seed length (bytes) — the IETF BLS KeyGen ikm. */
  public static final int SEED_LENGTH = 32;

  private static final String SKEY = "leios-vote.skey";
  private static final String VKEY = "leios-vote.vkey";
  private static final String POP = "leios-vote.pop";
  private static final String SKEY_TYPE = "LeiosVoteSigningKey_bls12381_ietf_v1";
  private static final String VKEY_TYPE = "LeiosVoteVerificationKey_bls12381";
  private static final String POP_TYPE = "LeiosVoteKeyProofOfPossession_bls12381";
  private static final int MAX_ENVELOPE_BYTES = 8_192;
  private static final int TYPE_FIELD = 0;
  private static final int DESCRIPTION_FIELD = 1;
  private static final int CBOR_HEX_FIELD = 2;
  private static final Set<String> ENVELOPE_FIELDS = Set.of("type", "description", "cborHex");
  private static final Set<PosixFilePermission> OWNER_ONLY =
      Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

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
    BigInteger expectedSecret = BlsVote.secretKeyFromIetfKeygen(seed);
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
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(seed);
    byte[] pk = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.makeLeiosPop(sk, pk);
    return new LeiosVotingKey(seed, sk, pk, pop);
  }

  /** Generate a fresh key from cryptographically secure randomness. */
  public static LeiosVotingKey generate(SecureRandom rng) {
    Objects.requireNonNull(rng, "rng");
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
   *
   * <p>The three-file bundle is deliberately no-clobber, not transactional: an I/O failure after a
   * successful create can leave a secure partial bundle. A retry still refuses to overwrite it, so
   * the operator must inspect and remove that partial key directory explicitly before retrying.
   */
  public void writeTo(Path dir) throws IOException {
    Files.createDirectories(dir);
    for (String f : new String[] {SKEY, VKEY, POP}) {
      if (Files.exists(dir.resolve(f))) {
        throw new FileAlreadyExistsException(
            "refusing to clobber existing Leios key " + dir.resolve(f));
      }
    }
    if (!Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class)) {
      throw new IOException(
          "refusing to write Leios secret key without atomic POSIX 0600 creation: " + dir);
    }
    writeEnvelope(
        dir.resolve(SKEY),
        SKEY_TYPE,
        "Leios committee BLS vote signing key (32-byte IETF KeyGen input)",
        seed,
        true);
    writeEnvelope(
        dir.resolve(VKEY),
        VKEY_TYPE,
        "Leios committee BLS vote verification key (G2, 96 bytes)",
        publicKey,
        false);
    writeEnvelope(
        dir.resolve(POP),
        POP_TYPE,
        "Leios committee BLS vote key proof of possession (mu1 ‖ mu2, 96 bytes)",
        proofOfPossession,
        false);
  }

  /**
   * Load and validate the exact three-envelope bundle from {@code dir}.
   *
   * <p>The signing envelope must carry the versioned IETF type. The public key and proof of
   * possession must byte-match the values derived from that seed; wrong types, malformed or
   * non-canonical/trailing CBOR, and inconsistent bundles fail closed.
   */
  public static LeiosVotingKey loadFrom(Path dir) throws IOException {
    byte[] seed = byteString(dir.resolve(SKEY), SKEY_TYPE, SEED_LENGTH);
    byte[] storedPublic = byteString(dir.resolve(VKEY), VKEY_TYPE, BlsVote.PUBLIC_KEY_SIZE);
    byte[] storedPop = byteString(dir.resolve(POP), POP_TYPE, 2 * BlsVote.SIGNATURE_SIZE);
    LeiosVotingKey key = fromSeed(seed);
    if (!Arrays.equals(storedPublic, key.publicKey)) {
      throw new IOException("Leios voting public key does not match its IETF signing seed");
    }
    if (!Arrays.equals(storedPop, key.proofOfPossession)) {
      throw new IOException("Leios proof of possession does not match its IETF signing seed");
    }
    return key;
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
    byte[] json =
        ("{\n    \"type\": \""
                + type
                + "\",\n    \"description\": \""
                + description
                + "\",\n    \"cborHex\": \""
                + cborHex
                + "\"\n}\n")
            .getBytes(StandardCharsets.UTF_8);
    // CREATE_NEW makes the no-clobber guarantee atomic: the write itself fails with
    // FileAlreadyExistsException rather than overwriting, even if the pre-check raced or was
    // bypassed. The POSIX attribute is part of the secret file's create syscall, so there is no
    // default-mode interval in which another local user can read the seed.
    if (secret) {
      FileAttribute<Set<PosixFilePermission>> ownerOnly =
          PosixFilePermissions.asFileAttribute(OWNER_ONLY);
      try (SeekableByteChannel channel =
          Files.newByteChannel(
              file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), ownerOnly)) {
        writeAll(channel, ByteBuffer.wrap(json), file);
      }
    } else {
      Files.write(file, json, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
  }

  /**
   * T157: drain {@code bytes} into {@code channel}, refusing a zero-or-negative write with bytes
   * still outstanding — a 0-returning channel would spin the caller's loop forever, hanging (or
   * silently truncating) the secret-key write. Package-visible so a regression test can drive it
   * with a fault-injecting channel.
   */
  static void writeAll(SeekableByteChannel channel, ByteBuffer bytes, Path file)
      throws IOException {
    while (bytes.hasRemaining()) {
      if (channel.write(bytes) <= 0) {
        throw new IOException("short write to voting key envelope " + file);
      }
    }
  }

  /** The exact, canonical CBOR byte string inside one typed TextEnvelope. */
  private static byte[] byteString(Path file, String expectedType, int expectedLength)
      throws IOException {
    final byte[] encoded;
    try (InputStream input = Files.newInputStream(file)) {
      encoded = input.readNBytes(MAX_ENVELOPE_BYTES + 1);
    }
    if (encoded.length == 0 || encoded.length > MAX_ENVELOPE_BYTES) {
      throw new IOException("invalid or oversized TextEnvelope " + file);
    }
    final String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(encoded))
              .toString();
    } catch (CharacterCodingException malformedUtf8) {
      throw new IOException("invalid UTF-8 in TextEnvelope " + file, malformedUtf8);
    }
    String[] envelope = parseTextEnvelopeJson(text, file);
    String type = envelope[TYPE_FIELD];
    if (!expectedType.equals(type)) {
      throw new IOException(
          "wrong TextEnvelope type in " + file + ": expected " + expectedType + ", got " + type);
    }
    String cborHex = envelope[CBOR_HEX_FIELD];
    final byte[] cbor;
    try {
      cbor = HexFormat.of().parseHex(cborHex);
    } catch (IllegalArgumentException malformedHex) {
      throw new IOException("invalid cborHex in TextEnvelope " + file, malformedHex);
    }
    final byte[] payload;
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(cbor));
      payload = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
      if (reader.hasRemaining()) {
        throw new IOException("trailing CBOR in TextEnvelope " + file);
      }
    } catch (RuntimeException malformedCbor) {
      throw new IOException("invalid CBOR byte string in TextEnvelope " + file, malformedCbor);
    }
    byte[] canonical = new CborWriter().writeBytes(payload).toByteArray();
    if (!Arrays.equals(cbor, canonical)) {
      throw new IOException("non-canonical CBOR byte string in TextEnvelope " + file);
    }
    if (payload.length != expectedLength) {
      throw new IOException(
          "wrong payload length in "
              + file
              + ": expected "
              + expectedLength
              + ", got "
              + payload.length);
    }
    return payload;
  }

  /**
   * Parse one bounded three-string TextEnvelope without adding generated nested classes to this
   * proposed provider type's bytecode surface.
   */
  private static String[] parseTextEnvelopeJson(String text, Path file) throws IOException {
    try {
      int[] offset = {0};
      String[] value = new String[3];
      Set<String> seen = new HashSet<>();
      jsonWhitespace(text, offset);
      jsonExpect(text, offset, '{');
      jsonWhitespace(text, offset);
      if (!jsonConsume(text, offset, '}')) {
        while (true) {
          String name = jsonString(text, offset);
          if (!ENVELOPE_FIELDS.contains(name)) {
            throw jsonFailure(offset, "unknown field '" + name + "'");
          }
          if (!seen.add(name)) {
            throw jsonFailure(offset, "duplicate field '" + name + "'");
          }
          jsonWhitespace(text, offset);
          jsonExpect(text, offset, ':');
          jsonWhitespace(text, offset);
          String fieldValue = jsonString(text, offset);
          switch (name) {
            case "type" -> value[TYPE_FIELD] = fieldValue;
            case "description" -> value[DESCRIPTION_FIELD] = fieldValue;
            case "cborHex" -> value[CBOR_HEX_FIELD] = fieldValue;
            default -> throw new IllegalStateException("unreachable TextEnvelope field " + name);
          }
          jsonWhitespace(text, offset);
          if (jsonConsume(text, offset, '}')) {
            break;
          }
          jsonExpect(text, offset, ',');
          jsonWhitespace(text, offset);
        }
      }
      jsonWhitespace(text, offset);
      if (offset[0] != text.length()) {
        throw jsonFailure(offset, "trailing content after root object");
      }
      if (value[TYPE_FIELD] == null
          || value[DESCRIPTION_FIELD] == null
          || value[CBOR_HEX_FIELD] == null) {
        throw jsonFailure(offset, "required fields are exactly type, description, and cborHex");
      }
      return value;
    } catch (IllegalArgumentException malformedJson) {
      throw new IOException(
          "invalid TextEnvelope JSON " + file + ": " + malformedJson.getMessage(), malformedJson);
    }
  }

  private static String jsonString(String text, int[] offset) {
    jsonExpect(text, offset, '"');
    StringBuilder value = new StringBuilder();
    while (offset[0] < text.length()) {
      char current = jsonNext(text, offset);
      if (current == '"') {
        return value.toString();
      }
      if (current == '\\') {
        char escaped = jsonNext(text, offset);
        switch (escaped) {
          case '"' -> value.append('"');
          case '\\' -> value.append('\\');
          case '/' -> value.append('/');
          case 'b' -> value.append('\b');
          case 'f' -> value.append('\f');
          case 'n' -> value.append('\n');
          case 'r' -> value.append('\r');
          case 't' -> value.append('\t');
          case 'u' -> jsonAppendUnicodeEscape(text, offset, value);
          default -> throw jsonFailure(offset, "invalid string escape");
        }
        continue;
      }
      if (current < 0x20) {
        throw jsonFailure(offset, "unescaped control character in string");
      }
      if (Character.isHighSurrogate(current)) {
        if (offset[0] >= text.length() || !Character.isLowSurrogate(text.charAt(offset[0]))) {
          throw jsonFailure(offset, "unpaired high surrogate in string");
        }
        value.append(current).append(text.charAt(offset[0]++));
      } else if (Character.isLowSurrogate(current)) {
        throw jsonFailure(offset, "unpaired low surrogate in string");
      } else {
        value.append(current);
      }
    }
    throw jsonFailure(offset, "unterminated string");
  }

  private static void jsonAppendUnicodeEscape(String text, int[] offset, StringBuilder value) {
    char first = jsonHexQuad(text, offset);
    if (Character.isHighSurrogate(first)) {
      if (offset[0] + 2 > text.length()
          || text.charAt(offset[0]) != '\\'
          || text.charAt(offset[0] + 1) != 'u') {
        throw jsonFailure(offset, "unpaired escaped high surrogate");
      }
      offset[0] += 2;
      char second = jsonHexQuad(text, offset);
      if (!Character.isLowSurrogate(second)) {
        throw jsonFailure(offset, "escaped high surrogate without low surrogate");
      }
      value.append(first).append(second);
    } else if (Character.isLowSurrogate(first)) {
      throw jsonFailure(offset, "unpaired escaped low surrogate");
    } else {
      value.append(first);
    }
  }

  private static char jsonHexQuad(String text, int[] offset) {
    if (offset[0] + 4 > text.length()) {
      throw jsonFailure(offset, "truncated Unicode escape");
    }
    int value = 0;
    for (int i = 0; i < 4; i++) {
      int digit = jsonAsciiHexDigit(text.charAt(offset[0]++));
      if (digit < 0) {
        throw jsonFailure(offset, "invalid Unicode escape");
      }
      value = (value << 4) | digit;
    }
    return (char) value;
  }

  private static int jsonAsciiHexDigit(char digit) {
    if (digit >= '0' && digit <= '9') {
      return digit - '0';
    }
    if (digit >= 'a' && digit <= 'f') {
      return digit - 'a' + 10;
    }
    if (digit >= 'A' && digit <= 'F') {
      return digit - 'A' + 10;
    }
    return -1;
  }

  private static void jsonWhitespace(String text, int[] offset) {
    while (offset[0] < text.length()) {
      char current = text.charAt(offset[0]);
      if (current != ' ' && current != '\t' && current != '\n' && current != '\r') {
        return;
      }
      offset[0]++;
    }
  }

  private static boolean jsonConsume(String text, int[] offset, char expected) {
    if (offset[0] < text.length() && text.charAt(offset[0]) == expected) {
      offset[0]++;
      return true;
    }
    return false;
  }

  private static void jsonExpect(String text, int[] offset, char expected) {
    char actual = jsonNext(text, offset);
    if (actual != expected) {
      throw jsonFailure(offset, "expected '" + expected + "', got '" + actual + "'");
    }
  }

  private static char jsonNext(String text, int[] offset) {
    if (offset[0] >= text.length()) {
      throw jsonFailure(offset, "unexpected end of input");
    }
    return text.charAt(offset[0]++);
  }

  private static IllegalArgumentException jsonFailure(int[] offset, String message) {
    return new IllegalArgumentException(message + " at offset " + offset[0]);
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
