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
import com.zw3rk.bean.ledger.conway.PlutusLanguageTag;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.zip.CRC32;

/** Package-private state, table-framing, MemPack, and canonical semantic decoder. */
final class LedgerSnapshotCodec {

  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);
  private static final Comparator<byte[]> CANONICAL_BYTES =
      Comparator.<byte[]>comparingInt(bytes -> bytes.length).thenComparing(Arrays::compareUnsigned);
  private static final Comparator<LedgerSnapshotReader.Asset> PUBLIC_ASSET_ORDER =
      (left, right) -> {
        int policy = Arrays.compareUnsigned(left.policyId(), right.policyId());
        return policy != 0 ? policy : Arrays.compareUnsigned(left.assetName(), right.assetName());
      };
  private static final Comparator<LedgerSnapshotReader.Asset> CBOR_ASSET_ORDER =
      (left, right) -> {
        int policy = CANONICAL_BYTES.compare(left.policyId(), right.policyId());
        return policy != 0 ? policy : CANONICAL_BYTES.compare(left.assetName(), right.assetName());
      };

  private LedgerSnapshotCodec() {}

  record Metadata(String backend, long checksum, int tablesCodecVersion) {}

  static final class DecodeException extends RuntimeException {
    private final OptionalLong ordinal;

    DecodeException(String message) {
      this(message, null, OptionalLong.empty());
    }

    DecodeException(String message, Throwable cause) {
      this(message, cause, OptionalLong.empty());
    }

    DecodeException(String message, Throwable cause, OptionalLong ordinal) {
      super(message, cause);
      this.ordinal = ordinal;
    }

    OptionalLong ordinal() {
      return ordinal;
    }

    DecodeException atOrdinal(long value) {
      return ordinal.isPresent()
          ? this
          : new DecodeException(getMessage(), getCause(), OptionalLong.of(value));
    }
  }

  static long crc32(byte[] state) {
    CRC32 crc = new CRC32();
    crc.update(state);
    return crc.getValue();
  }

  /**
   * ouroboros-consensus {@code crcOfConcat} ({@code Util/CRC.hs}): the CRC-32 of the two CRCs
   * rendered as ASCII decimal ({@code word32Dec}) and concatenated. A {@code utxohd-mem} snapshot's
   * metadata checksum is {@code crcOfConcat(crc(state), crc(tables))} ({@code V2/InMemory.hs}).
   */
  static long crcOfConcat(long first, long second) {
    return crc32(
        (Long.toString(first) + Long.toString(second)).getBytes(StandardCharsets.US_ASCII));
  }

  static Metadata decodeMetadata(byte[] bytes) {
    try {
      Object decoded = new JsonParser(strictUtf8(bytes)).parse();
      if (!(decoded instanceof Map<?, ?> values)) {
        throw new DecodeException("metadata must be a JSON object");
      }
      String backend = requiredString(values, "backend");
      long checksum = requiredUnsignedLong(values, "checksum", 0xFFFF_FFFFL);
      long codec = requiredUnsignedLong(values, "tablesCodecVersion", Integer.MAX_VALUE);
      return new Metadata(backend, checksum, (int) codec);
    } catch (DecodeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DecodeException("malformed metadata JSON: " + safeMessage(e), e);
    }
  }

  static LedgerSnapshotReader.Header decodeHeader(byte[] state) {
    try {
      CborReader complete = reader(state);
      complete.readRawItem();
      requireConsumed(complete, "snapshot state");
      byte[] rawPparams = rawProtocolParameters(state);
      LedgerSnapshotReader.Frontier frontier = frontier(state);
      return new LedgerSnapshotReader.Header(frontier, rawPparams);
    } catch (DecodeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DecodeException("malformed snapshot state: " + safeMessage(e), e);
    }
  }

  private static byte[] rawProtocolParameters(byte[] state) {
    CborReader reader = reader(state);
    long snapshotVersion = enterSnapshotBody(reader);

    long arms = requireNonEmptyArray(reader, "ledger-state telescope");
    for (long i = 0; i < arms - 1; i++) {
      reader.skipValue();
    }
    requireArray(reader, 2, "current-era telescope arm");
    reader.skipValue(); // bound
    if (snapshotVersion < 3) {
      requireArray(reader, 2, "versioned Shelley ledger state");
      requireUInt(reader, 2, "Shelley ledger-state codec version");
    }
    requireArrayAtLeast(reader, 2, "Shelley ledger state");
    reader.skipValue(); // tip
    requireArrayAtLeast(reader, snapshotVersion >= 3 ? 5 : 4, "new epoch state");
    skip(reader, snapshotVersion >= 3 ? 4 : 3); // NES -> EpochState (v3 NES[0] is the slot)
    requireArrayAtLeast(reader, 2, "epoch state");
    reader.skipValue();
    requireArrayAtLeast(reader, 2, "ledger state");
    reader.skipValue();
    requireArrayAtLeast(reader, 4, "UTxO state");
    skip(reader, 3);
    requireArrayAtLeast(reader, 4, "Conway governance state");
    skip(reader, 3);
    return reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  private static LedgerSnapshotReader.Frontier frontier(byte[] state) {
    CborReader reader = reader(state);
    enterSnapshotBody(reader);
    reader.skipValue(); // ledger state
    requireArrayAtLeast(reader, 1, "header state");
    long withOrigin = reader.readArrayHeader();
    if (withOrigin == 0) {
      return new LedgerSnapshotReader.Origin();
    }
    if (withOrigin != 1) {
      throw new DecodeException(
          "snapshot frontier must be [] or a singleton annotated tip, got " + withOrigin);
    }
    requireArray(reader, 2, "annotated era tip");
    requireUInt(reader, 6, "Conway era index");
    requireArray(reader, 3, "annotated tip");
    long slot = nonNegative(reader.readUInt(), "frontier slot");
    byte[] hash = CborSegments.bytes(reader.readByteString());
    if (hash.length != 32) {
      throw new DecodeException("frontier hash must be 32 bytes, got " + hash.length);
    }
    long blockNo = nonNegative(reader.readUInt(), "frontier block number");
    return new LedgerSnapshotReader.At(slot, hash, blockNo);
  }

  private static long enterSnapshotBody(CborReader reader) {
    requireArray(reader, 2, "snapshot state");
    long snapshotVersion = reader.readUInt();
    if (snapshotVersion < 1 || snapshotVersion > 3) {
      throw new DecodeException("snapshot codec version expected 1..3, got " + snapshotVersion);
    }
    if (snapshotVersion < 3) {
      requireArray(reader, 2, "snapshot body");
    } else {
      // v3 payload is [ledgerState, headerState, third]; tolerate a 2-element payload too.
      requireArrayAtLeast(reader, 2, "snapshot body");
    }
    return snapshotVersion;
  }

  /**
   * Whether {@code state} is snapshot encoding v3 (cardano-node 12.0.0), whose tables carry the
   * sequential {@code packMultiAssetM} CompactValue rep (see {@code MaryCompactValue}). Parses
   * only the version prefix, through the same validation as {@link #decodeHeader}.
   */
  static boolean isEncodingV3(byte[] state) {
    CborReader reader = reader(state);
    return enterSnapshotBody(reader) >= 3;
  }

  static TableCursor openTable(Path path, int networkId, LedgerSnapshotReader.Limits limits)
      throws IOException {
    return openTable(path, networkId, limits, false);
  }

  static TableCursor openTable(
      Path path, int networkId, LedgerSnapshotReader.Limits limits, boolean compactValueV3)
      throws IOException {
    // The facade confines public cursor operations to their creator thread. A shared arena still
    // lets LedgerSnapshotReader.close() perform emergency cleanup from another thread.
    Arena arena = Arena.ofShared();
    FileChannel channel = null;
    try {
      channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
      long size = channel.size();
      if (size <= 0) {
        throw new DecodeException("table is empty");
      }
      if (size > limits.maxTableBytes()) {
        throw new DecodeException("table exceeds maxTableBytes=" + limits.maxTableBytes());
      }
      MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, size, arena);
      return new TableCursor(channel, arena, segment, networkId, limits, compactValueV3);
    } catch (IOException | RuntimeException failure) {
      IOException closeFailure = null;
      if (channel != null) {
        try {
          channel.close();
        } catch (IOException e) {
          closeFailure = e;
        }
      }
      arena.close();
      if (failure instanceof IOException io) {
        if (closeFailure != null) {
          io.addSuppressed(closeFailure);
        }
        throw io;
      }
      if (closeFailure != null) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  static final class TableCursor implements AutoCloseable {
    private final FileChannel channel;
    private final Arena arena;
    private final MemorySegment segment;
    private final CborReader reader;
    private final int networkId;
    private final LedgerSnapshotReader.Limits limits;
    private final boolean compactValueV3;
    private final OptionalLong declaredCount;

    private long consumed;
    private boolean exhausted;
    private boolean closed;

    TableCursor(
        FileChannel channel,
        Arena arena,
        MemorySegment segment,
        int networkId,
        LedgerSnapshotReader.Limits limits,
        boolean compactValueV3) {
      this.compactValueV3 = compactValueV3;
      this.channel = channel;
      this.arena = arena;
      this.segment = segment;
      this.reader = new CborReader(segment);
      this.networkId = networkId;
      this.limits = limits;
      try {
        long outer = reader.readArrayHeader();
        if (outer != 1) {
          throw new DecodeException("table outer array must contain exactly one map, got " + outer);
        }
        long entries = reader.readMapHeader();
        declaredCount = entries < 0 ? OptionalLong.empty() : OptionalLong.of(entries);
        if (entries >= 0 && entries > limits.maxOutputs()) {
          throw new DecodeException(
              "declared output count " + entries + " exceeds maxOutputs=" + limits.maxOutputs());
        }
      } catch (DecodeException e) {
        throw e;
      } catch (RuntimeException e) {
        throw new DecodeException("malformed table framing: " + safeMessage(e), e);
      }
    }

    OptionalLong declaredCount() {
      requireOpen();
      return declaredCount;
    }

    long consumed() {
      return consumed;
    }

    boolean hasNext() {
      requireOpen();
      if (exhausted) {
        return false;
      }
      try {
        if (declaredCount.isPresent()) {
          if (consumed < declaredCount.getAsLong()) {
            return true;
          }
          finish();
          return false;
        }
        if (reader.tryReadBreak()) {
          finish();
          return false;
        }
        if (consumed >= limits.maxOutputs()) {
          throw new DecodeException("indefinite table exceeds maxOutputs=" + limits.maxOutputs())
              .atOrdinal(consumed);
        }
        return true;
      } catch (DecodeException e) {
        throw e;
      } catch (RuntimeException e) {
        throw new DecodeException("malformed table terminator: " + safeMessage(e), e);
      }
    }

    LedgerSnapshotReader.Output next() {
      requireOpen();
      if (!hasNext()) {
        throw new NoSuchElementException("snapshot output cursor is exhausted");
      }
      long ordinal = consumed;
      try {
        MemorySegment key = readDefiniteByteString("transaction input");
        long keyLength = key.byteSize();
        // ouroboros-consensus BigEndianTxIn: the 32-byte tx id, then the Word16 TxIx byte-swapped
        // to big-endian — always 34 bytes, so TxIx 1 is txid||00||01. The table codec unpacks it
        // with unpackMonadFail, which fails on a short key and on leftover bytes (L-SNAP).
        if (keyLength != 34) {
          throw new DecodeException("MemPack TxIn must be 34 bytes, got " + keyLength);
        }
        byte[] transactionId = key.asSlice(0, 32).toArray(ValueLayout.JAVA_BYTE);
        long index =
            ((key.get(ValueLayout.JAVA_BYTE, 32) & 0xFFL) << 8)
                | (key.get(ValueLayout.JAVA_BYTE, 33) & 0xFFL);

        MemorySegment packed = readDefiniteByteString("MemPack TxOut");
        if (packed.byteSize() > limits.maxMemPackTxOutBytes()) {
          throw new DecodeException(
              "MemPack TxOut is "
                  + packed.byteSize()
                  + " bytes, exceeding maxMemPackTxOutBytes="
                  + limits.maxMemPackTxOutBytes());
        }
        LedgerSnapshotReader.InputRef reference =
            new LedgerSnapshotReader.InputRef(transactionId, index);
        LedgerSnapshotReader.Output output =
            decodeOutput(packed, reference, networkId, limits, compactValueV3);
        long nextConsumed = consumed + 1;
        if (declaredCount.isPresent()) {
          if (nextConsumed == declaredCount.getAsLong()) {
            finish();
          }
        } else if (reader.tryReadBreak()) {
          finish();
        }
        consumed = nextConsumed;
        return output;
      } catch (DecodeException e) {
        throw e.atOrdinal(ordinal);
      } catch (RuntimeException e) {
        throw new DecodeException(
            "malformed output: " + safeMessage(e), e, OptionalLong.of(ordinal));
      }
    }

    private MemorySegment readDefiniteByteString(String label) {
      if (!reader.hasRemaining()) {
        throw new DecodeException("truncated table while reading " + label);
      }
      int initial = segment.get(ValueLayout.JAVA_BYTE, reader.position()) & 0xFF;
      if ((initial >>> 5) != 2) {
        throw new DecodeException(label + " must be a CBOR byte string");
      }
      if ((initial & 0x1F) == 31) {
        throw new DecodeException(label + " must use a definite-length byte string");
      }
      return reader.readByteString();
    }

    private void finish() {
      if (reader.hasRemaining()) {
        throw new DecodeException("table has trailing bytes after its single map");
      }
      exhausted = true;
    }

    private void requireOpen() {
      if (closed) {
        throw new IllegalStateException("decoded table cursor is closed");
      }
    }

    @Override
    public void close() throws IOException {
      if (closed) {
        return;
      }
      closed = true;
      IOException failure = null;
      try {
        channel.close();
      } catch (IOException e) {
        failure = e;
      } finally {
        arena.close();
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** Package-private direct seam used by adversarial decoder tests. */
  static LedgerSnapshotReader.Output decodeOutput(
      byte[] packed, int networkId, LedgerSnapshotReader.Limits limits) {
    return decodeOutput(packed, networkId, limits, false);
  }

  /**
   * As {@link #decodeOutput(byte[], int, LedgerSnapshotReader.Limits)}, selecting the rep layout.
   */
  static LedgerSnapshotReader.Output decodeOutput(
      byte[] packed, int networkId, LedgerSnapshotReader.Limits limits, boolean compactValueV3) {
    return decodeOutput(
        MemorySegment.ofArray(packed),
        new LedgerSnapshotReader.InputRef(new byte[32], 0),
        networkId,
        limits,
        compactValueV3);
  }

  private static LedgerSnapshotReader.Output decodeOutput(
      MemorySegment packed,
      LedgerSnapshotReader.InputRef reference,
      int networkId,
      LedgerSnapshotReader.Limits limits,
      boolean compactValueV3) {
    if (packed.byteSize() > limits.maxMemPackTxOutBytes()) {
      throw new DecodeException(
          "MemPack TxOut exceeds maxMemPackTxOutBytes=" + limits.maxMemPackTxOutBytes());
    }
    try {
      PackReader reader = new PackReader(packed);
      int tag = reader.u8("TxOut constructor");
      if (tag < 0 || tag > 5) {
        throw new DecodeException("unknown MemPack TxOut tag " + tag);
      }

      byte[] address;
      DecodedValue value;
      if (tag == 0 || tag == 1 || tag == 4 || tag == 5) {
        long addressLength = reader.varLen("address length");
        address = reader.bytes(addressLength, "address");
        if (address.length == 0) {
          throw new DecodeException("snapshot output address is empty");
        }
        value = decodeValue(reader, limits, compactValueV3);
      } else {
        address = reconstructBaseAddress(reader, networkId);
        int compactCoinTag = reader.u8("CompactForm Coin tag");
        if (compactCoinTag != 0) {
          throw new DecodeException("unknown CompactForm Coin tag " + compactCoinTag);
        }
        value = new DecodedValue(reader.varLen("lovelace"), List.of());
      }

      LedgerSnapshotReader.Datum datum = new LedgerSnapshotReader.NoDatum();
      LedgerSnapshotReader.ReferenceScript referenceScript = null;
      switch (tag) {
        case 1 -> datum = new LedgerSnapshotReader.DatumHash(reader.bytes(32, "datum hash"));
        // Tag 3 is DataHash32 (four host-endian Word64), not the raw SafeHash tag 1 stores.
        // Same bytes as MemPackTxOut.decodeDataHash32. Tag 5's DatumHash stays raw (decodeDatum).
        case 3 -> datum = new LedgerSnapshotReader.DatumHash(decodeDataHash32(reader));
        case 4 -> datum = inlineDatum(reader, limits);
        case 5 -> {
          datum = decodeDatum(reader, limits);
          referenceScript = decodeReferenceScript(reader, limits, SNAPSHOT_ERA);
        }
        default -> {
          // Tags 0 and 2 have no appendix.
        }
      }
      reader.requireConsumed();

      List<LedgerSnapshotReader.Asset> assets =
          value.assets().stream().sorted(PUBLIC_ASSET_ORDER).toList();
      byte[] canonical =
          canonicalTxOut(address, value.lovelace(), assets, datum, referenceScript, limits);
      return new LedgerSnapshotReader.Output(
          reference,
          address,
          value.lovelace(),
          assets,
          datum,
          Optional.ofNullable(referenceScript),
          canonical);
    } catch (DecodeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DecodeException("malformed MemPack TxOut: " + safeMessage(e), e);
    }
  }

  private static DecodedValue decodeValue(
      PackReader reader, LedgerSnapshotReader.Limits limits, boolean compactValueV3) {
    int valueTag = reader.u8("CompactValue tag");
    long lovelace = reader.varLen("lovelace");
    if (valueTag == 0) {
      return new DecodedValue(lovelace, List.of());
    }
    if (valueTag != 1) {
      throw new DecodeException("unknown CompactValue tag " + valueTag);
    }
    if (compactValueV3) {
      // No asset-count field: the rep is a length-prefixed MemPack ByteArray holding the
      // sequential packMultiAssetM form (MaryCompactValue.decodeRepV3).
      long repLengthValue = reader.varLen("CompactValue rep length");
      int repLength = checkedInt(repLengthValue, "CompactValue rep length");
      MemorySegment rep = reader.segment(repLength, "CompactValue rep");
      return new DecodedValue(lovelace, decodeAssetsV3(rep, limits));
    }
    long countValue = reader.varLen("asset count");
    if (countValue > limits.maxAssetsPerOutput()) {
      throw new DecodeException(
          "asset count "
              + countValue
              + " exceeds maxAssetsPerOutput="
              + limits.maxAssetsPerOutput());
    }
    int count = checkedInt(countValue, "asset count");
    long repLengthValue = reader.varLen("CompactValue rep length");
    int repLength = checkedInt(repLengthValue, "CompactValue rep length");
    MemorySegment rep = reader.segment(repLength, "CompactValue rep");
    return new DecodedValue(lovelace, decodeAssets(rep, count));
  }

  private static List<LedgerSnapshotReader.Asset> decodeAssets(MemorySegment rep, int count) {
    if (count == 0) {
      if (rep.byteSize() != 0) {
        throw new DecodeException("zero-asset CompactValue has a non-empty rep");
      }
      return List.of();
    }
    long headerBytes;
    try {
      headerBytes = Math.multiplyExact(12L, count);
    } catch (ArithmeticException e) {
      throw new DecodeException("asset rep header overflows", e);
    }
    if (headerBytes > rep.byteSize()) {
      throw new DecodeException("asset rep is shorter than its quantity/offset regions");
    }

    int repEnd = Math.toIntExact(rep.byteSize());
    int[] nameBoundaries = new int[count + 1];
    nameBoundaries[0] = repEnd;
    for (int i = 0; i < count; i++) {
      int nameOffset = u16Native(rep, 10L * count + 2L * i);
      if (nameOffset < headerBytes || nameOffset > rep.byteSize()) {
        throw new DecodeException("asset-name offset outside CompactValue rep");
      }
      nameBoundaries[i + 1] = nameOffset;
    }
    Arrays.sort(nameBoundaries);

    Map<AssetKey, BigInteger> unique = HashMap.newHashMap(count);
    for (int i = 0; i < count; i++) {
      BigInteger quantity = unsigned64(longNative(rep, 8L * i));
      if (quantity.signum() == 0) {
        throw new DecodeException("output asset quantity must be positive");
      }
      int policyOffset = u16Native(rep, 8L * count + 2L * i);
      int nameOffset = u16Native(rep, 10L * count + 2L * i);
      if (policyOffset < headerBytes || policyOffset > rep.byteSize() - 28) {
        throw new DecodeException("policy-id offset outside CompactValue rep");
      }
      int next = nextHigher(nameBoundaries, nameOffset, repEnd);
      int nameLength = next - nameOffset;
      if (nameLength < 0 || nameLength > 32) {
        throw new DecodeException("asset name length is outside 0..32");
      }
      byte[] policy = slice(rep, policyOffset, 28);
      byte[] name = slice(rep, nameOffset, nameLength);
      AssetKey key = new AssetKey(policy, name);
      if (unique.putIfAbsent(key, quantity) != null) {
        throw new DecodeException("duplicate asset identifier in CompactValue rep");
      }
    }
    return unique.entrySet().stream()
        .map(
            entry ->
                new LedgerSnapshotReader.Asset(
                    entry.getKey().policy(), entry.getKey().name(), entry.getValue()))
        .sorted(PUBLIC_ASSET_ORDER)
        .toList();
  }

  /**
   * The v3 sequential rep (cardano-node 12.0.0, upstream {@code packMultiAssetM}): VarLen policy
   * count, then per policy a 28-byte policy id and a VarLen asset count, then per asset a header
   * byte (name length top 6 bits, quantity width code bottom 2 bits), the little-endian quantity
   * in 1/2/4/8 bytes, and the name bytes; policies and names strictly descending, rep consumed
   * exactly. Same strictness as {@link #decodeAssets}: positive quantities, names of at most 32
   * bytes, no repeated asset, and {@code maxAssetsPerOutput} bounds the total. Mirrors {@code
   * MaryCompactValue.decodeRepV3}.
   */
  private static List<LedgerSnapshotReader.Asset> decodeAssetsV3(
      MemorySegment rep, LedgerSnapshotReader.Limits limits) {
    long repEnd = rep.byteSize();
    long[] cur = {0};
    long policyCount = readRepCountV3(rep, cur, repEnd, "CompactValue v3 policy count");
    Map<AssetKey, BigInteger> unique = new HashMap<>();
    byte[] prevPolicy = null;
    for (long p = 0; p < policyCount; p++) {
      requireRepRemainingV3(cur, repEnd, 28, "CompactValue v3 policy id");
      byte[] policy = slice(rep, cur[0], 28);
      if (prevPolicy != null && Arrays.compareUnsigned(prevPolicy, policy) <= 0) {
        throw new DecodeException("CompactValue v3 policy ids are not strictly descending");
      }
      prevPolicy = policy;
      cur[0] += 28;
      long assetCount = readRepCountV3(rep, cur, repEnd, "CompactValue v3 asset count");
      if (assetCount > limits.maxAssetsPerOutput() - unique.size()) {
        throw new DecodeException(
            "asset count exceeds maxAssetsPerOutput=" + limits.maxAssetsPerOutput());
      }
      byte[] prevName = null;
      for (long a = 0; a < assetCount; a++) {
        requireRepRemainingV3(cur, repEnd, 1, "CompactValue v3 asset header");
        int header = rep.get(ValueLayout.JAVA_BYTE, cur[0]++) & 0xFF;
        int nameLength = header >>> 2;
        if (nameLength > 32) {
          throw new DecodeException("CompactValue v3 asset name length is outside 0..32");
        }
        int quantityBytes = 1 << (header & 0x03);
        requireRepRemainingV3(
            cur, repEnd, quantityBytes + nameLength, "CompactValue v3 asset quantity/name");
        BigInteger quantity = BigInteger.ZERO;
        for (int i = quantityBytes - 1; i >= 0; i--) {
          quantity =
              quantity
                  .shiftLeft(8)
                  .add(
                      BigInteger.valueOf(
                          rep.get(ValueLayout.JAVA_BYTE, cur[0] + i) & 0xFFL));
        }
        if (quantity.signum() == 0) {
          throw new DecodeException("output asset quantity must be positive");
        }
        cur[0] += quantityBytes;
        byte[] name = slice(rep, cur[0], nameLength);
        if (prevName != null && Arrays.compareUnsigned(prevName, name) <= 0) {
          throw new DecodeException("CompactValue v3 asset names are not strictly descending");
        }
        prevName = name;
        cur[0] += nameLength;
        AssetKey key = new AssetKey(policy, name);
        if (unique.putIfAbsent(key, quantity) != null) {
          throw new DecodeException("duplicate asset identifier in CompactValue v3 rep");
        }
      }
    }
    if (cur[0] != repEnd) {
      throw new DecodeException(
          "CompactValue v3 rep has " + (repEnd - cur[0]) + " trailing bytes");
    }
    return unique.entrySet().stream()
        .map(
            entry ->
                new LedgerSnapshotReader.Asset(
                    entry.getKey().policy(), entry.getKey().name(), entry.getValue()))
        .sorted(PUBLIC_ASSET_ORDER)
        .toList();
  }

  /** A VarLen count inside a v3 rep, bounded by the rep (every counted item needs more bytes). */
  private static long readRepCountV3(
      MemorySegment rep, long[] cur, long repEnd, String label) {
    long value = 0;
    int first = -1;
    for (int n = 1; ; n++) {
      if (n > 10) {
        throw new DecodeException(label + " VarLen exceeds 10 bytes");
      }
      if (cur[0] >= repEnd) {
        throw new DecodeException(label + " VarLen runs past the end of its rep");
      }
      int b = rep.get(ValueLayout.JAVA_BYTE, cur[0]++) & 0xFF;
      if (first < 0) {
        first = b;
      }
      value = (value << 7) | (b & 0x7F);
      if ((b & 0x80) == 0) {
        if (n == 10 && ((first & 0x7F) >>> 1) != 0) {
          throw new DecodeException(label + " VarLen has more than 64 bits");
        }
        break;
      }
    }
    if (value < 0 || Long.compareUnsigned(value, repEnd) > 0) {
      throw new DecodeException(
          label + " " + Long.toUnsignedString(value) + " cannot fit its rep");
    }
    return value;
  }

  private static void requireRepRemainingV3(long[] cur, long repEnd, long needed, String label) {
    if (needed > repEnd - cur[0]) {
      throw new DecodeException(
          label
              + " needs "
              + needed
              + " bytes but only "
              + (repEnd - cur[0])
              + " remain in its rep");
    }
  }

  /**
   * The next strictly-greater name-boundary offset after {@code nameOffset}, or {@code repEnd} when
   * none is greater.
   */
  private static int nextHigher(int[] nameBoundaries, int nameOffset, int repEnd) {
    int i = Arrays.binarySearch(nameBoundaries, nameOffset);
    if (i < 0) {
      i = -(i + 1);
    } else {
      while (i < nameBoundaries.length && nameBoundaries[i] <= nameOffset) {
        i++;
      }
    }
    return i < nameBoundaries.length ? nameBoundaries[i] : repEnd;
  }

  private static byte[] reconstructBaseAddress(PackReader reader, int networkId) {
    int stakeTag = reader.u8("staking credential tag");
    if (stakeTag != 0 && stakeTag != 1) {
      throw new DecodeException("unknown staking credential tag " + stakeTag);
    }
    byte[] stakeHash = reader.bytes(28, "staking credential hash");
    MemorySegment packedPayment = reader.segment(32, "Addr28Extra");
    long w0 = longNative(packedPayment, 0);
    long w1 = longNative(packedPayment, 8);
    long w2 = longNative(packedPayment, 16);
    long w3 = longNative(packedPayment, 24);
    byte[] paymentHash = new byte[28];
    putLongBigEndian(paymentHash, 0, w0);
    putLongBigEndian(paymentHash, 8, w1);
    putLongBigEndian(paymentHash, 16, w2);
    putIntBigEndian(paymentHash, 24, (int) (w3 >>> 32));

    boolean stakeScript = stakeTag == 0;
    boolean paymentScript = (w3 & 1L) == 0;
    // ZD140: bit 1 of the last word is the network (Mainnet set), cardano-ledger 9df9f98c
    // Alonzo/TxOut.hs:132 decodeAddress28; the caller's networkId is not stamped over it.
    int packedNetwork = (int) ((w3 >>> 1) & 1L);
    byte[] address = new byte[57];
    address[0] =
        (byte) ((stakeScript ? 0x20 : 0) | (paymentScript ? 0x10 : 0) | packedNetwork);
    System.arraycopy(paymentHash, 0, address, 1, paymentHash.length);
    System.arraycopy(stakeHash, 0, address, 29, stakeHash.length);
    return address;
  }

  /**
   * Tag-3 {@code DataHash32}. See {@code MemPackTxOut} and cardano-ledger {@code a8202cd7f3} {@code
   * Alonzo/TxOut.hs} {@code encodeDataHash32}: four host-endian words, each written back
   * big-endian.
   */
  private static byte[] decodeDataHash32(PackReader reader) {
    MemorySegment packed = reader.segment(32, "DataHash32");
    byte[] hash = new byte[32];
    for (int word = 0; word < 4; word++) {
      putLongBigEndian(hash, word * 8, longNative(packed, 8L * word));
    }
    return hash;
  }

  private static LedgerSnapshotReader.Datum decodeDatum(
      PackReader reader, LedgerSnapshotReader.Limits limits) {
    int tag = reader.u8("Datum tag");
    return switch (tag) {
      case 0 -> new LedgerSnapshotReader.NoDatum();
      case 1 -> new LedgerSnapshotReader.DatumHash(reader.bytes(32, "datum hash"));
      case 2 -> inlineDatum(reader, limits);
      default -> throw new DecodeException("unknown MemPack Datum tag " + tag);
    };
  }

  private static LedgerSnapshotReader.InlineDatum inlineDatum(
      PackReader reader, LedgerSnapshotReader.Limits limits) {
    byte[] source = reader.binaryData(limits.maxDatumBytes(), "inline datum");
    // Validate the structure (validateSemanticItem refuses what is not one well-formed data item),
    // but expose the SOURCE bytes: upstream keeps an inline datum verbatim (cardano-ledger
    // BinaryData) and its hash is Blake2b-256 of exactly those bytes, so any re-encoding would
    // change the hash.
    validateSemanticItem(source, "inline datum");
    return new LedgerSnapshotReader.InlineDatum(source);
  }

  /**
   * The era of the snapshots this facade reads: {@code SnapshotLoader} refuses any non-Conway
   * AnnTip, so a reference script's Plutus Language tag is bounded as Conway's (0..2).
   */
  private static final PlutusLanguageTag.SnapshotEra SNAPSHOT_ERA =
      PlutusLanguageTag.SnapshotEra.CONWAY;

  private static LedgerSnapshotReader.ReferenceScript decodeReferenceScript(
      PackReader reader, LedgerSnapshotReader.Limits limits, PlutusLanguageTag.SnapshotEra era) {
    int tag = reader.u8("AlonzoScript tag");
    return switch (tag) {
      case 0 -> {
        byte[] source =
            reader.binaryData(limits.maxReferenceScriptBytes(), "native reference script");
        if (source.length == 0 || ((source[0] & 0xFF) >>> 5) != 4) {
          throw new DecodeException("native reference script must be a CBOR array");
        }
        byte[] canonical = canonicalItem(source, "native reference script");
        if (canonical.length > limits.maxReferenceScriptBytes()) {
          throw new DecodeException(
              "canonical native script exceeds maxReferenceScriptBytes="
                  + limits.maxReferenceScriptBytes());
        }
        yield new LedgerSnapshotReader.NativeScript(source);
      }
      case 1 -> {
        LedgerSnapshotReader.PlutusLanguage language =
            switch (languageTag(reader, era)) {
              case 0 -> LedgerSnapshotReader.PlutusLanguage.V1;
              case 1 -> LedgerSnapshotReader.PlutusLanguage.V2;
              case 2 -> LedgerSnapshotReader.PlutusLanguage.V3;
              default -> LedgerSnapshotReader.PlutusLanguage.V4;
            };
        byte[] body =
            reader.binaryData(limits.maxReferenceScriptBytes(), "Plutus reference script");
        yield new LedgerSnapshotReader.PlutusScript(language, body);
      }
      default -> throw new DecodeException("unknown MemPack AlonzoScript tag " + tag);
    };
  }

  /** The Plutus Language tag, bounded by the era's reference unpacker (ZD127). */
  private static int languageTag(PackReader reader, PlutusLanguageTag.SnapshotEra era) {
    int tag = reader.u8("Plutus language");
    try {
      return PlutusLanguageTag.require(era, tag);
    } catch (IllegalStateException e) {
      throw new DecodeException("unknown Plutus language " + tag + " for " + era);
    }
  }

  private static byte[] canonicalTxOut(
      byte[] address,
      long lovelace,
      List<LedgerSnapshotReader.Asset> assets,
      LedgerSnapshotReader.Datum datum,
      LedgerSnapshotReader.ReferenceScript referenceScript,
      LedgerSnapshotReader.Limits limits) {
    byte[] value = canonicalValue(lovelace, assets);
    if (value.length > limits.maxValueCborBytes()) {
      throw new DecodeException(
          "canonical output value is "
              + value.length
              + " bytes, exceeding maxValueCborBytes="
              + limits.maxValueCborBytes());
    }

    int fields =
        2
            + (datum instanceof LedgerSnapshotReader.NoDatum ? 0 : 1)
            + (referenceScript == null ? 0 : 1);
    CborWriter writer = new CborWriter();
    writer.writeMapHeader(fields);
    writer.writeUInt(0).writeBytes(address);
    writer.writeUInt(1).writeEncoded(value);
    if (!(datum instanceof LedgerSnapshotReader.NoDatum)) {
      writer.writeUInt(2).writeArrayHeader(2);
      switch (datum) {
        case LedgerSnapshotReader.DatumHash hash -> writer.writeUInt(0).writeBytes(hash.hash());
        case LedgerSnapshotReader.InlineDatum inline ->
            writer.writeUInt(1).writeTag(24).writeBytes(inline.cbor());
        case LedgerSnapshotReader.NoDatum ignored ->
            throw new DecodeException("internal no-datum encoding error");
      }
    }
    if (referenceScript != null) {
      CborWriter inner = new CborWriter().writeArrayHeader(2);
      switch (referenceScript) {
        case LedgerSnapshotReader.NativeScript nativeScript ->
            inner.writeUInt(0).writeEncoded(nativeScript.cbor());
        case LedgerSnapshotReader.PlutusScript plutus ->
            inner.writeUInt(plutus.language().ordinal() + 1L).writeBytes(plutus.bytes());
      }
      writer.writeUInt(3).writeTag(24).writeBytes(inner.toByteArray());
    }
    return writer.toByteArray();
  }

  private static byte[] canonicalValue(long lovelace, List<LedgerSnapshotReader.Asset> assets) {
    CborWriter writer = new CborWriter();
    if (assets.isEmpty()) {
      return writer.writeUInt(lovelace).toByteArray();
    }
    List<LedgerSnapshotReader.Asset> ordered = assets.stream().sorted(CBOR_ASSET_ORDER).toList();
    int policies = 0;
    byte[] prior = null;
    for (LedgerSnapshotReader.Asset asset : ordered) {
      byte[] policy = asset.policyId();
      if (prior == null || !Arrays.equals(prior, policy)) {
        policies++;
        prior = policy;
      }
    }
    writer.writeArrayHeader(2).writeUInt(lovelace).writeMapHeader(policies);
    for (int i = 0; i < ordered.size(); ) {
      byte[] policy = ordered.get(i).policyId();
      int end = i + 1;
      while (end < ordered.size() && Arrays.equals(policy, ordered.get(end).policyId())) {
        end++;
      }
      writer.writeBytes(policy).writeMapHeader(end - i);
      for (int j = i; j < end; j++) {
        LedgerSnapshotReader.Asset asset = ordered.get(j);
        writer.writeBytes(asset.assetName()).writeInteger(asset.quantity());
      }
      i = end;
    }
    return writer.toByteArray();
  }

  /**
   * Decode one complete CBOR value to semantics and encode those semantics canonically: definite
   * heads, minimal integers (a bignum tag 2/3 becomes the integer it holds), byte strings in one
   * chunk, maps in source order with every entry. The original representation is not propagated.
   *
   * <p>CBOR-DEPTH (review F7): iterative and uncapped. Upstream bounds an inline datum or a native
   * reference script by the transaction that created it, not by a nesting depth (a datum level is
   * one byte), so the old recursion's cap of 512 refused snapshots holding valid UTxO entries. Two
   * linear passes: {@link #walkSemantic} validates the item and records every container's element
   * count (an indefinite container's is known only at its break), then writes the canonical bytes
   * in pre-order with those counts. Neither pass recurses, and neither copies a subtree per level.
   */
  static byte[] canonicalItem(byte[] source, String label) {
    try {
      MemorySegment segment = MemorySegment.ofArray(source);
      LongCounts counts = new LongCounts();
      CborReader reader = new CborReader(segment);
      walkSemantic(reader, segment, counts, null);
      requireConsumed(reader, label);
      CborWriter writer = new CborWriter();
      walkSemantic(new CborReader(segment), segment, counts, writer);
      return writer.toByteArray();
    } catch (DecodeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DecodeException("malformed " + label + " CBOR: " + safeMessage(e), e);
    }
  }

  /**
   * In-place validation of one semantic-CBOR item: the same accept/refuse shape as {@link
   * #canonicalItem(byte[], String)} (datum grammar: no text strings, bignum tags 2 and 3 wrap a
   * byte string), walking the source without re-encoding it. Iterative and uncapped (CBOR-DEPTH):
   * an on-chain inline datum nests one level per byte.
   */
  static void validateSemanticItem(byte[] source, String label) {
    try {
      MemorySegment segment = MemorySegment.ofArray(source);
      CborReader reader = new CborReader(segment);
      walkSemantic(reader, segment, null, null);
      requireConsumed(reader, label);
    } catch (DecodeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new DecodeException("malformed " + label + " CBOR: " + safeMessage(e), e);
    }
  }

  /** A growable list of longs: the element count of each container, in pre-order. */
  private static final class LongCounts {
    private long[] values = new long[16];
    private int size;
    private int next;

    int open() {
      if (size == values.length) {
        values = Arrays.copyOf(values, values.length * 2);
      }
      values[size] = 0;
      return size++;
    }

    void set(int slot, long value) {
      values[slot] = value;
    }

    long take() {
      return values[next++];
    }
  }

  /** An open array, map or tag of {@link #walkSemantic}. */
  private static final class SemanticFrame {
    static final int ARRAY = 0;
    static final int MAP = 1;
    static final int TAG = 2;

    final int kind;
    final boolean indefinite;
    long remaining; // items (an array) or pairs (a map) still to read, when definite
    boolean expectValue; // a map: the key of a pair is read, its value is next
    long items; // items (an array) or pairs (a map) read so far
    final int slot; // this container's entry in the counts, or -1

    SemanticFrame(int kind, long count, int slot) {
      this.kind = kind;
      this.indefinite = count < 0;
      this.remaining = count;
      this.slot = slot;
    }

    /** Whether another item of this container follows; reads the break of an indefinite one. */
    boolean another(CborReader reader) {
      switch (kind) {
        case TAG -> {
          if (remaining == 0) {
            return false;
          }
          remaining = 0;
          return true;
        }
        case MAP -> {
          if (expectValue) {
            expectValue = false;
            return true;
          }
          if (indefinite ? reader.tryReadBreak() : remaining == 0) {
            return false;
          }
          remaining--;
          items++;
          expectValue = true;
          return true;
        }
        default -> {
          if (indefinite ? reader.tryReadBreak() : remaining == 0) {
            return false;
          }
          remaining--;
          items++;
          return true;
        }
      }
    }
  }

  /**
   * One semantic-CBOR item over an explicit stack, in the reads (and so the refusals) of the
   * recursive walk this replaced: a definite container reads exactly its count of items, an
   * indefinite one reads items until its break, and a map's break is tried only before a key. With
   * {@code writer} null this validates, and records each container's element count into {@code
   * counts} when that is non-null. With a writer it writes the canonical encoding, taking the
   * counts a validating pass recorded over the same bytes.
   */
  private static void walkSemantic(
      CborReader reader, MemorySegment source, LongCounts counts, CborWriter writer) {
    java.util.ArrayDeque<SemanticFrame> stack = new java.util.ArrayDeque<>();
    boolean item = true; // the top-level item comes first
    while (true) {
      if (item) {
        SemanticFrame opened = semanticItem(reader, source, counts, writer);
        if (opened != null) {
          stack.push(opened);
        }
      }
      SemanticFrame top = stack.peek();
      if (top == null) {
        return;
      }
      item = top.another(reader);
      if (!item) {
        stack.pop();
        if (writer == null && counts != null && top.slot >= 0) {
          counts.set(top.slot, top.items);
        }
      }
    }
  }

  /** Read one item; a container's head opens a frame for its contents. */
  private static SemanticFrame semanticItem(
      CborReader reader, MemorySegment source, LongCounts counts, CborWriter writer) {
    int major = reader.peekMajorType();
    switch (major) {
      case 0, 1 -> {
        BigInteger value = reader.readBigInteger();
        if (writer != null) {
          writer.writeInteger(value);
        }
        return null;
      }
      case 2 -> {
        MemorySegment bytes = reader.readByteString();
        if (writer != null) {
          writer.writeBytes(CborSegments.bytes(bytes));
        }
        return null;
      }
      case 3 ->
          throw new DecodeException(
              "text strings are outside Plutus-data/native-script semantic CBOR");
      case 4, 5 -> {
        long count = major == 4 ? reader.readArrayHeader() : reader.readMapHeader();
        int kind = major == 4 ? SemanticFrame.ARRAY : SemanticFrame.MAP;
        if (writer != null) {
          long canonicalCount = counts.take();
          if (major == 4) {
            writer.writeArrayHeader(canonicalCount);
          } else {
            writer.writeMapHeader(canonicalCount);
          }
          return new SemanticFrame(kind, count, -1);
        }
        return new SemanticFrame(kind, count, counts == null ? -1 : counts.open());
      }
      case 6 -> {
        long tag = reader.readTag();
        if (tag == 2 || tag == 3) {
          // An empty magnitude is 0, as cborg's uintegerFromBytes reads it (L-SNAP).
          byte[] magnitude = CborSegments.bytes(reader.readByteString());
          if (writer != null) {
            BigInteger unsigned = new BigInteger(1, magnitude);
            writer.writeInteger(tag == 2 ? unsigned : BigInteger.valueOf(-1).subtract(unsigned));
          }
          return null;
        }
        if (writer != null) {
          writer.writeTag(tag);
        }
        return new SemanticFrame(SemanticFrame.TAG, 1, -1);
      }
      case 7 -> {
        int initial = source.get(ValueLayout.JAVA_BYTE, reader.position()) & 0xFF;
        if (initial == 0xF4 || initial == 0xF5) {
          boolean value = reader.readBool();
          if (writer != null) {
            writer.writeBool(value);
          }
          return null;
        }
        if (initial == 0xF6) {
          reader.readNull();
          if (writer != null) {
            writer.writeNull();
          }
          return null;
        }
        throw new DecodeException(
            "unsupported semantic CBOR simple/float value 0x" + Integer.toHexString(initial));
      }
      default -> throw new DecodeException("unknown CBOR major type " + major);
    }
  }

  private record DecodedValue(long lovelace, List<LedgerSnapshotReader.Asset> assets) {}

  private record AssetKey(byte[] policy, byte[] name) {
    AssetKey {
      policy = policy.clone();
      name = name.clone();
    }

    @Override
    public byte[] policy() {
      return policy.clone();
    }

    @Override
    public byte[] name() {
      return name.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof AssetKey key
          && Arrays.equals(policy, key.policy)
          && Arrays.equals(name, key.name);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(policy) + Arrays.hashCode(name);
    }
  }

  private static final class PackReader {
    private final MemorySegment source;
    private final long limit;
    private long position;

    PackReader(MemorySegment source) {
      this.source = source;
      this.limit = source.byteSize();
    }

    int u8(String label) {
      require(1, label);
      return source.get(ValueLayout.JAVA_BYTE, position++) & 0xFF;
    }

    long varLen(String label) {
      long value = 0;
      int count = 0;
      int next;
      do {
        if (++count > 10) {
          throw new DecodeException(label + " VarLen exceeds ten bytes");
        }
        next = u8(label);
        int low = next & 0x7F;
        if (value > (Long.MAX_VALUE - low) / 128L) {
          throw new DecodeException(label + " VarLen exceeds signed 64-bit range");
        }
        value = value * 128L + low;
      } while ((next & 0x80) != 0);
      return value;
    }

    byte[] binaryData(int maximum, String label) {
      long length = varLen(label + " length");
      if (length > maximum) {
        throw new DecodeException(
            label + " is " + length + " bytes, exceeding configured maximum " + maximum);
      }
      return bytes(length, label);
    }

    byte[] bytes(long length, String label) {
      int size = checkedInt(length, label + " length");
      require(size, label);
      byte[] result = slice(source, position, size);
      position += size;
      return result;
    }

    MemorySegment segment(int length, String label) {
      require(length, label);
      MemorySegment result = source.asSlice(position, length);
      position += length;
      return result;
    }

    void requireConsumed() {
      if (position != limit) {
        throw new DecodeException("MemPack TxOut has " + (limit - position) + " trailing byte(s)");
      }
    }

    private void require(long length, String label) {
      if (length < 0 || length > limit - position) {
        throw new DecodeException("truncated " + label);
      }
    }
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new DecodeException(label + " expected array(" + expected + "), got " + actual);
    }
  }

  private static long requireNonEmptyArray(CborReader reader, String label) {
    long actual = reader.readArrayHeader();
    if (actual <= 0) {
      throw new DecodeException(label + " must be a non-empty definite array");
    }
    return actual;
  }

  private static void requireArrayAtLeast(CborReader reader, long minimum, String label) {
    long actual = reader.readArrayHeader();
    if (actual < minimum) {
      throw new DecodeException(label + " expected at least " + minimum + " fields, got " + actual);
    }
  }

  private static void requireUInt(CborReader reader, long expected, String label) {
    long actual = reader.readUInt();
    if (actual != expected) {
      throw new DecodeException(label + " expected " + expected + ", got " + actual);
    }
  }

  private static long nonNegative(long value, String label) {
    if (value < 0) {
      throw new DecodeException(label + " exceeds signed 64-bit range");
    }
    return value;
  }

  private static void skip(CborReader reader, int count) {
    for (int i = 0; i < count; i++) {
      reader.skipValue();
    }
  }

  private static void requireConsumed(CborReader reader, String label) {
    if (reader.hasRemaining()) {
      throw new DecodeException(label + " has trailing bytes");
    }
  }

  private static int checkedInt(long value, String label) {
    if (value < 0 || value > Integer.MAX_VALUE) {
      throw new DecodeException(label + " exceeds the supported range");
    }
    return (int) value;
  }

  private static long longNative(MemorySegment segment, long offset) {
    requireSlice(segment, offset, 8, "native u64");
    // MemPack Word64 is little-endian (cardano-node). Same as nativeOrder() on a little-endian JVM.
    return segment.get(ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), offset);
  }

  private static int u16Native(MemorySegment segment, long offset) {
    requireSlice(segment, offset, 2, "native u16");
    return segment.get(ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), offset)
        & 0xFFFF; // AD96: little-endian like longNative, whatever the JVM's host order
  }

  private static void requireSlice(MemorySegment segment, long offset, long length, String label) {
    if (offset < 0 || length < 0 || offset > segment.byteSize() - length) {
      throw new DecodeException(label + " lies outside its MemPack region");
    }
  }

  private static byte[] slice(MemorySegment segment, long offset, int length) {
    requireSlice(segment, offset, length, "byte slice");
    byte[] result = new byte[length];
    MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, offset, result, 0, length);
    return result;
  }

  private static BigInteger unsigned64(long bits) {
    return bits >= 0 ? BigInteger.valueOf(bits) : BigInteger.valueOf(bits).add(TWO_POW_64);
  }

  private static void putLongBigEndian(byte[] target, int offset, long value) {
    for (int i = 0; i < 8; i++) {
      target[offset + i] = (byte) (value >>> (56 - 8 * i));
    }
  }

  private static void putIntBigEndian(byte[] target, int offset, int value) {
    for (int i = 0; i < 4; i++) {
      target[offset + i] = (byte) (value >>> (24 - 8 * i));
    }
  }

  private static String strictUtf8(byte[] bytes) {
    try {
      CharBuffer decoded =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes));
      return decoded.toString();
    } catch (CharacterCodingException e) {
      throw new DecodeException("metadata is not valid UTF-8", e);
    }
  }

  private static String requiredString(Map<?, ?> values, String key) {
    Object value = values.get(key);
    if (!(value instanceof String string)) {
      throw new DecodeException("metadata field " + key + " must be a string");
    }
    return string;
  }

  private static long requiredUnsignedLong(Map<?, ?> values, String key, long maximum) {
    Object value = values.get(key);
    if (!(value instanceof BigInteger integer)
        || integer.signum() < 0
        || integer.compareTo(BigInteger.valueOf(maximum)) > 0) {
      throw new DecodeException("metadata field " + key + " must be an integer in 0.." + maximum);
    }
    return integer.longValueExact();
  }

  private static String safeMessage(Throwable failure) {
    String message = failure.getMessage();
    return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
  }

  /**
   * Small strict JSON parser: metadata is tiny and this module intentionally has no JSON runtime.
   */
  private static final class JsonParser {
    private final String source;
    private int position;

    JsonParser(String source) {
      this.source = source;
    }

    Object parse() {
      Object value = value(0);
      whitespace();
      if (position != source.length()) {
        fail("trailing JSON data");
      }
      return value;
    }

    private Object value(int depth) {
      if (depth > 64) {
        fail("JSON nesting exceeds 64");
      }
      whitespace();
      if (position >= source.length()) {
        fail("unexpected end of JSON");
      }
      return switch (source.charAt(position)) {
        case '{' -> object(depth + 1);
        case '[' -> array(depth + 1);
        case '"' -> string();
        case 't' -> literal("true", Boolean.TRUE);
        case 'f' -> literal("false", Boolean.FALSE);
        case 'n' -> literal("null", null);
        default -> number();
      };
    }

    private Map<String, Object> object(int depth) {
      expect('{');
      Map<String, Object> result = new LinkedHashMap<>();
      whitespace();
      if (take('}')) {
        return result;
      }
      while (true) {
        whitespace();
        if (position >= source.length() || source.charAt(position) != '"') {
          fail("object key must be a string");
        }
        String key = string();
        whitespace();
        expect(':');
        Object value = value(depth);
        if (result.containsKey(key)) {
          fail("duplicate object key " + key);
        }
        result.put(key, value);
        whitespace();
        if (take('}')) {
          return result;
        }
        expect(',');
      }
    }

    private List<Object> array(int depth) {
      expect('[');
      List<Object> result = new ArrayList<>();
      whitespace();
      if (take(']')) {
        return result;
      }
      while (true) {
        result.add(value(depth));
        whitespace();
        if (take(']')) {
          return result;
        }
        expect(',');
      }
    }

    private String string() {
      expect('"');
      StringBuilder result = new StringBuilder();
      while (position < source.length()) {
        char current = source.charAt(position++);
        if (current == '"') {
          return result.toString();
        }
        if (current < 0x20) {
          fail("unescaped control character in string");
        }
        if (current != '\\') {
          result.append(current);
          continue;
        }
        if (position >= source.length()) {
          fail("truncated string escape");
        }
        char escaped = source.charAt(position++);
        switch (escaped) {
          case '"', '\\', '/' -> result.append(escaped);
          case 'b' -> result.append('\b');
          case 'f' -> result.append('\f');
          case 'n' -> result.append('\n');
          case 'r' -> result.append('\r');
          case 't' -> result.append('\t');
          case 'u' -> result.append(unicodeEscape());
          default -> fail("unknown string escape \\" + escaped);
        }
      }
      fail("unterminated string");
      return null;
    }

    private char unicodeEscape() {
      if (position + 4 > source.length()) {
        fail("truncated unicode escape");
      }
      int value = 0;
      for (int i = 0; i < 4; i++) {
        int digit = asciiHexValue(source.charAt(position++));
        if (digit < 0) {
          fail("invalid unicode escape");
        }
        value = value * 16 + digit;
      }
      return (char) value;
    }

    /**
     * One ASCII hex digit's value, or -1. JSON requires ASCII HEXDIG here; {@code Character.digit}
     * would also accept any Unicode decimal digit (such as fullwidth ones).
     */
    private static int asciiHexValue(char c) {
      if (c >= '0' && c <= '9') {
        return c - '0';
      }
      if (c >= 'a' && c <= 'f') {
        return c - 'a' + 10;
      }
      if (c >= 'A' && c <= 'F') {
        return c - 'A' + 10;
      }
      return -1;
    }

    private Object literal(String token, Object value) {
      if (!source.startsWith(token, position)) {
        fail("invalid JSON token");
      }
      position += token.length();
      return value;
    }

    /** RFC 8259 {@code DIGIT} is ASCII 0-9; {@code Character.isDigit} also admits Unicode Nd. */
    private static boolean isAsciiDigit(char value) {
      return value >= '0' && value <= '9';
    }

    private BigInteger number() {
      int start = position;
      if (take('-')) {
        // handled by BigInteger below
      }
      if (position >= source.length() || !isAsciiDigit(source.charAt(position))) {
        fail("invalid JSON number");
      }
      if (source.charAt(position) == '0') {
        position++;
        if (position < source.length() && isAsciiDigit(source.charAt(position))) {
          fail("JSON number has a leading zero");
        }
      } else {
        while (position < source.length() && isAsciiDigit(source.charAt(position))) {
          position++;
        }
      }
      if (position < source.length()
          && (source.charAt(position) == '.'
              || source.charAt(position) == 'e'
              || source.charAt(position) == 'E')) {
        fail("metadata numbers must be integers");
      }
      try {
        return new BigInteger(source.substring(start, position));
      } catch (NumberFormatException e) {
        throw new DecodeException("invalid JSON integer", e);
      }
    }

    private void whitespace() {
      while (position < source.length()) {
        char value = source.charAt(position);
        if (value != ' ' && value != '\n' && value != '\r' && value != '\t') {
          return;
        }
        position++;
      }
    }

    private boolean take(char expected) {
      if (position < source.length() && source.charAt(position) == expected) {
        position++;
        return true;
      }
      return false;
    }

    private void expect(char expected) {
      if (!take(expected)) {
        fail("expected '" + expected + "'");
      }
    }

    private void fail(String message) {
      throw new DecodeException(message + " at character " + position);
    }
  }
}
