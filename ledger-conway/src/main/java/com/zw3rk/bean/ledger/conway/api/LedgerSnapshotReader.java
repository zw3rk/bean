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

import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.zip.CRC32;

/**
 * Bounded, forward-only reader for a cardano-node {@code utxohd-mem} ledger snapshot.
 *
 * <p>The facade deliberately exposes only immutable value data. Snapshot implementation classes,
 * CBOR machinery, native memory, and ledger validation types do not cross this boundary. The
 * protocol-parameter array is the one exception to semantic re-encoding: it is copied exactly from
 * {@code state}, because consumers must be able to re-serve that source item byte-for-byte. Output
 * CBOR is instead freshly encoded from decoded semantics, with a deterministic outer map and exact
 * reference-script source bytes so their hashes remain valid.
 *
 * <p>A reader permits one active {@link OutputCursor} at a time. Reader operations and cursor
 * operations are confined to their creator threads; {@link #close()} is the exception so an owner
 * may perform emergency cleanup from another thread. Such cleanup serializes with an active cursor
 * operation before releasing its file channel and mapping arena. Sequential cursors are allowed
 * after the prior cursor closes.
 *
 * <p>The reader intentionally does not retain every transaction reference to prove global
 * uniqueness: doing so would defeat the bounded-heap contract. Consumers importing a snapshot into
 * a keyed store must reject duplicate references at that boundary.
 */
public final class LedgerSnapshotReader implements AutoCloseable {

  private static final int MAX_META_BYTES = 64 * 1024;
  private static final Comparator<Asset> ASSET_ORDER =
      (left, right) -> {
        int policy = compareUnsigned(left.policyId, right.policyId);
        return policy != 0 ? policy : compareUnsigned(left.assetName, right.assetName);
      };

  private final Path tablePath;
  private final int networkId;
  private final Limits limits;
  private final Header header;
  private final Thread creator;

  private boolean closed;
  private Cursor activeCursor;

  private LedgerSnapshotReader(
      Path tablePath, int networkId, Limits limits, Header header, Thread creator) {
    this.tablePath = tablePath;
    this.networkId = networkId;
    this.limits = limits;
    this.header = header;
    this.creator = creator;
  }

  /**
   * Open and validate a snapshot directory.
   *
   * <p>{@code state}, {@code meta}, and either {@code tables/tvar} or the legacy flat {@code
   * tables} must be regular files and not symbolic links. Metadata must name backend {@code
   * utxohd-mem}, table codec version 1, and a checksum: either the node's {@code
   * crcOfConcat(crc(state), crc(tables))} or the IEEE CRC-32 of {@code state} alone.
   *
   * @throws IOException for filesystem I/O failures
   * @throws SnapshotFormatException for a present but unsupported, corrupt, or out-of-bounds
   *     snapshot
   */
  public static LedgerSnapshotReader open(Path snapshotDir, int networkId, Limits limits)
      throws IOException {
    Objects.requireNonNull(snapshotDir, "snapshotDir");
    Objects.requireNonNull(limits, "limits");
    if (networkId < 0 || networkId > 15) {
      throw new IllegalArgumentException("networkId must fit the CIP-19 network nibble (0..15)");
    }

    Path statePath = snapshotDir.resolve("state");
    Path metaPath = snapshotDir.resolve("meta");
    requireRegularFile(statePath);
    requireRegularFile(metaPath);
    Path tablePath = resolveTable(snapshotDir);

    byte[] metadata = readBounded(metaPath, MAX_META_BYTES, "metadata");
    byte[] state = readBounded(statePath, limits.maxStateBytes(), "state");
    long tableBytes = Files.size(tablePath);
    if (tableBytes > limits.maxTableBytes()) {
      throw format(
          tablePath,
          "table is " + tableBytes + " bytes, exceeding maxTableBytes=" + limits.maxTableBytes(),
          null,
          OptionalLong.empty());
    }

    LedgerSnapshotCodec.Metadata decodedMeta;
    try {
      decodedMeta = LedgerSnapshotCodec.decodeMetadata(metadata);
    } catch (RuntimeException e) {
      throw format(
          metaPath, "invalid snapshot metadata: " + safeMessage(e), e, OptionalLong.empty());
    }
    if (!"utxohd-mem".equals(decodedMeta.backend())) {
      throw format(
          metaPath,
          "unsupported snapshot backend " + decodedMeta.backend(),
          null,
          OptionalLong.empty());
    }
    if (decodedMeta.tablesCodecVersion() != 1) {
      throw format(
          metaPath,
          "unsupported tablesCodecVersion " + decodedMeta.tablesCodecVersion(),
          null,
          OptionalLong.empty());
    }
    // A real node writes crcOfConcat(crc(state), crc(tables)) (ouroboros-consensus V2/InMemory.hs
    // implTakeSnapshot), and its loader checks exactly that. The state-only form is kept for
    // snapshots written that way before (bean's own fixtures); it needs no table read. Only when it
    // does not match is the table CRC computed.
    long stateChecksum = LedgerSnapshotCodec.crc32(state);
    if (decodedMeta.checksum() != stateChecksum) {
      long nodeChecksum = LedgerSnapshotCodec.crcOfConcat(stateChecksum, crc32(tablePath));
      if (decodedMeta.checksum() != nodeChecksum) {
        throw format(
            statePath,
            "snapshot CRC-32 mismatch: metadata="
                + Long.toUnsignedString(decodedMeta.checksum())
                + ", crcOfConcat(state, tables)="
                + Long.toUnsignedString(nodeChecksum)
                + ", state="
                + Long.toUnsignedString(stateChecksum),
            null,
            OptionalLong.empty());
      }
    }
    try {
      Header header = LedgerSnapshotCodec.decodeHeader(state);
      return new LedgerSnapshotReader(tablePath, networkId, limits, header, Thread.currentThread());
    } catch (RuntimeException e) {
      throw format(statePath, "invalid snapshot state: " + safeMessage(e), e, OptionalLong.empty());
    }
  }

  /** Immutable snapshot header, including the exact raw protocol-parameter source item. */
  public synchronized Header header() {
    requireCreator();
    requireOpen();
    return header;
  }

  /**
   * Open the snapshot's output stream. Exactly one cursor may be active for this reader.
   *
   * @throws IOException if the table cannot be opened
   * @throws SnapshotFormatException if its framing is malformed or violates a configured bound
   */
  public synchronized OutputCursor openOutputs() throws IOException {
    requireCreator();
    requireOpen();
    if (activeCursor != null) {
      throw new IllegalStateException("a snapshot output cursor is already active");
    }
    try {
      LedgerSnapshotCodec.TableCursor decoded =
          LedgerSnapshotCodec.openTable(tablePath, networkId, limits);
      Cursor cursor = new Cursor(decoded, Thread.currentThread());
      activeCursor = cursor;
      return cursor;
    } catch (LedgerSnapshotCodec.DecodeException e) {
      throw tableFormat(e);
    } catch (RuntimeException e) {
      throw format(
          tablePath, "invalid snapshot table framing: " + safeMessage(e), e, OptionalLong.empty());
    }
  }

  /** Close the reader and any active cursor, releasing its channel and mapping arena. */
  @Override
  public void close() throws IOException {
    Cursor cursor;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      cursor = activeCursor;
      activeCursor = null;
    }
    if (cursor != null) {
      cursor.forceClose();
    }
  }

  private synchronized void released(Cursor cursor) {
    if (activeCursor == cursor) {
      activeCursor = null;
    }
  }

  private SnapshotFormatException tableFormat(LedgerSnapshotCodec.DecodeException failure) {
    return format(
        tablePath, "invalid snapshot table: " + safeMessage(failure), failure, failure.ordinal());
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("snapshot reader is closed");
    }
  }

  private void requireCreator() {
    if (Thread.currentThread() != creator) {
      throw new IllegalStateException("snapshot reader is confined to its creator thread");
    }
  }

  /** The IEEE CRC-32 of a whole file, streamed in 1 MiB chunks (the table can be gigabytes). */
  private static long crc32(Path file) throws IOException {
    CRC32 crc = new CRC32();
    ByteBuffer buffer = ByteBuffer.allocateDirect(1 << 20);
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
      while (channel.read(buffer) >= 0) {
        buffer.flip();
        crc.update(buffer);
        buffer.clear();
      }
    }
    return crc.getValue();
  }

  private static Path resolveTable(Path snapshotDir) throws IOException {
    Path nested = snapshotDir.resolve("tables").resolve("tvar");
    try {
      requireRegularFile(nested);
      return nested;
    } catch (NoSuchFileException missingNested) {
      Path legacy = snapshotDir.resolve("tables");
      BasicFileAttributes attributes;
      try {
        attributes =
            Files.readAttributes(legacy, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      } catch (NoSuchFileException missingLegacy) {
        throw missingNested;
      }
      if (attributes.isRegularFile() && !attributes.isSymbolicLink()) {
        return legacy;
      }
      if (attributes.isDirectory()) {
        throw missingNested;
      }
      throw format(
          legacy,
          "legacy table is not a regular non-symbolic-link file",
          null,
          OptionalLong.empty());
    }
  }

  private static void requireRegularFile(Path path) throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
      throw format(
          path,
          "required snapshot member is not a regular non-symbolic-link file",
          null,
          OptionalLong.empty());
    }
  }

  private static byte[] readBounded(Path path, long maximum, String label) throws IOException {
    try (FileChannel channel =
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      long size = channel.size();
      if (size > maximum) {
        throw format(
            path,
            label + " is " + size + " bytes, exceeding configured maximum " + maximum,
            null,
            OptionalLong.empty());
      }
      if (size > Integer.MAX_VALUE) {
        throw format(
            path,
            label + " cannot be materialised as a Java byte array",
            null,
            OptionalLong.empty());
      }
      ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(size));
      while (buffer.hasRemaining()) {
        if (channel.read(buffer) < 0) {
          throw format(path, label + " was truncated while being read", null, OptionalLong.empty());
        }
      }
      ByteBuffer growthProbe = ByteBuffer.allocate(1);
      if (channel.read(growthProbe) >= 0 || channel.size() > size) {
        throw format(path, label + " changed or grew while being read", null, OptionalLong.empty());
      }
      return buffer.array();
    }
  }

  private static SnapshotFormatException format(
      Path path, String message, Throwable cause, OptionalLong ordinal) {
    return new SnapshotFormatException(path, ordinal, message, cause);
  }

  private static String safeMessage(Throwable failure) {
    String message = failure.getMessage();
    return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
  }

  private static int compareUnsigned(byte[] left, byte[] right) {
    int common = Math.min(left.length, right.length);
    for (int i = 0; i < common; i++) {
      int compared = Integer.compare(Byte.toUnsignedInt(left[i]), Byte.toUnsignedInt(right[i]));
      if (compared != 0) {
        return compared;
      }
    }
    return Integer.compare(left.length, right.length);
  }

  /** Resource and allocation bounds applied before a snapshot value is published. */
  public record Limits(
      long maxStateBytes,
      long maxTableBytes,
      long maxOutputs,
      int maxMemPackTxOutBytes,
      int maxValueCborBytes,
      int maxAssetsPerOutput,
      int maxDatumBytes,
      int maxReferenceScriptBytes) {

    public Limits {
      if (maxStateBytes <= 0) {
        throw new IllegalArgumentException("maxStateBytes must be positive");
      }
      if (maxTableBytes <= 0) {
        throw new IllegalArgumentException("maxTableBytes must be positive");
      }
      if (maxOutputs < 0) {
        throw new IllegalArgumentException("maxOutputs must be non-negative");
      }
      if (maxMemPackTxOutBytes <= 0) {
        throw new IllegalArgumentException("maxMemPackTxOutBytes must be positive");
      }
      if (maxValueCborBytes <= 0) {
        throw new IllegalArgumentException("maxValueCborBytes must be positive");
      }
      if (maxAssetsPerOutput < 0) {
        throw new IllegalArgumentException("maxAssetsPerOutput must be non-negative");
      }
      if (maxDatumBytes < 0) {
        throw new IllegalArgumentException("maxDatumBytes must be non-negative");
      }
      if (maxReferenceScriptBytes < 0) {
        throw new IllegalArgumentException("maxReferenceScriptBytes must be non-negative");
      }
    }

    /** Conservative defaults suitable for a current mainnet snapshot. */
    public static Limits defaults() {
      return new Limits(
          64L << 20, 16L << 30, 20_000_000L, 16 << 20, 16 << 20, 100_000, 16 << 20, 16 << 20);
    }
  }

  /** Snapshot frontier plus the exact protocol-parameter source item. */
  public record Header(Frontier frontier, byte[] rawProtocolParametersCbor) {
    public Header {
      Objects.requireNonNull(frontier, "frontier");
      rawProtocolParametersCbor =
          Objects.requireNonNull(rawProtocolParametersCbor, "rawProtocolParametersCbor").clone();
    }

    @Override
    public byte[] rawProtocolParametersCbor() {
      return rawProtocolParametersCbor.clone();
    }
  }

  /** The snapshot is either at genesis origin or at one exact Conway block. */
  public sealed interface Frontier permits Origin, At {}

  /** Genesis origin. */
  public record Origin() implements Frontier {}

  /** An exact Conway block frontier. */
  public record At(long slot, byte[] hash, long blockNo) implements Frontier {
    public At {
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      if (blockNo < 0) {
        throw new IllegalArgumentException("blockNo must be non-negative");
      }
      hash = Objects.requireNonNull(hash, "hash").clone();
      if (hash.length != 32) {
        throw new IllegalArgumentException("frontier hash must be 32 bytes, got " + hash.length);
      }
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof At at
          && slot == at.slot
          && blockNo == at.blockNo
          && Arrays.equals(hash, at.hash);
    }

    @Override
    public int hashCode() {
      int result = Long.hashCode(slot);
      result = 31 * result + Arrays.hashCode(hash);
      return 31 * result + Long.hashCode(blockNo);
    }
  }

  /** Immutable transaction-output reference. */
  public record InputRef(byte[] transactionId, long index) {
    public InputRef {
      transactionId = Objects.requireNonNull(transactionId, "transactionId").clone();
      if (transactionId.length != 32) {
        throw new IllegalArgumentException(
            "transactionId must be 32 bytes, got " + transactionId.length);
      }
      if (index < 0) {
        throw new IllegalArgumentException("output index must be non-negative");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof InputRef ref
          && index == ref.index
          && Arrays.equals(transactionId, ref.transactionId);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(transactionId) + Long.hashCode(index);
    }
  }

  /** One native asset quantity in deterministic policy-id/name order. */
  public record Asset(byte[] policyId, byte[] assetName, java.math.BigInteger quantity) {
    public Asset {
      policyId = Objects.requireNonNull(policyId, "policyId").clone();
      assetName = Objects.requireNonNull(assetName, "assetName").clone();
      quantity = Objects.requireNonNull(quantity, "quantity");
      if (policyId.length != 28) {
        throw new IllegalArgumentException("policyId must be 28 bytes, got " + policyId.length);
      }
      if (assetName.length > 32) {
        throw new IllegalArgumentException("assetName exceeds 32 bytes");
      }
      if (quantity.signum() <= 0) {
        throw new IllegalArgumentException("output asset quantity must be positive");
      }
    }

    @Override
    public byte[] policyId() {
      return policyId.clone();
    }

    @Override
    public byte[] assetName() {
      return assetName.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Asset asset
          && Arrays.equals(policyId, asset.policyId)
          && Arrays.equals(assetName, asset.assetName)
          && quantity.equals(asset.quantity);
    }

    @Override
    public int hashCode() {
      int result = Arrays.hashCode(policyId);
      result = 31 * result + Arrays.hashCode(assetName);
      return 31 * result + quantity.hashCode();
    }
  }

  /** Datum option carried by an output. */
  public sealed interface Datum permits NoDatum, DatumHash, InlineDatum {}

  /** No datum. */
  public record NoDatum() implements Datum {}

  /** A 32-byte datum hash. */
  public record DatumHash(byte[] hash) implements Datum {
    public DatumHash {
      hash = Objects.requireNonNull(hash, "hash").clone();
      if (hash.length != 32) {
        throw new IllegalArgumentException("datum hash must be 32 bytes, got " + hash.length);
      }
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof DatumHash datumHash && Arrays.equals(hash, datumHash.hash);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(hash);
    }
  }

  /**
   * Inline Plutus-data CBOR, re-encoded with definite lengths and minimal integers. Map entries
   * keep their source order and any repeated key, as plutus-core's {@code Map [(Data, Data)]} does.
   * These are NOT necessarily the on-chain bytes, so a Blake2b-256 of them is not the datum hash.
   */
  public record InlineDatum(byte[] cbor) implements Datum {
    public InlineDatum {
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof InlineDatum datum && Arrays.equals(cbor, datum.cbor);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(cbor);
    }
  }

  /** Reference-script option carried by an output, including its exact 28-byte identity. */
  public sealed interface ReferenceScript permits NativeScript, PlutusScript {
    /** Blake2b-224 of the language tag followed by the exact source script bytes. */
    byte[] scriptHash();
  }

  /** A validated native script retaining its exact source CBOR bytes. */
  public record NativeScript(byte[] cbor) implements ReferenceScript {
    public NativeScript {
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }

    @Override
    public byte[] scriptHash() {
      return hashScript(0, cbor);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof NativeScript script && Arrays.equals(cbor, script.cbor);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(cbor);
    }
  }

  /** Plutus language carried by a reference script. */
  public enum PlutusLanguage {
    V1,
    V2,
    V3
  }

  /** A Plutus reference script retaining its exact opaque flat-program byte-string payload. */
  public record PlutusScript(PlutusLanguage language, byte[] bytes) implements ReferenceScript {
    public PlutusScript {
      Objects.requireNonNull(language, "language");
      bytes = Objects.requireNonNull(bytes, "bytes").clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    @Override
    public byte[] scriptHash() {
      return hashScript(language.ordinal() + 1, bytes);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof PlutusScript script
          && language == script.language
          && Arrays.equals(bytes, script.bytes);
    }

    @Override
    public int hashCode() {
      return 31 * language.hashCode() + Arrays.hashCode(bytes);
    }
  }

  private static byte[] hashScript(int languageTag, byte[] bytes) {
    byte[] tagged = new byte[bytes.length + 1];
    tagged[0] = (byte) languageTag;
    System.arraycopy(bytes, 0, tagged, 1, bytes.length);
    return Blake2b.hash224(tagged);
  }

  /** One fully copied, immutable snapshot output. */
  public record Output(
      InputRef reference,
      byte[] address,
      long lovelace,
      List<Asset> assets,
      Datum datum,
      Optional<ReferenceScript> referenceScript,
      byte[] canonicalTxOutCbor) {

    public Output {
      Objects.requireNonNull(reference, "reference");
      address = Objects.requireNonNull(address, "address").clone();
      if (lovelace < 0) {
        throw new IllegalArgumentException("lovelace must be non-negative");
      }
      assets = Objects.requireNonNull(assets, "assets").stream().sorted(ASSET_ORDER).toList();
      Objects.requireNonNull(datum, "datum");
      referenceScript = Objects.requireNonNull(referenceScript, "referenceScript");
      canonicalTxOutCbor = Objects.requireNonNull(canonicalTxOutCbor, "canonicalTxOutCbor").clone();
    }

    @Override
    public byte[] address() {
      return address.clone();
    }

    @Override
    public byte[] canonicalTxOutCbor() {
      return canonicalTxOutCbor.clone();
    }
  }

  /** Forward-only, creator-thread-confined output cursor. */
  public interface OutputCursor extends AutoCloseable {

    /** Definite map entry count, or empty for an indefinite map. */
    OptionalLong declaredCount();

    /** Number of successfully decoded outputs returned so far. */
    long consumed();

    /**
     * Whether another output is available. This also validates complete table EOF at exhaustion.
     */
    boolean hasNext() throws IOException;

    /**
     * Decode the next output.
     *
     * @throws NoSuchElementException after the table is exhausted
     * @throws SnapshotFormatException on malformed or out-of-bounds table data
     */
    Output next() throws IOException;

    @Override
    void close() throws IOException;
  }

  /**
   * The single stable exception for a present but malformed/unsupported snapshot.
   *
   * <p>{@link #ordinal()} is the zero-based output ordinal for per-entry failures and empty for
   * whole-file metadata, state, framing, or trailing-data failures.
   */
  public static final class SnapshotFormatException extends IOException {
    private final Path path;
    private final OptionalLong ordinal;

    private SnapshotFormatException(
        Path path, OptionalLong ordinal, String message, Throwable cause) {
      super(
          "snapshot format error at "
              + path
              + (ordinal.isPresent() ? " output[" + ordinal.getAsLong() + "]" : "")
              + ": "
              + message,
          cause);
      this.path = Objects.requireNonNull(path, "path");
      this.ordinal = Objects.requireNonNull(ordinal, "ordinal");
    }

    public Path path() {
      return path;
    }

    public OptionalLong ordinal() {
      return ordinal;
    }
  }

  private final class Cursor implements OutputCursor {
    private final LedgerSnapshotCodec.TableCursor decoded;
    private final Thread creator;
    private boolean cursorClosed;

    private Cursor(LedgerSnapshotCodec.TableCursor decoded, Thread creator) {
      this.decoded = decoded;
      this.creator = creator;
    }

    @Override
    public synchronized OptionalLong declaredCount() {
      requireUsable();
      return decoded.declaredCount();
    }

    @Override
    public synchronized long consumed() {
      requireUsable();
      return decoded.consumed();
    }

    @Override
    public synchronized boolean hasNext() throws IOException {
      requireUsable();
      try {
        return decoded.hasNext();
      } catch (LedgerSnapshotCodec.DecodeException e) {
        closeAfterFailure();
        throw tableFormat(e);
      } catch (RuntimeException e) {
        closeAfterFailure();
        throw format(
            tablePath,
            "invalid snapshot table: " + safeMessage(e),
            e,
            OptionalLong.of(decoded.consumed()));
      }
    }

    @Override
    public synchronized Output next() throws IOException {
      requireUsable();
      try {
        return decoded.next();
      } catch (NoSuchElementException e) {
        throw e;
      } catch (LedgerSnapshotCodec.DecodeException e) {
        closeAfterFailure();
        throw tableFormat(e);
      } catch (RuntimeException e) {
        closeAfterFailure();
        throw format(
            tablePath,
            "invalid snapshot output: " + safeMessage(e),
            e,
            OptionalLong.of(decoded.consumed()));
      }
    }

    @Override
    public synchronized void close() throws IOException {
      requireCreator();
      forceClose();
    }

    private void closeAfterFailure() throws IOException {
      try {
        forceClose();
      } catch (IOException closeFailure) {
        // The format error remains the primary failure. Its resource is already marked closed and
        // the arena close is still attempted by TableCursor.
      }
    }

    private synchronized void forceClose() throws IOException {
      if (cursorClosed) {
        return;
      }
      cursorClosed = true;
      try {
        decoded.close();
      } finally {
        released(this);
      }
    }

    private void requireUsable() {
      requireCreator();
      if (cursorClosed) {
        throw new IllegalStateException("snapshot output cursor is closed");
      }
    }

    private void requireCreator() {
      if (Thread.currentThread() != creator) {
        throw new IllegalStateException("snapshot output cursor is confined to its creator thread");
      }
    }
  }
}
