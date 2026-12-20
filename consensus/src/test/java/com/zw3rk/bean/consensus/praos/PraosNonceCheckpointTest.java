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
package com.zw3rk.bean.consensus.praos;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Byte and failure contracts for the settled Praos nonce checkpoint. */
final class PraosNonceCheckpointTest {

  private static final byte[] HASH = bytes(0xaa);
  private static final String ISSUER_A = "a1".repeat(28);
  private static final String ISSUER_Z = "fe".repeat(28);
  private static final PraosNonces NONCES =
      new PraosNonces(nonce(1), Nonce.NEUTRAL, nonce(2), Nonce.NEUTRAL, nonce(4));

  @Test
  void writesExactBnp3BytesWithDeterministicallySortedCounters(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, Map.of(ISSUER_Z, 9L, ISSUER_A, 7L))
        .writeTo(file);

    String payloadHex =
        "424e5033"
            + "0000000000000001"
            + "00000020"
            + "aa".repeat(32)
            + "0000000000000002"
            + "00000020"
            + "01".repeat(32)
            + "00000000"
            + "00000020"
            + "02".repeat(32)
            + "00000000"
            + "00000020"
            + "04".repeat(32)
            + "00000000"
            + "00000002"
            + "0038"
            + HexFormat.of().formatHex(ISSUER_A.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "0000000000000007"
            + "0038"
            + HexFormat.of().formatHex(ISSUER_Z.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "0000000000000009";
    byte[] payload = HexFormat.of().parseHex(payloadHex);
    assertEquals(
        payloadHex + HexFormat.of().formatHex(Blake2b.hash256(payload)),
        HexFormat.of().formatHex(Files.readAllBytes(file)));
    assertFalse(Files.exists(dir.resolve("praos-nonce.tmp")), "atomic temp was renamed away");
    PraosNonceCheckpoint loaded = PraosNonceCheckpoint.readFrom(file).orElseThrow();
    assertEquals(1L, loaded.slot());
    assertArrayEquals(HASH, loaded.hash());
    assertEquals(2L, loaded.epoch());
    assertEquals(NONCES, loaded.nonces());
    assertEquals(Map.of(ISSUER_A, 7L, ISSUER_Z, 9L), loaded.opcertCounters());
  }

  @Test
  void absentWrongMagicAndEveryTruncationFailSafeToEmpty(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty());

    new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, Map.of()).writeTo(file);
    byte[] valid = Files.readAllBytes(file);
    valid[0] = 0;
    Files.write(file, valid);
    assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty());

    new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, Map.of()).writeTo(file);
    valid = Files.readAllBytes(file);
    for (int length = 0; length < valid.length; length++) {
      Files.write(file, Arrays.copyOf(valid, length));
      assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty(), "truncation length " + length);
    }
  }

  @Test
  void sameLengthPayloadBitFlipsFailClosed(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, Map.of(ISSUER_Z, 9L, ISSUER_A, 7L))
        .writeTo(file);
    byte[] valid = Files.readAllBytes(file);

    // Each offset is a semantically unconstrained payload byte in BNP3: the block hash, epoch,
    // three non-neutral nonces, and both nonnegative counters. Shape-only decoding accepts these
    // same-length corruptions, but a persisted consensus seed must fail closed on every one.
    for (int offset : new int[] {16, 55, 60, 100, 140, 241, 307}) {
      byte[] corrupt = valid.clone();
      corrupt[offset] ^= 0x01;
      Files.write(file, corrupt);
      assertTrue(
          PraosNonceCheckpoint.readFrom(file).isEmpty(),
          "same-length corruption at payload offset " + offset);
    }
  }

  @Test
  void integrityUncheckedBnp1IsNotAcceptedAsAResumableCheckpoint(@TempDir Path dir)
      throws Exception {
    Path file = dir.resolve("praos-nonce");
    Files.write(file, rawBnp1Checkpoint(1L, HASH, 2L, nonceBytes(), 0, List.of()));

    assertTrue(
        PraosNonceCheckpoint.readFrom(file).isEmpty(),
        "legacy BNP1 has no integrity digest and must require an explicit validated migration");
  }

  @Test
  void strictResumeReadDistinguishesAbsentFromPresentInvalid(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    assertEquals(Optional.empty(), invokeStrictResumeRead(file));

    Files.write(file, rawBnp1Checkpoint(1L, HASH, 2L, nonceBytes(), 0, List.of()));
    java.lang.reflect.InvocationTargetException failure =
        assertThrows(
            java.lang.reflect.InvocationTargetException.class,
            () ->
                PraosNonceCheckpoint.class
                    .getMethod("readForResume", Path.class)
                    .invoke(null, file));
    assertInstanceOf(IllegalStateException.class, failure.getCause());
    assertTrue(
        failure.getCause().getMessage().contains("refold"),
        "startup failure gives explicit safe recovery guidance");
  }

  @Test
  void oversizedSidecarIsRejectedBeforePayloadAllocation(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    try (java.io.RandomAccessFile oversized = new java.io.RandomAccessFile(file.toFile(), "rw")) {
      oversized.setLength(PraosNonceCheckpoint.MAX_FILE_BYTES + 1L);
    }

    assertEquals(Optional.empty(), PraosNonceCheckpoint.readFrom(file));
    assertThrows(IllegalStateException.class, () -> PraosNonceCheckpoint.readForResume(file));
  }

  @Test
  void constructorAndAccessorsDoNotShareMutableState() {
    byte[] hash = HASH.clone();
    Map<String, Long> counters = new HashMap<>(Map.of(ISSUER_A, 3L));
    PraosNonceCheckpoint checkpoint = new PraosNonceCheckpoint(1L, hash, 2L, NONCES, counters);
    hash[0] = 99;
    counters.put(ISSUER_Z, 4L);
    byte[] returned = checkpoint.hash();
    returned[0] = 88;

    assertArrayEquals(HASH, checkpoint.hash());
    assertEquals(Map.of(ISSUER_A, 3L), checkpoint.opcertCounters());
    assertThrows(
        UnsupportedOperationException.class, () -> checkpoint.opcertCounters().put(ISSUER_Z, 5L));
  }

  @Test
  void checkpointUsesHashArrayContentValueSemantics() {
    PraosNonceCheckpoint left =
        new PraosNonceCheckpoint(1L, HASH.clone(), 2L, NONCES, Map.of(ISSUER_A, 3L));
    PraosNonceCheckpoint equal =
        new PraosNonceCheckpoint(1L, HASH.clone(), 2L, NONCES, Map.of(ISSUER_A, 3L));
    PraosNonceCheckpoint different =
        new PraosNonceCheckpoint(1L, bytes(7), 2L, NONCES, Map.of(ISSUER_A, 3L));

    assertEquals(left, equal);
    assertEquals(left.hashCode(), equal.hashCode());
    org.junit.jupiter.api.Assertions.assertNotEquals(left, different);
  }

  @Test
  void constructorRejectsSemanticallyInvalidCheckpointState() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new PraosNonceCheckpoint(-1L, HASH, 2L, NONCES, Map.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PraosNonceCheckpoint(1L, HASH, -1L, NONCES, Map.of()));
    for (int length : new int[] {0, 31, 33}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new PraosNonceCheckpoint(1L, new byte[length], 2L, NONCES, Map.of()));
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PraosNonceCheckpoint(
                1L,
                HASH,
                2L,
                new PraosNonces(
                    new Nonce(new byte[31]), Nonce.NEUTRAL, nonce(2), nonce(3), nonce(4)),
                Map.of()));
    for (String invalidIssuer : List.of("a1".repeat(27), "A1".repeat(28), "g1".repeat(28), "")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, Map.of(invalidIssuer, 1L)));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, Map.of(ISSUER_A, -1L)));
    assertThrows(
        NullPointerException.class, () -> new PraosNonceCheckpoint(1L, null, 2L, NONCES, Map.of()));
    assertThrows(
        NullPointerException.class, () -> new PraosNonceCheckpoint(1L, HASH, 2L, null, Map.of()));
    assertThrows(
        NullPointerException.class, () -> new PraosNonceCheckpoint(1L, HASH, 2L, NONCES, null));
  }

  @Test
  void corruptButSyntacticallyCompleteCorpusFailsClosed(@TempDir Path dir) throws Exception {
    List<Map.Entry<String, Long>> validCounters = List.of(Map.entry(ISSUER_A, 7L));
    List<byte[]> corpus = new ArrayList<>();
    corpus.add(rawCheckpoint(-1L, HASH, 2L, nonceBytes(), 1, validCounters));
    corpus.add(rawCheckpoint(1L, HASH, -1L, nonceBytes(), 1, validCounters));
    corpus.add(rawCheckpoint(1L, new byte[31], 2L, nonceBytes(), 1, validCounters));
    List<byte[]> shortNonce = nonceBytes();
    shortNonce.set(2, new byte[31]);
    corpus.add(rawCheckpoint(1L, HASH, 2L, shortNonce, 1, validCounters));
    corpus.add(
        rawCheckpoint(1L, HASH, 2L, nonceBytes(), 1, List.of(Map.entry("A1".repeat(28), 7L))));
    corpus.add(rawCheckpoint(1L, HASH, 2L, nonceBytes(), 1, List.of(Map.entry(ISSUER_A, -1L))));
    corpus.add(
        rawCheckpoint(
            1L,
            HASH,
            2L,
            nonceBytes(),
            2,
            List.of(Map.entry(ISSUER_A, 7L), Map.entry(ISSUER_A, 8L))));
    corpus.add(rawCheckpoint(1L, HASH, 2L, nonceBytes(), 20_001, List.of()));
    byte[] trailing = rawCheckpoint(1L, HASH, 2L, nonceBytes(), 1, validCounters);
    corpus.add(Arrays.copyOf(trailing, trailing.length + 1));

    Path file = dir.resolve("praos-nonce");
    for (int i = 0; i < corpus.size(); i++) {
      Files.write(file, corpus.get(i));
      assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty(), "corrupt corpus entry " + i);
    }
  }

  @Test
  void defaultPathIsAlwaysScopedBelowTheSuppliedStateDirectory() {
    assertEquals(
        Path.of("/srv/bean/preprod/praos-nonce"),
        PraosNonceCheckpoint.defaultPath(Path.of("/srv/bean/preprod")));
  }

  /** NONCE31-1 (+): a channel that dribbles 7 bytes at a time is still drained completely. */
  @Test
  void writeFullyDrainsAChannelThatWritesSevenBytesAtATime() throws Exception {
    byte[] payload = bytes(0x1b);
    java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(payload.clone());
    List<byte[]> chunks = new ArrayList<>();
    java.nio.channels.WritableByteChannel dribble =
        new java.nio.channels.WritableByteChannel() {
          private boolean open = true;

          @Override
          public int write(java.nio.ByteBuffer src) {
            int n = Math.min(7, src.remaining());
            byte[] chunk = new byte[n];
            src.get(chunk);
            chunks.add(chunk);
            return n;
          }

          @Override
          public boolean isOpen() {
            return open;
          }

          @Override
          public void close() {
            open = false;
          }
        };

    PraosNonceCheckpoint.writeFully(dribble, buf);

    assertFalse(buf.hasRemaining(), "the buffer must be fully drained");
    ByteArrayOutputStream joined = new ByteArrayOutputStream();
    for (byte[] chunk : chunks) {
      joined.write(chunk);
    }
    assertArrayEquals(payload, joined.toByteArray(), "every byte must reach the channel");
  }

  /** NONCE31-1 (-): a channel that makes zero progress fails loudly, not silently truncated. */
  @Test
  void writeFullyThrowsOnZeroProgress() {
    java.nio.channels.WritableByteChannel stalled =
        new java.nio.channels.WritableByteChannel() {
          @Override
          public int write(java.nio.ByteBuffer src) {
            return 0;
          }

          @Override
          public boolean isOpen() {
            return true;
          }

          @Override
          public void close() {}
        };

    java.io.IOException failure =
        assertThrows(
            java.io.IOException.class,
            () -> PraosNonceCheckpoint.writeFully(stalled, java.nio.ByteBuffer.wrap(bytes(9))));
    assertTrue(failure.getMessage().contains("short write"), failure.getMessage());
  }

  /** NONCE31-1 (+): draining an already-empty buffer is a no-op that never touches the channel. */
  @Test
  void writeFullyOnAnEmptyBufferWritesNothing() throws Exception {
    int[] calls = {0};
    java.nio.channels.WritableByteChannel counting =
        new java.nio.channels.WritableByteChannel() {
          @Override
          public int write(java.nio.ByteBuffer src) {
            calls[0]++;
            return src.remaining();
          }

          @Override
          public boolean isOpen() {
            return true;
          }

          @Override
          public void close() {}
        };

    PraosNonceCheckpoint.writeFully(counting, java.nio.ByteBuffer.allocate(0));

    assertEquals(0, calls[0], "an empty buffer must not issue any write");
  }

  private static byte[] rawCheckpoint(
      long slot,
      byte[] hash,
      long epoch,
      List<byte[]> nonceValues,
      int declaredCounterCount,
      List<Map.Entry<String, Long>> counters)
      throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      out.writeInt(0x424E5032);
      out.writeLong(slot);
      out.writeInt(hash.length);
      out.write(hash);
      out.writeLong(epoch);
      for (byte[] nonce : nonceValues) {
        out.writeInt(nonce.length);
        out.write(nonce);
      }
      out.writeInt(declaredCounterCount);
      for (Map.Entry<String, Long> counter : counters) {
        out.writeUTF(counter.getKey());
        out.writeLong(counter.getValue());
      }
    }
    byte[] payload = bytes.toByteArray();
    ByteArrayOutputStream encoded = new ByteArrayOutputStream();
    encoded.write(payload);
    encoded.write(Blake2b.hash256(payload));
    return encoded.toByteArray();
  }

  private static byte[] rawBnp1Checkpoint(
      long slot,
      byte[] hash,
      long epoch,
      List<byte[]> nonceValues,
      int declaredCounterCount,
      List<Map.Entry<String, Long>> counters)
      throws Exception {
    byte[] bnp2 = rawCheckpoint(slot, hash, epoch, nonceValues, declaredCounterCount, counters);
    byte[] bnp1 = Arrays.copyOf(bnp2, bnp2.length - 32);
    bnp1[3] = 0x31;
    return bnp1;
  }

  @SuppressWarnings("unchecked")
  private static Optional<PraosNonceCheckpoint> invokeStrictResumeRead(Path file) throws Exception {
    return (Optional<PraosNonceCheckpoint>)
        PraosNonceCheckpoint.class.getMethod("readForResume", Path.class).invoke(null, file);
  }

  @Test
  void legacyBnp2CheckpointReadsWithNeutralPreviousEpochNonce(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    // The rawCheckpoint helper writes the BNP2 layout (five nonces, digest-sealed): backwards
    // compatibility means it still resumes, with the pre-Peras field defaulted to NEUTRAL.
    Files.write(file, rawCheckpoint(1L, HASH, 2L, nonceBytes(), 0, List.of()));
    PraosNonceCheckpoint loaded = PraosNonceCheckpoint.readFrom(file).orElseThrow();
    assertEquals(NONCES, loaded.nonces());
    assertEquals(Nonce.NEUTRAL, loaded.nonces().previousEpochNonce());
  }

  @Test
  void bnp3CheckpointRoundTripsPreviousEpochNonce(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    PraosNonces nonces =
        new PraosNonces(nonce(1), Nonce.NEUTRAL, nonce(2), Nonce.NEUTRAL, nonce(4), nonce(9));
    new PraosNonceCheckpoint(3L, HASH, 4L, nonces, Map.of(ISSUER_A, 5L)).writeTo(file);
    PraosNonceCheckpoint loaded = PraosNonceCheckpoint.readFrom(file).orElseThrow();
    assertEquals(nonces, loaded.nonces());
    assertEquals(nonce(9), loaded.nonces().previousEpochNonce());
  }

  @Test
  void tickEpochStoresTheOutgoingEpochNonceAsPreviousEpochNonce() {
    // Upstream PolyPraos tick: previousEpochNonce := the epoch nonce being left behind
    // (cert-validation state for the ended epoch; leadership still seeds from `epoch` alone).
    assertEquals(NONCES.epoch(), NONCES.tickEpoch().previousEpochNonce());
  }

  private static List<byte[]> nonceBytes() {
    return new ArrayList<>(List.of(bytes(1), new byte[0], bytes(2), new byte[0], bytes(4)));
  }

  private static Nonce nonce(int value) {
    return new Nonce(bytes(value));
  }

  private static byte[] bytes(int value) {
    byte[] bytes = new byte[32];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
