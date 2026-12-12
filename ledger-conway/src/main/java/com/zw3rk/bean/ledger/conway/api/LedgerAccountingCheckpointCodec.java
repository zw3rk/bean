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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

/** Private framing and semantic validation for the accounting provider's opaque checkpoint. */
final class LedgerAccountingCheckpointCodec {

  private static final String MAGIC = "bean-ledger-accounting-provider";

  /**
   * Format 4 adds the reward pulser of a fold from genesis ({@code LedgerAccountingRewardPulser}),
   * T3.
   */
  private static final int VERSION = 4;

  private static final int LEGACY_VERSION = 2;

  /** The format without the reward pulser: refused by {@link #unwrap}. */
  private static final int FORMAT_WITHOUT_REWARD_PULSER = 3;

  private static final int WRAPPER_ARITY = 4;

  private LedgerAccountingCheckpointCodec() {}

  static byte[] wrap(byte[] payload) {
    // No defensive copy: writeBytes copies into the writer and sha256 only reads, so the payload
    // is never retained — the clone only added a full pass over the bytes.
    return wrapSections(java.util.List.of(payload));
  }

  /**
   * As {@link #wrap}, but over pre-split sections: the bytes equal {@code wrap(concat(sections))},
   * without ever building that concatenation. One pre-sized writer takes the framing plus every
   * section in a single pass, and the digest folds each section as it is copied in — one copy and
   * one hash pass total, instead of the concat array plus the writer copy plus a separate hash
   * pass. {@link #writeTo} already streams this shape to a file; this is its in-memory twin.
   */
  static byte[] wrapSections(java.util.List<byte[]> sections) {
    long total = 0L;
    for (byte[] section : sections) {
      total = Math.addExact(total, section.length);
    }
    if (total > Integer.MAX_VALUE - 256) {
      throw new IllegalStateException(
          "the checkpoint ("
              + total
              + " bytes) exceeds a Java array: write it with writeTo(Path)");
    }
    // Framing overhead is tens of bytes; the slack keeps a single allocation exact.
    CborWriter writer = new CborWriter((int) Math.min(Integer.MAX_VALUE - 8, total + 256));
    writer.writeArrayHeader(WRAPPER_ARITY).writeText(MAGIC).writeUInt(VERSION);
    writer.writeByteStringHeader(total);
    // A local digest, not the thread-local: the loop below holds it across section writes, and a
    // re-entrant sha256 (block fingerprinting on a checkpointed boundary) would reset shared
    // state mid-hash. One instance per checkpoint costs nothing here.
    MessageDigest digest = newSha256();
    for (byte[] section : sections) {
      digest.update(section);
      writer.writeEncoded(section);
    }
    writer.writeBytes(digest.digest());
    return writer.toByteArray();
  }

  static Decoded unwrap(byte[] checkpoint) {
    // No defensive copy: the reader only reads, and the extracted payload and hash are copied out
    // by CborSegments.bytes — the clone only added a full pass over the bytes.
    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    requireArray(reader, WRAPPER_ARITY, "accounting provider checkpoint");
    String magic = reader.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting provider checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(reader.readUInt());
    if (version == FORMAT_WITHOUT_REWARD_PULSER) {
      // T3: written by a fold that computed every reward update by the rules of protocol major 7
      // and later. A fold from genesis behind it may already have paid rewards of the epochs
      // before major 7 that the chain never paid, and it holds neither the protocol major of the
      // epoch its next update rewards nor the registrations that update's pulser read.
      throw new IllegalStateException(
          "accounting provider checkpoint format 3 is not resumed from: it holds neither the"
              + " protocol version of the epoch its next reward update rewards nor the stake"
              + " credentials registered when that update's pulser started, and a fold from"
              + " genesis that wrote it computed the rewards of the epochs before protocol"
              + " version 7 by the later rules; a refold follows: seed the provider again from a"
              + " ledger snapshot or from genesis and fold the blocks since");
    }
    if (version != VERSION && version != LEGACY_VERSION) {
      throw new IllegalStateException(
          "unsupported accounting provider checkpoint version: " + version);
    }
    byte[] payload = CborSegments.bytes(reader.readByteString());
    byte[] claimedHash = CborSegments.bytes(reader.readByteString());
    requireConsumed(reader, "accounting provider checkpoint");
    if (!MessageDigest.isEqual(claimedHash, sha256(payload))) {
      throw new IllegalStateException("accounting provider checkpoint payload hash mismatch");
    }
    return new Decoded(version, payload);
  }

  /** As {@link Decoded}, the payload a slice of the (mapped) checkpoint, not a copy. */
  record SegmentDecoded(int version, MemorySegment payload) {}

  /**
   * {@link #unwrap(byte[])} over a segment of any size (a mapped checkpoint file): the same
   * framing, versions and hash check; the payload is a zero-copy slice.
   */
  static SegmentDecoded unwrap(MemorySegment checkpoint) {
    CborReader reader = new CborReader(checkpoint);
    requireArray(reader, WRAPPER_ARITY, "accounting provider checkpoint");
    String magic = reader.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting provider checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(reader.readUInt());
    if (version != VERSION) {
      throw new IllegalStateException(
          "a checkpoint file must be format "
              + VERSION
              + " (older formats restore from bytes): "
              + version);
    }
    MemorySegment payload = reader.readByteString();
    byte[] claimedHash = CborSegments.bytes(reader.readByteString());
    requireConsumed(reader, "accounting provider checkpoint");
    if (!MessageDigest.isEqual(claimedHash, sha256(payload))) {
      throw new IllegalStateException("accounting provider checkpoint payload hash mismatch");
    }
    return new SegmentDecoded(version, payload);
  }

  /**
   * A checkpoint payload that encodes itself to a byte stream without ever holding its bytes whole.
   * The encoding must be deterministic: it runs twice per {@link #writeTo} (once to measure and
   * hash, once to emit), and the two runs must produce identical bytes.
   */
  interface PayloadEncoder {
    void encodeTo(java.io.OutputStream payloadBytes) throws java.io.IOException;
  }

  /** The streaming buffer size: large section bytes cross in chunks of at most this. */
  static final int STREAM_BUFFER_BYTES = 64 * 1024;

  /**
   * Write {@link #wrap}'s framing of the concatenated {@code payloadSections} to {@code out},
   * section by section: the bytes equal {@code wrap(concat(payloadSections))}, without that array
   * and without holding the whole document. The caller's stream is flushed, never closed.
   */
  static void writeTo(java.io.OutputStream out, java.util.List<byte[]> payloadSections)
      throws java.io.IOException {
    long total = 0L;
    for (byte[] section : payloadSections) {
      total = Math.addExact(total, section.length);
    }
    MessageDigest digest = newSha256();
    out.write(
        new CborWriter(64)
            .writeArrayHeader(WRAPPER_ARITY)
            .writeText(MAGIC)
            .writeUInt(VERSION)
            .toByteArray());
    out.write(byteStringHeader(total));
    for (byte[] section : payloadSections) {
      digest.update(section);
      writeChunked(out, section);
    }
    out.write(new CborWriter(40).writeBytes(digest.digest()).toByteArray());
    out.flush();
  }

  /**
   * Write a {@link PayloadEncoder}'s payload under {@link #wrap}'s framing to {@code out}, in O(1)
   * Java heap: a first pass over a discarding stream measures the payload and hashes it, then the
   * wrapper header, the re-encoded payload, and the hash stream out in {@link #STREAM_BUFFER_BYTES}
   * chunks. No multi-hundred-megabyte {@code byte[]} is ever allocated. The second pass is hashed
   * too and must equal the first; a payload that changed between the passes fails closed instead
   * of writing a corrupt checkpoint. The caller's stream is flushed, never closed.
   */
  static void writeTo(java.io.OutputStream out, PayloadEncoder payload) throws java.io.IOException {
    java.io.OutputStream nullOut = java.io.OutputStream.nullOutputStream();
    CountingOutputStream counted = new CountingOutputStream(nullOut);
    MessageDigest first = newSha256();
    payload.encodeTo(new java.security.DigestOutputStream(counted, first));
    long total = counted.written;
    byte[] hash = first.digest();
    out.write(
        new CborWriter(64)
            .writeArrayHeader(WRAPPER_ARITY)
            .writeText(MAGIC)
            .writeUInt(VERSION)
            .toByteArray());
    out.write(byteStringHeader(total));
    MessageDigest second = newSha256();
    payload.encodeTo(new java.security.DigestOutputStream(out, second));
    if (!MessageDigest.isEqual(hash, second.digest())) {
      throw new IllegalStateException(
          "checkpoint payload changed between its measure and write passes");
    }
    out.write(new CborWriter(40).writeBytes(hash).toByteArray());
    out.flush();
  }

  /** Copy {@code bytes} to {@code out} in {@link #STREAM_BUFFER_BYTES} chunks, never whole. */
  static void writeChunked(java.io.OutputStream out, byte[] bytes) throws java.io.IOException {
    for (int at = 0; at < bytes.length; at += STREAM_BUFFER_BYTES) {
      out.write(bytes, at, Math.min(STREAM_BUFFER_BYTES, bytes.length - at));
    }
  }

  /**
   * Write {@link #wrap}'s framing of the concatenated {@code payloadSections} to {@code file},
   * section by section: the bytes equal {@code wrap(concat(payloadSections))}, without that array.
   * Written to a sibling temporary file and moved into place.
   */
  static void writeTo(java.nio.file.Path file, java.util.List<byte[]> payloadSections)
      throws java.io.IOException {
    long total = 0L;
    for (byte[] section : payloadSections) {
      total = Math.addExact(total, section.length);
    }
    // Local, for the same re-entrancy reason as wrapSections: the digest is held across the
    // whole section loop.
    MessageDigest digest = newSha256();
    java.nio.file.Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    try (java.nio.channels.FileChannel channel =
            java.nio.channels.FileChannel.open(
                tmp,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                java.nio.file.StandardOpenOption.WRITE);
        java.io.OutputStream out =
            new java.io.BufferedOutputStream(java.nio.channels.Channels.newOutputStream(channel), 1 << 20)) {
      out.write(
          new CborWriter(64)
              .writeArrayHeader(WRAPPER_ARITY)
              .writeText(MAGIC)
              .writeUInt(VERSION)
              .toByteArray());
      out.write(byteStringHeader(total));
      for (byte[] section : payloadSections) {
        digest.update(section);
        out.write(section);
      }
      out.write(new CborWriter(40).writeBytes(digest.digest()).toByteArray());
      out.flush();
      channel.force(true); // on disk before the move makes it the checkpoint
    } catch (java.io.IOException | RuntimeException failure) {
      java.nio.file.Files.deleteIfExists(tmp);
      throw failure;
    }
    java.nio.file.Files.move(
        tmp,
        file,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  /**
   * Write a {@link PayloadEncoder}'s payload under {@link #wrap}'s framing to {@code file}, in O(1)
   * Java heap: the payload is measured, hashed and streamed straight into a sibling temporary file
   * (buffered {@link #STREAM_BUFFER_BYTES} at a time), which is then moved into place atomically.
   * The bytes equal {@code wrap} of the same payload. A payload past the size of a Java array can
   * be written.
   */
  static void writeTo(java.nio.file.Path file, PayloadEncoder payload) throws java.io.IOException {
    java.nio.file.Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    try (java.nio.channels.FileChannel channel =
            java.nio.channels.FileChannel.open(
                tmp,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                java.nio.file.StandardOpenOption.WRITE);
        java.io.OutputStream out =
            new java.io.BufferedOutputStream(
                java.nio.channels.Channels.newOutputStream(channel), STREAM_BUFFER_BYTES)) {
      writeTo(out, payload);
      out.flush();
      channel.force(true); // on disk before the move makes it the checkpoint
    } catch (java.io.IOException | RuntimeException failure) {
      java.nio.file.Files.deleteIfExists(tmp);
      throw failure;
    }
    java.nio.file.Files.move(
        tmp,
        file,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  /**
   * Map {@code file} read-only into {@code arena} and unwrap it without ever copying it whole: the
   * same framing, versions and hash check as {@link #unwrap(MemorySegment)}, with the payload a
   * zero-copy slice of the mapping. The returned slice (like the mapping) is only valid while the
   * caller's {@code arena} is alive. SHA-256 is verified in chunks, never over one array.
   */
  static SegmentDecoded readFrom(java.nio.file.Path file, java.lang.foreign.Arena arena)
      throws java.io.IOException {
    try (java.nio.channels.FileChannel channel =
        java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ)) {
      MemorySegment mapped =
          channel.map(
              java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
      return unwrap(mapped);
    }
  }

  /** Counts bytes crossing to a sink that is otherwise discarded (the measure pass). */
  private static final class CountingOutputStream extends java.io.OutputStream {
    private final java.io.OutputStream out;
    private long written;

    private CountingOutputStream(java.io.OutputStream out) {
      this.out = out;
    }

    @Override
    public void write(int b) throws java.io.IOException {
      out.write(b);
      written++;
    }

    @Override
    public void write(byte[] b, int off, int len) throws java.io.IOException {
      out.write(b, off, len);
      written += len;
    }
  }

  /** The canonical (shortest) CBOR head of a byte string of {@code length} bytes. */
  static byte[] byteStringHeader(long length) {
    if (length < 24) {
      return new byte[] {(byte) (0x40 | length)};
    }
    if (length < 0x100) {
      return new byte[] {0x58, (byte) length};
    }
    if (length < 0x10000) {
      return new byte[] {0x59, (byte) (length >>> 8), (byte) length};
    }
    if (length < 0x1_0000_0000L) {
      return new byte[] {
        0x5A, (byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length
      };
    }
    byte[] head = new byte[9];
    head[0] = 0x5B;
    for (int i = 0; i < 8; i++) {
      head[8 - i] = (byte) (length >>> (8 * i));
    }
    return head;
  }

  /**
   * One SHA-256 per thread, reused across the fold. {@code MessageDigest.getInstance} ran on every
   * block fingerprint and every checkpoint hash — a provider lookup plus an allocation on the hot
   * path. The digest is reset before each use ({@code MessageDigest} is not thread-safe, hence
   * thread-local). Identical bytes out; only the lookup is skipped.
   */
  private static final ThreadLocal<MessageDigest> SHA256 =
      ThreadLocal.withInitial(
          () -> {
            try {
              return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
              throw new IllegalStateException("SHA-256 unavailable", impossible);
            }
          });

  /** A reset SHA-256 ready for exactly one hashing. */
  private static MessageDigest sha256Digest() {
    MessageDigest digest = SHA256.get();
    digest.reset();
    return digest;
  }

  /** A fresh SHA-256 for callers that hold the digest across a loop (no shared state at all). */
  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  /** SHA-256 of a segment of any size, in chunks. */
  static byte[] sha256(MemorySegment value) {
    MessageDigest digest = sha256Digest();
    long size = value.byteSize();
    long chunk = 1L << 26;
    for (long at = 0; at < size; at += chunk) {
      digest.update(value.asSlice(at, Math.min(chunk, size - at)).asByteBuffer());
    }
    return digest.digest();
  }

  record Decoded(int version, byte[] payload) {

    Decoded {
      payload = payload.clone();
    }

    @Override
    public byte[] payload() {
      return payload.clone();
    }
  }

  static void validateFrontier(
      LedgerAccountingProvider.Frontier frontier, byte[] lastBlockFingerprint) {
    if (frontier.atOrigin() && lastBlockFingerprint != null) {
      throw new IllegalStateException(
          "checkpoint origin frontier cannot carry a block fingerprint");
    }
    if (lastBlockFingerprint != null && lastBlockFingerprint.length != 32) {
      throw new IllegalStateException("checkpoint block fingerprint must be 32 bytes");
    }
  }

  static void validateLiveStake(
      Map<Credential, Long> byCredential,
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Transaction.Input, Long> liveOutputCoins) {
    validateLiveStake(byCredential, index, Map.of(), Map.of(), liveOutputCoins);
  }

  static void validateLiveStake(
      Map<Credential, Long> byCredential,
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex,
      Map<Transaction.Input, Long> liveOutputCoins) {
    Map<Credential, Long> derived = new HashMap<>();
    for (Map.Entry<Transaction.Input, IncrementalStake.StakeRef> entry : index.entrySet()) {
      IncrementalStake.StakeRef ref = entry.getValue();
      if (ref.coin() < 0) {
        throw new IllegalStateException("checkpoint live-stake index contains a negative coin");
      }
      Long outputCoin = liveOutputCoins.get(entry.getKey());
      if (outputCoin == null || outputCoin.longValue() != ref.coin()) {
        throw new IllegalStateException(
            "checkpoint live-stake input is missing or differs in the all-output coin index");
      }
      derived.merge(ref.credential(), ref.coin(), Math::addExact);
    }
    if (liveOutputCoins.values().stream().anyMatch(coin -> coin < 0)) {
      throw new IllegalStateException("checkpoint live-output index contains a negative coin");
    }
    derived.entrySet().removeIf(entry -> entry.getValue() == 0);
    Map<Credential, Long> normalized = new HashMap<>();
    byCredential.forEach(
        (credential, amount) -> {
          if (amount < 0) {
            throw new IllegalStateException(
                "checkpoint live-stake aggregate contains a negative coin");
          }
          if (amount != 0) {
            normalized.put(credential, amount);
          }
        });
    if (!normalized.equals(derived)) {
      throw new IllegalStateException(
          "checkpoint live-stake aggregate does not match its per-output index");
    }
    for (Map.Entry<Transaction.Input, IncrementalStake.PointerStakeRef> entry :
        pointerIndex.entrySet()) {
      if (index.containsKey(entry.getKey())) {
        throw new IllegalStateException(
            "checkpoint live-stake input appears in both credential and pointer indices");
      }
      IncrementalStake.PointerStakeRef ref = entry.getValue();
      if (ref.coin() < 0) {
        throw new IllegalStateException(
            "checkpoint live-stake pointer index contains a negative coin");
      }
      Long outputCoin = liveOutputCoins.get(entry.getKey());
      if (outputCoin == null || outputCoin.longValue() != ref.coin()) {
        throw new IllegalStateException(
            "checkpoint live-stake pointer input is missing or differs in the all-output coin"
                + " index");
      }
    }
    Map<Addresses.StakePointer, Long> derivedPointers = new HashMap<>();
    for (IncrementalStake.PointerStakeRef ref : pointerIndex.values()) {
      derivedPointers.merge(ref.pointer(), ref.coin(), Math::addExact);
    }
    derivedPointers.entrySet().removeIf(entry -> entry.getValue() == 0);
    Map<Addresses.StakePointer, Long> normalizedPointers = new HashMap<>();
    byPointer.forEach(
        (pointer, amount) -> {
          if (amount < 0) {
            throw new IllegalStateException(
                "checkpoint live-stake pointer aggregate contains a negative coin");
          }
          if (amount != 0) {
            normalizedPointers.put(pointer, amount);
          }
        });
    if (!normalizedPointers.equals(derivedPointers)) {
      throw new IllegalStateException(
          "checkpoint pointer live-stake aggregate does not match its per-output index");
    }
  }

  static byte[] sha256(byte[] value) {
    return sha256Digest().digest(value);
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    LedgerAccountingProvider.requireArray(reader, expected, label);
  }

  private static void requireConsumed(CborReader reader, String label) {
    LedgerAccountingProvider.requireConsumed(reader, label);
  }
}
