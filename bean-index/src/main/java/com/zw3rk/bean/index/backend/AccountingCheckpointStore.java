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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/**
 * Atomic store for the accounting provider's opaque checkpoint.
 *
 * <p>The current store owns only its small file/manifest envelope. Its payload is the exact byte
 * array returned by {@link LedgerAccountingProvider#checkpoint()}; the indexer neither mirrors nor
 * reconstructs the provider's private ledger state. New writes accept provider-v3 only.
 *
 * <p>The reader retains three conversion-only inputs: provider-v2 and the frozen Bean v1/v2
 * layouts. It classifies all four formats and parses enough of the Bean layouts to supply the
 * legacy ledger checkpoint and counters to the provider's explicit conversion API. Reading a legacy
 * format never upgrades or rewrites it.
 */
public final class AccountingCheckpointStore {

  /** Stable projection name and file-name stem. */
  public static final String NAME = "accounting";

  /** Current outer store-envelope version. */
  public static final int FORMAT_VERSION = 3;

  private static final int BEAN_V1 = 1;
  private static final int BEAN_V2 = 2;
  private static final int STORE_ARITY = 5;
  private static final int BEAN_V2_ARITY = 7;
  private static final int MANIFEST_SCHEMA_VERSION = 1;

  private static final String STORE_MAGIC = "bean-index-accounting";
  private static final String PROVIDER_MAGIC = "bean-ledger-accounting-provider";
  private static final String FILE = NAME + ".cbor";
  private static final String MANIFEST = NAME + ".properties";
  private static final HexFormat HEX = HexFormat.of();

  private AccountingCheckpointStore() {}

  /** Exact restore input represented by a stored file. */
  public enum Format {
    PROVIDER_V3,
    PROVIDER_V2,
    BEAN_V1,
    BEAN_V2
  }

  /**
   * Conversion-only payload decoded from a Bean v1/v2 checkpoint.
   *
   * <p>Conversion still requires the provider's exact supplemental snapshot and full live UTxO;
   * this store does not expose the old private incremental-stake representation or its obsolete
   * completeness flag.
   */
  public record LegacyImport(
      byte[] ledgerCheckpoint, LedgerAccountingProvider.LegacyAccumulators accumulators) {

    public LegacyImport {
      ledgerCheckpoint = Objects.requireNonNull(ledgerCheckpoint, "ledgerCheckpoint").clone();
      Objects.requireNonNull(accumulators, "accumulators");
    }

    @Override
    public byte[] ledgerCheckpoint() {
      return ledgerCheckpoint.clone();
    }
  }

  /**
   * One strictly verified checkpoint file.
   *
   * <p>For provider formats, {@code payload} is the complete opaque provider checkpoint. For Bean
   * formats it is the legacy ledger-checkpoint byte string and {@link #legacyImport()} is present.
   */
  public record Loaded(
      IndexPoint tip, Format format, byte[] payload, Optional<LegacyImport> legacyImport) {

    public Loaded {
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(format, "format");
      payload = Objects.requireNonNull(payload, "payload").clone();
      legacyImport = legacyImport == null ? Optional.empty() : legacyImport;
      boolean provider = format == Format.PROVIDER_V3 || format == Format.PROVIDER_V2;
      if (provider == legacyImport.isPresent()) {
        throw new IllegalArgumentException(
            "provider formats must not carry a Bean legacy import, and Bean formats must");
      }
    }

    @Override
    public byte[] payload() {
      return payload.clone();
    }

    /** The complete provider checkpoint, present only for provider-v2/v3 files. */
    public Optional<byte[]> providerCheckpoint() {
      return format == Format.PROVIDER_V3 || format == Format.PROVIDER_V2
          ? Optional.of(payload())
          : Optional.empty();
    }
  }

  /**
   * Write a provider-v3 checkpoint using the current envelope, atomically replacing any prior file
   * and manifest.
   *
   * @throws IllegalArgumentException when {@code providerCheckpoint} is not an exact provider-v3
   *     wrapper; provider-v2 is conversion-only
   */
  public static ProjectionSnapshot write(
      Path projectionsDir, IndexPoint tip, byte[] providerCheckpoint) throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Objects.requireNonNull(tip, "tip");
    byte[] payload = Objects.requireNonNull(providerCheckpoint, "providerCheckpoint").clone();
    Format format = inspectProviderCheckpoint(payload);
    if (format != Format.PROVIDER_V3) {
      throw new IllegalArgumentException(
          "new accounting checkpoint writes require provider-v3, got " + format);
    }

    Files.createDirectories(projectionsDir);
    Path file = projectionsDir.resolve(FILE);
    Path temporary = projectionsDir.resolve(FILE + ".tmp");
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(STORE_ARITY)
            .writeText(STORE_MAGIC)
            .writeUInt(FORMAT_VERSION)
            .writeText(NAME);
    writePoint(writer, tip);
    writer.writeBytes(payload);
    Files.write(temporary, writer.toByteArray());
    Files.move(
        temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

    ProjectionSnapshot metadata = ProjectionSnapshot.forFile(NAME, FORMAT_VERSION, tip, file);
    writeManifest(projectionsDir.resolve(MANIFEST), metadata);
    return metadata;
  }

  /**
   * Read and strictly verify the stored checkpoint.
   *
   * <p>Both files absent means no checkpoint. Exactly one file present, any manifest
   * name/path/version/digest/tip mismatch, a malformed envelope, or an invalid provider checksum
   * fails closed.
   */
  public static Optional<Loaded> read(Path projectionsDir) throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Path file = projectionsDir.resolve(FILE);
    Path manifest = projectionsDir.resolve(MANIFEST);
    boolean hasFile = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    boolean hasManifest = Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS);
    if (!hasFile && !hasManifest) {
      return Optional.empty();
    }
    if (hasFile != hasManifest) {
      throw new IllegalStateException(
          "accounting checkpoint file and manifest must either both exist or both be absent");
    }

    ProjectionSnapshot metadata = readManifest(manifest);
    requireManifestIdentity(metadata);
    metadata.validateFile(projectionsDir);

    CborReader reader = new CborReader(MemorySegment.ofArray(Files.readAllBytes(file)));
    long arity = reader.readArrayHeader();
    String magic = reader.readTextString();
    if (!STORE_MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting checkpoint magic: " + magic);
    }
    int outerVersion = Math.toIntExact(reader.readUInt());
    long expectedArity =
        switch (outerVersion) {
          case BEAN_V1, FORMAT_VERSION -> STORE_ARITY;
          case BEAN_V2 -> BEAN_V2_ARITY;
          default ->
              throw new IllegalStateException(
                  "unsupported accounting checkpoint version: " + outerVersion);
        };
    if (arity != expectedArity) {
      throw new IllegalStateException(
          "accounting checkpoint v"
              + outerVersion
              + " expected "
              + expectedArity
              + " fields, got "
              + arity);
    }
    if (metadata.version() != outerVersion) {
      throw new IllegalStateException(
          "accounting checkpoint version "
              + outerVersion
              + " does not match manifest version "
              + metadata.version());
    }
    String name = reader.readTextString();
    if (!NAME.equals(name)) {
      throw new IllegalStateException("expected accounting checkpoint but found " + name);
    }
    IndexPoint tip = readPoint(reader);
    byte[] payload = bytes(reader.readByteString());

    Loaded loaded;
    if (outerVersion == FORMAT_VERSION) {
      Format providerFormat = inspectProviderCheckpoint(payload);
      loaded = new Loaded(tip, providerFormat, payload, Optional.empty());
    } else {
      LedgerAccountingProvider.LegacyAccumulators accumulators =
          new LedgerAccountingProvider.LegacyAccumulators(0L, Map.of(), Map.of());
      if (outerVersion == BEAN_V2) {
        readLegacyStake(reader);
        accumulators = readLegacyAccumulators(reader);
      }
      Format format = outerVersion == BEAN_V1 ? Format.BEAN_V1 : Format.BEAN_V2;
      LegacyImport legacy = new LegacyImport(payload, accumulators);
      loaded = new Loaded(tip, format, payload, Optional.of(legacy));
    }
    requireConsumed(reader, "accounting checkpoint");
    if (!tip.equals(metadata.tip())) {
      throw new IllegalStateException(
          "accounting checkpoint tip " + tip + " does not match manifest tip " + metadata.tip());
    }
    return Optional.of(loaded);
  }

  /**
   * Never-throwing restore convenience: missing or corrupt disposable checkpoints both yield empty,
   * allowing the coordinator to re-seed and replay.
   */
  public static Optional<Loaded> loadOrEmpty(Path projectionsDir) {
    try {
      return read(projectionsDir);
    } catch (IOException | RuntimeException failure) {
      System.err.println(
          "[bean-index] WARNING: ledger-accounting checkpoint unusable, ignoring "
              + "(will re-fold): "
              + failure);
      return Optional.empty();
    }
  }

  private static Format inspectProviderCheckpoint(byte[] checkpoint) {
    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    requireArray(reader, 4, "accounting provider checkpoint");
    String magic = reader.readTextString();
    if (!PROVIDER_MAGIC.equals(magic)) {
      throw new IllegalArgumentException(
          "unsupported accounting provider checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(reader.readUInt());
    Format format =
        switch (version) {
          case 2 -> Format.PROVIDER_V2;
          case 3 -> Format.PROVIDER_V3;
          default ->
              throw new IllegalArgumentException(
                  "unsupported accounting provider checkpoint version: " + version);
        };
    byte[] payload = bytes(reader.readByteString());
    byte[] claimedDigest = bytes(reader.readByteString());
    requireConsumed(reader, "accounting provider checkpoint");
    if (claimedDigest.length != 32 || !MessageDigest.isEqual(claimedDigest, sha256(payload))) {
      throw new IllegalArgumentException("accounting provider checkpoint payload hash mismatch");
    }
    return format;
  }

  /**
   * Parse and discard the Bean-v2 private live-stake structures while validating their exact shape.
   * The provider conversion uses a freshly streamed full UTxO instead.
   */
  private static void readLegacyStake(CborReader reader) {
    requireArray(reader, 3, "legacy live stake");
    reader.readBool();

    long credentialCount = reader.readArrayHeader();
    Set<String> credentials = new HashSet<>();
    for (long index = 0; index < credentialCount; index++) {
      requireArray(reader, 3, "legacy live-stake credential");
      boolean script = reader.readBool();
      byte[] hash = requireLength(bytes(reader.readByteString()), 28, "credential hash");
      reader.readUInt();
      if (!credentials.add((script ? "1:" : "0:") + HEX.formatHex(hash))) {
        throw new IllegalStateException("duplicate legacy live-stake credential");
      }
    }

    long outputCount = reader.readArrayHeader();
    Set<String> outputs = new HashSet<>();
    for (long index = 0; index < outputCount; index++) {
      requireArray(reader, 5, "legacy live-stake output");
      byte[] transactionId = requireLength(bytes(reader.readByteString()), 32, "transaction id");
      long outputIndex = reader.readUInt();
      reader.readBool();
      requireLength(bytes(reader.readByteString()), 28, "credential hash");
      reader.readUInt();
      if (!outputs.add(HEX.formatHex(transactionId) + ":" + outputIndex)) {
        throw new IllegalStateException("duplicate legacy live-stake output");
      }
    }
  }

  private static LedgerAccountingProvider.LegacyAccumulators readLegacyAccumulators(
      CborReader reader) {
    requireArray(reader, 3, "legacy accounting accumulators");
    long transactionsThisEpoch = reader.readUInt();
    Map<String, Long> lifetimeBlocks = readStringLongMap(reader, "lifetime blocks");
    Map<String, Long> lifetimeRewards = readStringLongMap(reader, "lifetime pool rewards");
    return new LedgerAccountingProvider.LegacyAccumulators(
        transactionsThisEpoch, lifetimeBlocks, lifetimeRewards);
  }

  private static Map<String, Long> readStringLongMap(CborReader reader, String label) {
    long count = reader.readArrayHeader();
    Map<String, Long> values = new LinkedHashMap<>();
    for (long index = 0; index < count; index++) {
      requireArray(reader, 2, label + " entry");
      String key = reader.readTextString();
      if (key.isBlank()) {
        throw new IllegalStateException(label + " contains a blank key");
      }
      long value = reader.readUInt();
      if (values.putIfAbsent(key, value) != null) {
        throw new IllegalStateException(label + " contains duplicate key " + key);
      }
    }
    return Map.copyOf(values);
  }

  private static void writeManifest(Path manifest, ProjectionSnapshot metadata) throws IOException {
    Properties properties = new Properties();
    properties.setProperty("schemaVersion", Integer.toString(MANIFEST_SCHEMA_VERSION));
    properties.setProperty("name", metadata.name());
    properties.setProperty("version", Integer.toString(metadata.version()));
    properties.setProperty("tipSlot", Long.toString(metadata.tip().slot()));
    properties.setProperty("tipHash", metadata.tip().hashHex());
    properties.setProperty("sha256", metadata.contentHash());
    properties.setProperty("path", metadata.path());
    Path temporary = manifest.resolveSibling(manifest.getFileName() + ".tmp");
    try (OutputStream output = Files.newOutputStream(temporary)) {
      properties.store(output, "bean-index ledger-accounting checkpoint manifest");
    }
    Files.move(
        temporary, manifest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static ProjectionSnapshot readManifest(Path manifest) throws IOException {
    Properties properties = new Properties();
    try (InputStream input = Files.newInputStream(manifest)) {
      properties.load(input);
    }
    if (Integer.parseInt(properties.getProperty("schemaVersion", "0")) != MANIFEST_SCHEMA_VERSION) {
      throw new IllegalStateException(
          "unsupported accounting checkpoint schemaVersion in " + manifest);
    }
    long slot = Long.parseLong(required(properties, "tipSlot", manifest));
    byte[] hash = HEX.parseHex(required(properties, "tipHash", manifest));
    return new ProjectionSnapshot(
        required(properties, "name", manifest),
        Integer.parseInt(required(properties, "version", manifest)),
        new IndexPoint(slot, hash),
        required(properties, "sha256", manifest),
        required(properties, "path", manifest));
  }

  private static void requireManifestIdentity(ProjectionSnapshot metadata) {
    if (!NAME.equals(metadata.name())) {
      throw new IllegalStateException(
          "accounting checkpoint manifest has unexpected name " + metadata.name());
    }
    if (!FILE.equals(metadata.path())) {
      throw new IllegalStateException(
          "accounting checkpoint manifest has unexpected path " + metadata.path());
    }
  }

  private static String required(Properties properties, String key, Path manifest) {
    String value = properties.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          "missing accounting checkpoint manifest property " + key + " in " + manifest);
    }
    return value;
  }

  private static void writePoint(CborWriter writer, IndexPoint point) {
    writer.writeArrayHeader(2).writeUInt(point.slot()).writeBytes(point.hash());
  }

  private static IndexPoint readPoint(CborReader reader) {
    requireArray(reader, 2, "accounting checkpoint tip");
    long slot = reader.readUInt();
    byte[] hash = requireLength(bytes(reader.readByteString()), 32, "tip hash");
    return new IndexPoint(slot, hash);
  }

  private static byte[] bytes(MemorySegment value) {
    return value.toArray(ValueLayout.JAVA_BYTE);
  }

  private static byte[] requireLength(byte[] value, int length, String label) {
    if (value.length != length) {
      throw new IllegalStateException(label + " must be " + length + " bytes, got " + value.length);
    }
    return value;
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(label + " expected " + expected + " fields, got " + actual);
    }
  }

  private static void requireConsumed(CborReader reader, String label) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException(label + " has trailing data");
    }
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}
