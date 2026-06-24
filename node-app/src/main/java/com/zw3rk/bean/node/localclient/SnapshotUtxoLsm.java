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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The node's UTxO seen over N2C: the snapshot's UTxO kept current by the blocks the node follows.
 * The immutable snapshot is the off-heap {@link RawUtxoStore} <b>base</b>; post-snapshot activity
 * (creates and spends) lives in an {@link LsmUtxoStore} <b>overlay</b> — a log-structured store
 * whose in-memory memtable is periodically flushed to disk, so the overlay's heap stays bounded to
 * the volatile window however long the node runs (ADR-0022 Stage 4; this is the fix for the
 * previously-unbounded on-heap {@code created}/{@code spent}). {@code GetUTxOByTxIn}/{@code
 * GetUTxOByAddress} return the {@code UTxO} a {@code cardano-cli} expects: a CBOR map {@code {
 * [txid, ix] => txOut }}.
 *
 * <p>A lookup is overlay-first: a {@link UtxoLookup.Present} overlay value (a post-snapshot output)
 * wins, a {@link UtxoLookup.Tombstone} means the key was spent (skip it), and {@link
 * UtxoLookup.Absent} falls through to the base. The overlay holds raw Conway TxOut bytes straight
 * from the block — byte-identical to what the base re-encodes — so query results are byte-exact
 * with a stock node. A bounded undo log reverses the overlay on a rollback (reorg). The follow loop
 * is the sole writer (apply/rollback are serialized); N2C query threads read concurrently.
 */
public final class SnapshotUtxoLsm implements LiveUtxo {

  /** The security parameter k — the maximum rollback depth (Praos). */
  private static final int SECURITY_PARAM_K = 2160;

  /** Flush the overlay's settled prefix to disk every this many applied blocks. */
  private static final int FLUSH_EVERY = 500;

  private final Path
      tables; // the snapshot UTxO-HD table, scanned by-address; null without a snapshot
  private final int networkId;
  private final RawUtxoStore base; // immutable snapshot base (off-heap); null in base-less tests
  private final LsmUtxoStore overlay; // post-snapshot creates + base-spend tombstones, heap-bounded
  private final LedgerPoint basePoint; // the snapshot point this overlay extends (null if none)
  private final Path pointFile; // checkpoint of the durable (flushed) resume point; null disables
  private final int maxHistory;
  private final int flushEvery; // applied blocks between settled-prefix flushes

  /**
   * Per-block overlay diffs, newest last, bounded to ~k so settled blocks fall off into the runs.
   */
  private final Deque<BlockDiff> history = new ArrayDeque<>();

  /** The chain point the live overlay is current at. */
  private volatile LedgerPoint currentPoint;

  /**
   * The highest block whose changes are durably flushed into the overlay's runs (the resume point).
   */
  private volatile LedgerPoint settledPoint;

  private LedgerPoint pendingSettled; // the most-recently-settled block, flushed on the next flush
  private int sinceFlush;

  private record BlockDiff(
      LedgerPoint point,
      List<Transaction.Input> addedCreated,
      Map<Transaction.Input, byte[]> removedCreated,
      List<Transaction.Input> addedSpent) {}

  /** Full construction: an off-heap base + overlay, resuming from {@code pointFile} if present. */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      int maxHistory,
      int flushEvery,
      Path pointFile) {
    this.tables = tables;
    this.networkId = networkId;
    this.base = base;
    this.overlay = overlay;
    this.basePoint = basePoint;
    this.maxHistory = maxHistory;
    this.flushEvery = flushEvery;
    this.pointFile = pointFile;
    // Overlay-over-base: keep tombstones that shadow a base value during compaction — else a spent
    // base UTxO is resurrected when its tombstone reaches the overlay's oldest level (the base, not
    // that level, is the true bottom). See LsmUtxoStore.BaseFloor.
    if (base != null) {
      overlay.setBaseFloor((txId, ix) -> base.get(txId, ix).isPresent());
    }
    this.settledPoint = basePoint;
    this.currentPoint = basePoint;
    if (pointFile != null && Files.isRegularFile(pointFile)) {
      loadCheckpoint();
    }
  }

  /** Production construction with the default flush cadence. */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      int maxHistory,
      Path pointFile) {
    this(tables, networkId, base, overlay, basePoint, maxHistory, FLUSH_EVERY, pointFile);
  }

  /** Production construction with the default rollback window (k) and flush cadence. */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      Path pointFile) {
    this(tables, networkId, base, overlay, basePoint, SECURITY_PARAM_K, FLUSH_EVERY, pointFile);
  }

  /** Test/embedding convenience: a base + overlay, no persistence, default rollback window. */
  public SnapshotUtxoLsm(Path tables, int networkId, RawUtxoStore base, LsmUtxoStore overlay) {
    this(tables, networkId, base, overlay, null, SECURITY_PARAM_K, FLUSH_EVERY, null);
  }

  // ------------------------------------------------------------------ serving

  /**
   * {@code GetUTxOByTxIn}: the outputs at the queried inputs ({@code Set TxIn} = {@code [txid,
   * ix]}).
   */
  public byte[] byTxIn(byte[] txInSetCbor) {
    Set<Transaction.Input> wanted = decodeTxInSet(txInSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
    for (Transaction.Input w : wanted) {
      switch (overlay.lookup(w.txId(), w.index())) {
        case UtxoLookup.Present p -> result.put(w, p.value()); // a post-snapshot output
        case UtxoLookup.Tombstone t -> {} // spent since the snapshot — omit
        case UtxoLookup.Absent a -> {
          if (base != null) {
            base.get(w.txId(), w.index()).ifPresent(txOut -> result.put(w, txOut));
          } else if (tables != null) {
            scanTable(
                (input, value) -> {
                  if (input.equals(w)) {
                    result.put(w, MemPackTxOut.toConwayTxOut(value, networkId));
                  }
                });
          }
        }
      }
    }
    return encodeUtxoMap(result);
  }

  /**
   * {@code GetUTxOByAddress}: the outputs paying any of the queried addresses ({@code Set Addr}).
   *
   * <p><b>Performance:</b> an O(n) scan of the snapshot base table plus the overlay's live entries
   * — there is no by-address index yet (a future {@code bean-index} projection, ADR-0011/0013 L3).
   */
  public byte[] byAddress(byte[] addressSetCbor) {
    Set<AddrKey> wanted = decodeAddressSet(addressSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
    // Base snapshot outputs paying these addresses, excluding any spent (tombstoned) since.
    if (tables != null) {
      scanTable(
          (input, value) -> {
            if (!(overlay.lookup(input.txId(), input.index()) instanceof UtxoLookup.Tombstone)
                && wanted.contains(new AddrKey(MemPackTxOut.addressOf(value, networkId)))) {
              result.put(input, MemPackTxOut.toConwayTxOut(value, networkId));
            }
          });
    }
    // Post-snapshot live outputs paying these addresses.
    overlay.scanLive(
        (key, txOut) -> {
          byte[] address = addressOfConway(txOut);
          if (address != null && wanted.contains(new AddrKey(address))) {
            result.put(inputOfKey(key), txOut);
          }
        });
    return encodeUtxoMap(result);
  }

  // ------------------------------------------------------- block application

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isConway()) {
      return; // we follow only the Conway tip; nothing to apply
    }
    apply(point, ConwayBlockBody.decode(block.bodySegments()));
  }

  /**
   * Apply a decoded block to the overlay (spend inputs, create outputs), recording an undo diff.
   */
  synchronized void apply(LedgerPoint point, ConwayBlockBody body) {
    // Idempotent per point: ignore a block at or before the point we've already applied.
    LedgerPoint at = currentPoint;
    if (at != null && point.slot() <= at.slot()) {
      return;
    }
    long slot = point.slot();
    List<Transaction.Input> addedCreated = new ArrayList<>();
    Map<Transaction.Input, byte[]> removedCreated = new HashMap<>();
    List<Transaction.Input> addedSpent = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      byte[] txId = ConwayTx.txId(bt.bodyBytes());
      if (bt.valid()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          consume(in, slot, removedCreated, addedSpent);
        }
        List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
        for (int i = 0; i < outs.size(); i++) {
          create(new Transaction.Input(txId, i), outs.get(i), slot, addedCreated);
        }
      } else {
        // A phase-2-invalid transaction consumes its collateral and (if present) produces the
        // collateral-return output at index = the number of regular outputs (Babbage rule).
        Transaction.Collateral col = bt.tx().collateral();
        if (col != null && !col.isEmpty()) {
          for (Transaction.Input in : col.inputs()) {
            consume(in, slot, removedCreated, addedSpent);
          }
          byte[] ret = ConwayTx.rawCollateralReturn(bt.bodyBytes());
          if (ret != null) {
            create(new Transaction.Input(txId, bt.tx().outputs().size()), ret, slot, addedCreated);
          }
        }
      }
    }
    history.addLast(new BlockDiff(point, addedCreated, removedCreated, addedSpent));
    while (history.size() > maxHistory) {
      pendingSettled = history.removeFirst().point(); // now ≥ k deep — settled, safe to flush
    }
    currentPoint = point;
    if (++sinceFlush >= flushEvery && pendingSettled != null) {
      flushSettled();
    }
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    boolean known =
        (basePoint != null && point.equals(basePoint))
            || history.stream().anyMatch(d -> d.point().equals(point));
    if (!known) {
      return; // a reorg deeper than our window (never in honest Praos) — the ChainDb is authority
    }
    while (!history.isEmpty() && !history.peekLast().point().equals(point)) {
      BlockDiff d = history.removeLast();
      for (Transaction.Input k : d.addedCreated()) {
        overlay.removeUnflushed(k.txId(), k.index()); // undo a create
      }
      d.removedCreated()
          .forEach((k, v) -> overlay.put(k.txId(), k.index(), v, d.point().slot())); // restore
      for (Transaction.Input k : d.addedSpent()) {
        overlay.removeUnflushed(k.txId(), k.index()); // undo a base spend (remove the tombstone)
      }
    }
    currentPoint = point;
  }

  /** The chain point the live overlay is current at. */
  public LedgerPoint currentPoint() {
    return currentPoint;
  }

  /** The durable resume point — the highest block flushed into the overlay's runs (or the base). */
  public LedgerPoint resumePoint() {
    return settledPoint;
  }

  /** Checkpoint the durable resume point now and flush the whole overlay (call on shutdown). */
  public synchronized void persist() {
    if (currentPoint != null) {
      try {
        overlay.flush(currentPoint.slot()); // flush all — resume from the live tip next start
        overlay.compactOnce();
      } catch (IOException e) {
        throw new UncheckedIOException("flushing the UTxO overlay failed", e);
      }
      settledPoint = currentPoint;
      checkpoint(settledPoint);
    }
  }

  // ---------------------------------------------------------- LiveUtxo contract

  /**
   * A lookup-only {@code TxIn -> TxOut} view for submit/block validation, resolving overlay-over-
   * base exactly as {@link #byTxIn} does for a single input — so the submit view never diverges
   * from the query view. {@code get}/{@code containsKey} only; enumeration is unsupported.
   */
  @Override
  public Map<Transaction.Input, UtxoEntry> liveView() {
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        return key instanceof Transaction.Input in
            ? rawConwayTxOut(in).map(ConwayTx::decodeTxOutEntry).orElse(null)
            : null;
      }

      @Override
      public boolean containsKey(Object key) {
        return key instanceof Transaction.Input in && rawConwayTxOut(in).isPresent();
      }

      @Override
      public int size() {
        // Approximate (logging only): validation uses get/containsKey, never size/enumeration.
        long n = (base != null ? base.size() : 0) + overlay.memtableSize();
        return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("SnapshotUtxoLsm.liveView is lookup-only");
      }
    };
  }

  /** The raw Conway TxOut bytes for one input over the live view (overlay-first), or empty. */
  private Optional<byte[]> rawConwayTxOut(Transaction.Input in) {
    return switch (overlay.lookup(in.txId(), in.index())) {
      case UtxoLookup.Present p -> Optional.of(p.value());
      case UtxoLookup.Tombstone t -> Optional.empty();
      case UtxoLookup.Absent a -> {
        if (base != null) {
          yield base.get(in.txId(), in.index());
        }
        if (tables != null) {
          byte[][] found = {null};
          scanTable(
              (input, value) -> {
                if (found[0] == null && input.equals(in)) {
                  found[0] = MemPackTxOut.toConwayTxOut(value, networkId);
                }
              });
          yield Optional.ofNullable(found[0]);
        }
        yield Optional.empty();
      }
    };
  }

  /**
   * Iterate every currently-unspent output — the snapshot base minus post-snapshot spends, plus the
   * overlay's live creates — yielding its input, raw address bytes and ada coin. A one-time startup
   * seed of a derived aggregate (e.g. the incremental stake), not a hot path.
   */
  @Override
  public synchronized void forEachLiveOutput(LiveUtxo.LiveOutputVisitor visitor) {
    if (tables != null) {
      scanTable(
          (input, value) -> {
            if (!(overlay.lookup(input.txId(), input.index()) instanceof UtxoLookup.Tombstone)) {
              byte[] address = MemPackTxOut.addressOf(value, networkId);
              long coin =
                  ConwayTx.decodeTxOutEntry(MemPackTxOut.toConwayTxOut(value, networkId)).coin();
              visitor.visit(input, address, coin);
            }
          });
    }
    overlay.scanLive(
        (key, txOut) ->
            visitor.visit(
                inputOfKey(key), addressOfConway(txOut), ConwayTx.decodeTxOutEntry(txOut).coin()));
  }

  /** The point this overlay has applied up to — drives a mid-catch-up reconnect resume. */
  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return Optional.ofNullable(currentPoint);
  }

  /** No-op: the off-heap base is injected at construction for the LSM path. */
  @Override
  public void attachBaseStore(RawUtxoStore baseAlreadyInjected) {}

  /**
   * Hard reset: discard the whole overlay (runs + memtable) and the rollback window, returning the
   * live view to the snapshot {@code base}. Used when a resumed overlay's point cannot be aligned
   * to the chain, so the node rebuilds forward from the snapshot.
   */
  @Override
  public synchronized void reset(LedgerPoint base) {
    try {
      overlay.truncate();
    } catch (IOException e) {
      throw new UncheckedIOException("resetting the UTxO overlay failed", e);
    }
    history.clear();
    pendingSettled = null;
    sinceFlush = 0;
    this.settledPoint = base;
    this.currentPoint = base;
    checkpoint(base);
  }

  private void flushSettled() {
    try {
      overlay.flush(pendingSettled.slot());
      overlay.compactOnce(); // bounded; a background compactor is a later refinement
    } catch (IOException e) {
      throw new UncheckedIOException("flushing the UTxO overlay failed", e);
    }
    settledPoint = pendingSettled;
    checkpoint(settledPoint);
    sinceFlush = 0;
  }

  /** Spend an input: drop an unflushed post-snapshot output if it was one, else tombstone it. */
  private void consume(
      Transaction.Input in,
      long slot,
      Map<Transaction.Input, byte[]> removedCreated,
      List<Transaction.Input> addedSpent) {
    if (overlay.memtableGet(in.txId(), in.index()) instanceof UtxoLookup.Present p) {
      overlay.removeUnflushed(in.txId(), in.index()); // an unflushed create cancels out
      removedCreated.put(in, p.value());
    } else {
      overlay.delete(in.txId(), in.index(), slot); // tombstone a base / flushed-overlay value
      addedSpent.add(in);
    }
  }

  private void create(
      Transaction.Input key, byte[] txOutCbor, long slot, List<Transaction.Input> addedCreated) {
    overlay.put(key.txId(), key.index(), txOutCbor, slot);
    addedCreated.add(key);
  }

  // --------------------------------------------------------- persistence

  /** Write the durable resume point atomically (temp file + rename). */
  private void checkpoint(LedgerPoint point) {
    if (pointFile == null || point == null) {
      return;
    }
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1); // [version, point]
    writePoint(w, point);
    try {
      Path tmp = pointFile.resolveSibling(pointFile.getFileName() + ".tmp");
      Files.write(tmp, w.toByteArray());
      Files.move(
          tmp, pointFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("persisting UTxO resume point " + pointFile + " failed", e);
    }
  }

  /**
   * Reload the durable resume point — where a restart resumes following (the overlay runs match).
   */
  private void loadCheckpoint() {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(Files.readAllBytes(pointFile)));
      r.readArrayHeader();
      r.readUInt(); // version
      LedgerPoint p = readPoint(r);
      settledPoint = p;
      currentPoint = p;
    } catch (IOException e) {
      // a corrupt/unreadable checkpoint just means we resume from the snapshot base
    }
  }

  // --------------------------------------------------------------- internals

  /** Iterate the (Input, MemPack TxOut) entries of the snapshot {@code tables} map, off-heap. */
  private void scanTable(EntryVisitor visitor) {
    try (Arena arena = Arena.ofConfined();
        FileChannel ch = FileChannel.open(tables, StandardOpenOption.READ)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
      CborReader r = new CborReader(seg);
      r.readArrayHeader(); // array(1) wrapping the map
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        byte[] key = r.readByteString().toArray(ValueLayout.JAVA_BYTE); // MemPack TxIn
        MemorySegment value = r.readByteString(); // MemPack TxOut (mmap slice)
        visitor.visit(inputOf(key), value);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("scanning UTxO table " + tables + " failed", e);
    }
  }

  /** Assemble a {@code UTxO} CBOR map {@code { [txid, ix] => txOut }}. */
  private static byte[] encodeUtxoMap(Map<Transaction.Input, byte[]> utxo) {
    CborWriter w = new CborWriter().writeMapHeader(utxo.size());
    utxo.forEach(
        (in, txOut) -> {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index()); // TxIn key
          w.writeEncoded(txOut); // TxOut value (verbatim)
        });
    return w.toByteArray();
  }

  /** A {@code Set TxIn} (optional set tag 258) of {@code [txid, ix]} pairs. */
  private static Set<Transaction.Input> decodeTxInSet(byte[] cbor) {
    Set<Transaction.Input> ins = new HashSet<>();
    if (cbor == null) {
      return ins;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [txid, ix]
      byte[] txid = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      ins.add(new Transaction.Input(txid, r.readUInt()));
    }
    return ins;
  }

  /** A {@code Set Addr} (optional set tag 258) of address byte strings. */
  private static Set<AddrKey> decodeAddressSet(byte[] cbor) {
    Set<AddrKey> addrs = new HashSet<>();
    if (cbor == null) {
      return addrs;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      addrs.add(new AddrKey(r.readByteString().toArray(ValueLayout.JAVA_BYTE)));
    }
    return addrs;
  }

  /**
   * The address of a Conway TxOut: map form {@code {0: addr, …}} or legacy array {@code [addr, …]}.
   */
  private static byte[] addressOfConway(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    if (r.peekMajorType() == 5) { // post-Alonzo map form
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        long key = r.readUInt();
        if (key == 0) {
          return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
        }
        r.skipValue();
      }
      return null;
    }
    r.readArrayHeader(); // legacy [address, value, …]
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static CborWriter writePoint(CborWriter w, LedgerPoint p) {
    return w.writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash());
  }

  private static LedgerPoint readPoint(CborReader r) {
    r.readArrayHeader();
    long slot = r.readUInt();
    return new LedgerPoint(slot, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  /** A MemPack TxIn key: 32-byte tx id followed by the big-endian TxIx. */
  private static Transaction.Input inputOf(byte[] key) {
    return new Transaction.Input(Arrays.copyOf(key, 32), ixOf(key, 32));
  }

  /** An overlay 40-byte key (txId ‖ ix-BE) back to a {@code (txId, ix)} input. */
  private static Transaction.Input inputOfKey(byte[] key) {
    return new Transaction.Input(Arrays.copyOf(key, 32), ixOf(key, 32));
  }

  private static long ixOf(byte[] key, int from) {
    long ix = 0;
    for (int b = from; b < key.length; b++) {
      ix = (ix << 8) | (key[b] & 0xFF);
    }
    return ix;
  }

  /** A byte[] wrapper with value equality, for using raw addresses as set keys. */
  private record AddrKey(byte[] bytes) {
    @Override
    public boolean equals(Object o) {
      return o instanceof AddrKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  @FunctionalInterface
  private interface EntryVisitor {
    void visit(Transaction.Input input, MemorySegment txOutValue);
  }
}
