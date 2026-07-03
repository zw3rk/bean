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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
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
 * <p><b>Full from-genesis state (task&nbsp;#73).</b> The {@code v1} layout above captures only the
 * σ / rewards / pots (re-deriving the incremental UTxO stake from the persisted index on restore),
 * which forces the restore to a <em>same-epoch</em> lagging gap — a from-genesis restart whose gap
 * crosses an epoch boundary was rejected and re-folded all of history from genesis (~65&nbsp;min on
 * mainnet). The {@code v2} layout additionally captures the <b>complete live incremental stake</b>
 * (per-credential aggregate + per-output index) and the projection's <b>monotone accumulators</b>
 * (in-progress tx count, lifetime per-pool blocks + rewards) — everything a restored projection
 * needs to fold a settled-store delta across <em>any</em> number of boundaries byte-exactly, so the
 * restart restores in seconds and folds only the new blocks. {@link #write(Path, IndexPoint,
 * LedgerState.Snapshot)} still writes a {@code complete=false} (snapshot-style) checkpoint whose
 * incremental stake is re-derived from the index; {@link #write(Path, IndexPoint,
 * LedgerState.Snapshot, LiveStake, Accumulators)} writes the full from-genesis state. {@link #read}
 * accepts both {@code v1} and {@code v2} (a {@code v1} file yields an absent {@link LiveStake}).
 *
 * <p><b>Disposability.</b> The checkpoint is a restart optimisation, never a source of truth.
 * {@link #read} fails loudly on corruption (so a bug is not masked); {@link #loadOrEmpty} instead
 * treats a missing <em>or</em> corrupt checkpoint as "no checkpoint" — a clean fallback to the
 * normal from-genesis / snapshot seed path, which the wiring uses.
 */
public final class AccountingCheckpointStore {

  /** The projection key/name, and the base file names under the projections dir. */
  public static final String NAME = "accounting";

  /**
   * The layout {@link #write} produces. {@code v2} adds the complete incremental stake + projection
   * accumulators (task&nbsp;#73); {@link #read} still accepts the legacy {@code v1} (σ/pots only).
   */
  public static final int FORMAT_VERSION = 2;

  /**
   * The legacy layout {@link #read} still accepts (σ / rewards / pots only; no incremental stake).
   */
  private static final int LEGACY_VERSION = 1;

  private static final String MAGIC = "bean-index-accounting";
  private static final String FILE = NAME + ".cbor";
  private static final String MANIFEST = NAME + ".properties";

  /** Wrapper array arity by version: {@code v1 = [magic,version,name,tip,payload]} (5 fields). */
  private static final int V1_ARITY = 5;

  /**
   * {@code v2 = [magic,version,name,tip,payload,liveStake,accumulators]} (7 fields) — the {@code
   * v1} prefix plus the complete incremental stake + projection accumulators (task&nbsp;#73).
   */
  private static final int V2_ARITY = 7;

  private static final int SCHEMA_VERSION = 1;
  private static final HexFormat HEX = HexFormat.of();

  private AccountingCheckpointStore() {}

  /**
   * The complete live incremental (UTxO) stake carried by a {@code v2} checkpoint (task&nbsp;#73):
   * the per-credential aggregate and the per-output index, plus a {@code complete} flag. {@code
   * complete} is {@code true} only for a from-genesis fold (the whole UTxO is captured, so a
   * restore may fold a boundary-crossing delta directly); a snapshot-style checkpoint writes {@code
   * complete=false} with empty maps, signalling the restore to re-derive the aggregate from the
   * persisted index (the {@code v1} behaviour).
   */
  public record LiveStake(
      boolean complete,
      Map<Credential, Long> byCredential,
      Map<Transaction.Input, IncrementalStake.StakeRef> index) {
    public LiveStake {
      Objects.requireNonNull(byCredential, "byCredential");
      Objects.requireNonNull(index, "index");
      byCredential = Map.copyOf(byCredential);
      index = Map.copyOf(index);
    }

    /**
     * An empty, non-authoritative live stake (the snapshot-style / re-derive-from-index marker).
     */
    public static LiveStake incomplete() {
      return new LiveStake(false, Map.of(), Map.of());
    }
  }

  /**
   * The projection-local monotone accumulators a {@code v2} checkpoint carries (task&nbsp;#73) —
   * the in-progress epoch's tx count and the lifetime per-pool blocks + rewards totals — none of
   * which live in the {@link LedgerState.Snapshot} but all of which a restore must reinstate so the
   * served lifetime surfaces do not restart from zero.
   */
  public record Accumulators(
      long txThisEpoch, Map<String, Long> lifetimeBlocks, Map<String, Long> lifetimePoolRewards) {
    public Accumulators {
      Objects.requireNonNull(lifetimeBlocks, "lifetimeBlocks");
      Objects.requireNonNull(lifetimePoolRewards, "lifetimePoolRewards");
      lifetimeBlocks = Map.copyOf(lifetimeBlocks);
      lifetimePoolRewards = Map.copyOf(lifetimePoolRewards);
    }

    /** The zero accumulators (a {@code v1} / snapshot-style checkpoint carries no accumulators). */
    public static final Accumulators EMPTY = new Accumulators(0L, Map.of(), Map.of());
  }

  /**
   * A loaded checkpoint: the settled tip it was written at, the decoded ledger-accounting state,
   * the complete incremental stake (present only for a {@code v2} from-genesis checkpoint), and the
   * projection accumulators ({@link Accumulators#EMPTY} for a {@code v1} checkpoint).
   */
  public record Loaded(
      IndexPoint tip,
      LedgerState.Snapshot snapshot,
      Optional<LiveStake> liveStake,
      Accumulators accumulators) {
    public Loaded {
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(snapshot, "snapshot");
      Objects.requireNonNull(liveStake, "liveStake");
      Objects.requireNonNull(accumulators, "accumulators");
    }

    /**
     * Whether this checkpoint carries a complete from-genesis incremental stake (task&nbsp;#73).
     */
    public boolean hasCompleteStake() {
      return liveStake.map(LiveStake::complete).orElse(false);
    }
  }

  /**
   * Write a snapshot-style ({@code complete=false}) checkpoint: the σ / rewards / pots only, with
   * an empty incremental stake the restore re-derives from the persisted index (the {@code v1}
   * behaviour, kept for the snapshot-seed path). Prefer {@link #write(Path, IndexPoint,
   * LedgerState.Snapshot, LiveStake, Accumulators)} on the from-genesis path.
   */
  public static ProjectionSnapshot write(
      Path projectionsDir, IndexPoint tip, LedgerState.Snapshot snapshot) throws IOException {
    return write(projectionsDir, tip, snapshot, LiveStake.incomplete(), Accumulators.EMPTY);
  }

  /**
   * Write {@code accounting.cbor} + its sidecar manifest atomically ({@code v2} layout) and return
   * the file's snapshot metadata (name/version/tip/sha256). Overwrites any prior checkpoint in
   * {@code projectionsDir}. The {@code liveStake} + {@code accumulators} capture the full
   * from-genesis state (task&nbsp;#73) so a restart folds only the settled-store delta.
   */
  public static ProjectionSnapshot write(
      Path projectionsDir,
      IndexPoint tip,
      LedgerState.Snapshot snapshot,
      LiveStake liveStake,
      Accumulators accumulators)
      throws IOException {
    Objects.requireNonNull(projectionsDir, "projectionsDir");
    Objects.requireNonNull(tip, "tip");
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(liveStake, "liveStake");
    Objects.requireNonNull(accumulators, "accumulators");
    Files.createDirectories(projectionsDir);
    Path file = projectionsDir.resolve(FILE);
    Path tmp = projectionsDir.resolve(FILE + ".tmp");
    CborWriter w = new CborWriter();
    w.writeArrayHeader(V2_ARITY).writeText(MAGIC).writeUInt(FORMAT_VERSION).writeText(NAME);
    writePoint(w, tip);
    w.writeBytes(LedgerStateCheckpointCodec.encode(snapshot));
    writeLiveStake(w, liveStake);
    writeAccumulators(w, accumulators);
    Files.write(tmp, w.toByteArray());
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    ProjectionSnapshot meta = ProjectionSnapshot.forFile(NAME, FORMAT_VERSION, tip, file);
    writeManifest(projectionsDir.resolve(MANIFEST), meta);
    return meta;
  }

  /**
   * Read the checkpoint if a valid one exists in {@code projectionsDir}, else {@link
   * Optional#empty()} for a missing checkpoint. Accepts both the {@code v1} (σ/pots only) and
   * {@code v2} (full from-genesis state) layouts. <b>Throws</b> (an unchecked exception, or {@link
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
    long arity = r.readArrayHeader();
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(r.readUInt());
    if (version != FORMAT_VERSION && version != LEGACY_VERSION) {
      throw new IllegalStateException("unsupported accounting checkpoint version: " + version);
    }
    long expectedArity = version == LEGACY_VERSION ? V1_ARITY : V2_ARITY;
    if (arity != expectedArity) {
      throw new IllegalStateException(
          "accounting checkpoint v"
              + version
              + " expected "
              + expectedArity
              + " fields, got "
              + arity);
    }
    String name = r.readTextString();
    if (!NAME.equals(name)) {
      throw new IllegalStateException("expected accounting checkpoint but found " + name);
    }
    IndexPoint tip = readPoint(r);
    byte[] payload = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    Optional<LiveStake> liveStake = Optional.empty();
    Accumulators accumulators = Accumulators.EMPTY;
    if (version == FORMAT_VERSION) {
      liveStake = Optional.of(readLiveStake(r));
      accumulators = readAccumulators(r);
    }
    requireConsumed(r);
    if (!tip.equals(meta.tip())) {
      throw new IllegalStateException(
          "accounting checkpoint tip " + tip + " does not match manifest tip " + meta.tip());
    }
    LedgerState.Snapshot snapshot = LedgerStateCheckpointCodec.decode(payload);
    return Optional.of(new Loaded(tip, snapshot, liveStake, accumulators));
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

  // ---- v2 sections: the complete incremental stake + projection accumulators (task #73) ---------

  /** {@code [complete, [ [isScript,hash,coin]… ], [ [txId,index,isScript,hash,coin]… ] ]}. */
  private static void writeLiveStake(CborWriter w, LiveStake s) {
    w.writeArrayHeader(3).writeBool(s.complete());
    w.writeArrayHeader(s.byCredential().size());
    for (Map.Entry<Credential, Long> e : s.byCredential().entrySet()) {
      w.writeArrayHeader(3)
          .writeBool(e.getKey().isScript())
          .writeBytes(e.getKey().hash())
          .writeUInt(e.getValue());
    }
    w.writeArrayHeader(s.index().size());
    for (Map.Entry<Transaction.Input, IncrementalStake.StakeRef> e : s.index().entrySet()) {
      IncrementalStake.StakeRef ref = e.getValue();
      w.writeArrayHeader(5)
          .writeBytes(e.getKey().txId())
          .writeUInt(e.getKey().index())
          .writeBool(ref.credential().isScript())
          .writeBytes(ref.credential().hash())
          .writeUInt(ref.coin());
    }
  }

  private static LiveStake readLiveStake(CborReader r) {
    requireArray(r, 3, "live stake");
    boolean complete = r.readBool();
    long credCount = r.readArrayHeader();
    Map<Credential, Long> byCredential = new HashMap<>();
    for (long i = 0; i < credCount; i++) {
      requireArray(r, 3, "live stake credential");
      boolean isScript = r.readBool();
      byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      long coin = r.readUInt();
      byCredential.put(new Credential(isScript, hash), coin);
    }
    long refCount = r.readArrayHeader();
    Map<Transaction.Input, IncrementalStake.StakeRef> index = new HashMap<>();
    for (long i = 0; i < refCount; i++) {
      requireArray(r, 5, "live stake output ref");
      byte[] txId = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      long ix = r.readUInt();
      boolean isScript = r.readBool();
      byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      long coin = r.readUInt();
      index.put(
          new Transaction.Input(txId, ix),
          new IncrementalStake.StakeRef(new Credential(isScript, hash), coin));
    }
    return new LiveStake(complete, byCredential, index);
  }

  /** {@code [txThisEpoch, [ [poolHex,blocks]… ], [ [poolHex,rewards]… ] ]}. */
  private static void writeAccumulators(CborWriter w, Accumulators a) {
    w.writeArrayHeader(3).writeUInt(a.txThisEpoch());
    writeStringLongMap(w, a.lifetimeBlocks());
    writeStringLongMap(w, a.lifetimePoolRewards());
  }

  private static Accumulators readAccumulators(CborReader r) {
    requireArray(r, 3, "accumulators");
    long txThisEpoch = r.readUInt();
    Map<String, Long> lifetimeBlocks = readStringLongMap(r);
    Map<String, Long> lifetimePoolRewards = readStringLongMap(r);
    return new Accumulators(txThisEpoch, lifetimeBlocks, lifetimePoolRewards);
  }

  private static void writeStringLongMap(CborWriter w, Map<String, Long> m) {
    w.writeArrayHeader(m.size());
    for (Map.Entry<String, Long> e : m.entrySet()) {
      w.writeArrayHeader(2).writeText(e.getKey()).writeUInt(e.getValue());
    }
  }

  private static Map<String, Long> readStringLongMap(CborReader r) {
    long n = r.readArrayHeader();
    Map<String, Long> m = new HashMap<>();
    for (long i = 0; i < n; i++) {
      requireArray(r, 2, "string→long entry");
      String key = r.readTextString();
      m.put(key, r.readUInt());
    }
    return m;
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
