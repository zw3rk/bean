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
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

/**
 * The settled ledger-accounting checkpoint store (plan {@code
 * from-genesis-accounting-and-checkpoint.md} §W2c): a <b>separate keyed store</b> writing a single
 * {@code accounting.cbor} (+ an {@code accounting.properties} sidecar), reusing {@link
 * ProjectionBundleStore}'s per-file machinery — the {@code [MAGIC, FORMAT_VERSION, name, tip,
 * payload]} header, an atomic {@code tmp + ATOMIC_MOVE} write, and {@link ProjectionSnapshot}'s
 * sha256 integrity check.
 *
 * <p><b>Why a separate store, not a fifth {@link ProjectionBundleStore.Bundle} field.</b> The
 * bundle enforces a single live tip and is rewritten on every shutdown; the accounting checkpoint
 * is <em>large</em> (the frozen σ snapshots dominate — mainnet ≈400–500 MB) and only needs to be as
 * fresh as the last settled epoch boundary. Sharing the bundle's tip would force that ~400 MB blob
 * to be rewritten every shutdown. So it lives beside the bundle with its own tip + manifest.
 *
 * <p><b>Payload.</b> {@link LedgerStateCheckpointCodec#encode(LedgerState.Snapshot)} — the σ /
 * rewards / pots / pool state that cannot be re-derived from the current UTxO. The redundant
 * incremental (UTxO) stake is intentionally excluded; the caller rebuilds it from the persisted
 * index on restore (§W2b, {@code IncrementalStakeRebuild}).
 *
 * <p><b>Disposability.</b> The checkpoint is a restart optimisation, never a source of truth.
 * {@link #read} fails loudly on corruption (so a bug is not masked); {@link #loadOrEmpty} instead
 * treats a missing <em>or</em> corrupt checkpoint as "no checkpoint" — a clean fallback to the
 * normal from-genesis / snapshot seed path, which the wiring uses.
 */
public final class AccountingCheckpointStore {

  /** The projection key/name, and the base file names under the projections dir. */
  public static final String NAME = "accounting";

  /** Bump when the wrapper layout changes incompatibly; {@link #read} rejects any other version. */
  public static final int FORMAT_VERSION = 1;

  private static final String MAGIC = "bean-index-accounting";
  private static final String FILE = NAME + ".cbor";
  private static final String MANIFEST = NAME + ".properties";

  /**
   * Wrapper array arity: {@code [magic, version, name, tip, payload]} (mirrors the bundle files).
   */
  private static final int TOP_ARITY = 5;

  private static final int SCHEMA_VERSION = 1;
  private static final HexFormat HEX = HexFormat.of();

  private AccountingCheckpointStore() {}

  /**
   * A loaded checkpoint: the settled tip it was written at + the decoded ledger-accounting state.
   */
  public record Loaded(IndexPoint tip, LedgerState.Snapshot snapshot) {
    public Loaded {
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(snapshot, "snapshot");
    }
  }

  /**
   * Write {@code accounting.cbor} + its sidecar manifest atomically and return the file's snapshot
   * metadata (name/version/tip/sha256). Overwrites any prior checkpoint in {@code projectionsDir}.
   */
  public static ProjectionSnapshot write(
      Path projectionsDir, IndexPoint tip, LedgerState.Snapshot snapshot) throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Objects.requireNonNull(tip, "tip");
    Objects.requireNonNull(snapshot, "snapshot");
    Files.createDirectories(projectionsDir);
    Path file = projectionsDir.resolve(FILE);
    Path tmp = projectionsDir.resolve(FILE + ".tmp");
    CborWriter w = new CborWriter();
    w.writeArrayHeader(TOP_ARITY).writeText(MAGIC).writeUInt(FORMAT_VERSION).writeText(NAME);
    writePoint(w, tip);
    w.writeBytes(LedgerStateCheckpointCodec.encode(snapshot));
    Files.write(tmp, w.toByteArray());
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    ProjectionSnapshot meta = ProjectionSnapshot.forFile(NAME, FORMAT_VERSION, tip, file);
    writeManifest(projectionsDir.resolve(MANIFEST), meta);
    return meta;
  }

  /**
   * Read the checkpoint if a valid one exists in {@code projectionsDir}, else {@link
   * Optional#empty()} for a missing checkpoint. <b>Throws</b> (an unchecked exception, or {@link
   * IOException} for I/O) on a corrupt/truncated file, a sha256 mismatch, or a header/tip mismatch
   * — never returns a partially-restored state.
   */
  public static Optional<Loaded> read(Path projectionsDir) throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Path file = projectionsDir.resolve(FILE);
    Path manifest = projectionsDir.resolve(MANIFEST);
    if (!Files.isRegularFile(file) || !Files.isRegularFile(manifest)) {
      return Optional.empty();
    }
    ProjectionSnapshot meta = readManifest(manifest);
    meta.validateFile(projectionsDir); // sha256 integrity (rejects a truncated/tampered blob)
    CborReader r = new CborReader(MemorySegment.ofArray(Files.readAllBytes(file)));
    requireArray(r, TOP_ARITY, "accounting checkpoint");
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(r.readUInt());
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported accounting checkpoint version: " + version);
    }
    String name = r.readTextString();
    if (!NAME.equals(name)) {
      throw new IllegalStateException("expected accounting checkpoint but found " + name);
    }
    IndexPoint tip = readPoint(r);
    byte[] payload = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    requireConsumed(r);
    if (!tip.equals(meta.tip())) {
      throw new IllegalStateException(
          "accounting checkpoint tip " + tip + " does not match manifest tip " + meta.tip());
    }
    LedgerState.Snapshot snapshot = LedgerStateCheckpointCodec.decode(payload);
    return Optional.of(new Loaded(tip, snapshot));
  }

  /**
   * As {@link #read}, but a <b>never-throwing</b> convenience for the restore path: a missing
   * <em>or</em> corrupt checkpoint both yield {@link Optional#empty()} (a clean fallback to the
   * normal seed path), logging a warning on corruption. Use this from wiring where the checkpoint
   * is a disposable optimisation.
   */
  public static Optional<Loaded> loadOrEmpty(Path projectionsDir) {
    try {
      return read(projectionsDir);
    } catch (IOException | RuntimeException e) {
      System.err.println(
          "[bean-index] WARNING: ledger-accounting checkpoint unusable, ignoring ("
              + "will re-fold): "
              + e);
      return Optional.empty();
    }
  }

  private static void writeManifest(Path manifest, ProjectionSnapshot meta) throws IOException {
    Properties p = new Properties();
    p.setProperty("schemaVersion", Integer.toString(SCHEMA_VERSION));
    p.setProperty("name", meta.name());
    p.setProperty("version", Integer.toString(meta.version()));
    p.setProperty("tipSlot", Long.toString(meta.tip().slot()));
    p.setProperty("tipHash", meta.tip().hashHex());
    p.setProperty("sha256", meta.contentHash());
    p.setProperty("path", meta.path());
    Path tmp = manifest.resolveSibling(manifest.getFileName() + ".tmp");
    try (OutputStream out = Files.newOutputStream(tmp)) {
      p.store(out, "bean-index ledger-accounting checkpoint manifest");
    }
    Files.move(tmp, manifest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static ProjectionSnapshot readManifest(Path manifest) throws IOException {
    Properties p = new Properties();
    try (InputStream in = Files.newInputStream(manifest)) {
      p.load(in);
    }
    if (Integer.parseInt(p.getProperty("schemaVersion", "0")) != SCHEMA_VERSION) {
      throw new IllegalStateException(
          "unsupported accounting checkpoint schemaVersion in " + manifest);
    }
    long slot = Long.parseLong(required(p, "tipSlot", manifest));
    byte[] hash = HEX.parseHex(required(p, "tipHash", manifest));
    return new ProjectionSnapshot(
        required(p, "name", manifest),
        Integer.parseInt(required(p, "version", manifest)),
        new IndexPoint(slot, hash),
        required(p, "sha256", manifest),
        required(p, "path", manifest));
  }

  private static String required(Properties p, String key, Path manifest) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          "missing accounting checkpoint manifest property " + key + " in " + manifest);
    }
    return value;
  }

  private static void writePoint(CborWriter w, IndexPoint point) {
    w.writeArrayHeader(2).writeUInt(point.slot()).writeBytes(point.hash());
  }

  private static IndexPoint readPoint(CborReader r) {
    requireArray(r, 2, "checkpoint tip");
    long slot = r.readUInt();
    byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new IndexPoint(slot, hash);
  }

  private static void requireArray(CborReader r, long expected, String what) {
    long n = r.readArrayHeader();
    if (n != expected) {
      throw new IllegalStateException(what + " expected " + expected + " entries but found " + n);
    }
  }

  private static void requireConsumed(CborReader r) {
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing data after accounting checkpoint");
    }
  }
}
