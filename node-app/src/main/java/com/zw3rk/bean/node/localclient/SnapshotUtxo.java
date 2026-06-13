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
import com.zw3rk.bean.node.BlockSink;
import com.zw3rk.bean.storage.RawUtxoStore;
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
import java.util.concurrent.ConcurrentHashMap;

/**
 * The node's UTxO seen over N2C: the snapshot's UTxO (the immutable UTxO-HD {@code tables} file,
 * scanned off-heap on demand) <b>kept current by the blocks the node follows</b>. {@link BlockSink}
 * applies each followed block — spending consumed inputs and creating new outputs — into a small
 * in-memory overlay; so {@code query utxo} reflects post-snapshot activity (a faucet payment) with
 * no re-snapshot. {@code GetUTxOByTxIn}/{@code GetUTxOByAddress} return the {@code UTxO} a {@code
 * cardano-cli} expects: a CBOR map {@code { [txid, ix] => txOut }}.
 *
 * <p>The base UTxO stays off-heap (mmap, re-encoded per match via {@link MemPackTxOut}); the
 * overlay holds only post-snapshot changes (thousands of entries, not millions): {@code created}
 * outputs (their raw Conway TxOut bytes, straight from the block) and {@code spent} inputs. A
 * bounded undo log reverses the overlay on a rollback (reorg). The follow loop is the sole writer
 * (apply/rollback are serialized); N2C query threads read the concurrent overlay + the immutable
 * table.
 */
public final class SnapshotUtxo implements BlockSink {

  /** The security parameter k — the maximum rollback depth (Praos). */
  private static final int SECURITY_PARAM_K = 2160;

  private final Path tables;
  private final int networkId;
  private final Path overlayFile; // null disables persistence (tests / no snapshot)
  private final LedgerPoint basePoint; // the snapshot point this overlay extends (null if none)

  /** Post-snapshot outputs (txid#ix → raw Conway TxOut CBOR) and spent base/older inputs. */
  private final Map<Transaction.Input, byte[]> created = new ConcurrentHashMap<>();

  private final Set<Transaction.Input> spent = ConcurrentHashMap.newKeySet();

  /** Per-block overlay diffs, newest last, bounded to ~k so settled blocks fall off. */
  private final Deque<BlockDiff> history = new ArrayDeque<>();

  private final int maxHistory;

  /** The chain point the overlay is current at — checkpointed so a restart resumes here. */
  private volatile LedgerPoint currentPoint;

  /**
   * Optional off-heap base index over the same snapshot UTxO (ADR-0010). When attached, a {@code
   * byTxIn} base lookup is an O(log n) binary search instead of an O(n) {@link #scanTable}; the
   * bytes it returns are byte-identical to the scan's (both are {@link MemPackTxOut#toConwayTxOut}
   * output). Null falls back to the table scan. Attach once at startup before serving.
   */
  private volatile RawUtxoStore base;

  private int sincePersist;
  private static final int PERSIST_EVERY = 200; // blocks between overlay checkpoints

  private record BlockDiff(
      LedgerPoint point,
      List<Transaction.Input> addedCreated,
      Map<Transaction.Input, byte[]> removedCreated,
      List<Transaction.Input> addedSpent) {}

  public SnapshotUtxo(Path tables, int networkId) {
    this(tables, networkId, null, null, SECURITY_PARAM_K); // no persistence (tests)
  }

  public SnapshotUtxo(Path tables, int networkId, int maxHistory) {
    this(tables, networkId, null, null, maxHistory);
  }

  /** With persistence: reload any saved overlay built on {@code basePoint} and resume from it. */
  public SnapshotUtxo(Path tables, int networkId, Path overlayFile, LedgerPoint basePoint) {
    this(tables, networkId, overlayFile, basePoint, SECURITY_PARAM_K);
  }

  public SnapshotUtxo(
      Path tables, int networkId, Path overlayFile, LedgerPoint basePoint, int maxHistory) {
    this.tables = tables;
    this.networkId = networkId;
    this.overlayFile = overlayFile;
    this.basePoint = basePoint;
    this.currentPoint = basePoint;
    this.maxHistory = maxHistory;
    if (overlayFile != null && basePoint != null && Files.isRegularFile(overlayFile)) {
      loadOverlay();
    }
  }

  // ------------------------------------------------------------------ serving

  /**
   * {@code GetUTxOByTxIn}: the outputs at the queried inputs ({@code Set TxIn} = {@code [txid,
   * ix]}).
   */
  // synchronized (same monitor as apply/rollbackTo) so a by-txin query is an atomic snapshot of the
  // overlay rather than observing a half-applied block (STOR-4) — e.g. an input recorded spent
  // while
  // its replacement output is not yet created. Bounded by the requested input count (the off-heap
  // base lookup is O(log n) per input), so it does not block block adoption the way a full
  // by-address scan would; that is why byAddress is left unsynchronized (documented below).
  public synchronized byte[] byTxIn(byte[] txInSetCbor) {
    Set<Transaction.Input> wanted = decodeTxInSet(txInSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
    Set<Transaction.Input> fromBase = new HashSet<>();
    for (Transaction.Input w : wanted) {
      byte[] c = created.get(w);
      if (c != null) {
        result.put(w, c); // a post-snapshot output
      } else if (!spent.contains(w)) {
        fromBase.add(w); // possibly a snapshot output (unless spent since)
      }
    }
    if (!fromBase.isEmpty()) {
      RawUtxoStore index = base;
      if (index != null) {
        // O(log n) per input against the off-heap index, instead of an O(n) full table scan.
        for (Transaction.Input w : fromBase) {
          index.get(w.txId(), w.index()).ifPresent(txOut -> result.put(w, txOut));
        }
      } else {
        scanTable(
            (input, value) -> {
              if (fromBase.contains(input)) {
                result.put(input, MemPackTxOut.toConwayTxOut(value, networkId));
              }
            });
      }
    }
    return encodeUtxoMap(result);
  }

  /**
   * A live {@code Map<Input, UtxoEntry>} view over the snapshot base PLUS this overlay's
   * post-snapshot spends/creates — the SAME UTxO set {@link #byTxIn} serves to {@code query utxo}.
   * The mempool validates submitted transactions against it (via {@code setFullValidation}), so a tx
   * spending a post-snapshot UTxO is accepted rather than rejected "input not found" — the submit
   * view must not diverge from the query view. Lookup-only ({@code get}/{@code containsKey});
   * enumeration is unsupported (validation never iterates the whole UTxO).
   */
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
        // Approximate — for logging only; validation uses get/containsKey, not size or enumeration.
        long n = (base != null ? base.size() : 0) + created.size();
        return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("SnapshotUtxo.liveView is lookup-only");
      }
    };
  }

  /**
   * The raw Conway TxOut bytes for an input over the live view — empty if spent or absent. Mirrors
   * {@link #byTxIn}'s lookup for a single input: overlay {@code created} first, then the off-heap
   * base index (O(log n)) when attached, else an O(n) table scan.
   */
  private Optional<byte[]> rawConwayTxOut(Transaction.Input in) {
    if (spent.contains(in)) {
      return Optional.empty();
    }
    byte[] c = created.get(in);
    if (c != null) {
      return Optional.of(c);
    }
    RawUtxoStore index = base;
    if (index != null) {
      return index.get(in.txId(), in.index());
    }
    byte[][] found = {null};
    scanTable(
        (input, value) -> {
          if (found[0] == null && input.equals(in)) {
            found[0] = MemPackTxOut.toConwayTxOut(value, networkId);
          }
        });
    return Optional.ofNullable(found[0]);
  }

  /**
   * {@code GetUTxOByAddress}: the outputs paying any of the queried addresses ({@code Set Addr}).
   *
   * <p><b>Performance:</b> This performs an O(n) full table scan of the snapshot UTxO map (millions
   * of entries). For the Preview network (~12M UTxOs), this is acceptable for a local N2C query but
   * not suitable for high-frequency serving. TODO: Build an address index to enable sub-linear
   * lookup.
   */
  public byte[] byAddress(byte[] addressSetCbor) {
    Set<AddrKey> wanted = decodeAddressSet(addressSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
    // Base snapshot outputs paying these addresses, excluding any spent since the snapshot.
    scanTable(
        (input, value) -> {
          if (!spent.contains(input)
              && wanted.contains(new AddrKey(MemPackTxOut.addressOf(value, networkId)))) {
            result.put(input, MemPackTxOut.toConwayTxOut(value, networkId));
          }
        });
    // Post-snapshot outputs paying these addresses.
    created.forEach(
        (input, txOut) -> {
          byte[] address = addressOfConway(txOut);
          if (address != null && wanted.contains(new AddrKey(address))) {
            result.put(input, txOut);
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
    // Idempotent per point: ignore a block at or before the point we've already applied (e.g. a
    // re-fetch + re-apply after a transient follow failure), so a retry can't double-spend/-create.
    LedgerPoint at = currentPoint;
    if (at != null && point.slot() <= at.slot()) {
      return;
    }
    List<Transaction.Input> addedCreated = new ArrayList<>();
    Map<Transaction.Input, byte[]> removedCreated = new HashMap<>();
    List<Transaction.Input> addedSpent = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      byte[] txId = ConwayTx.txId(bt.bodyBytes());
      if (bt.valid()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          consume(in, removedCreated, addedSpent);
        }
        List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
        for (int i = 0; i < outs.size(); i++) {
          create(new Transaction.Input(txId, i), outs.get(i), addedCreated);
        }
      } else {
        // A phase-2-invalid transaction consumes its collateral and (if present) produces the
        // collateral-return output at index = the number of regular outputs (Babbage rule).
        Transaction.Collateral col = bt.tx().collateral();
        if (col != null && !col.isEmpty()) {
          for (Transaction.Input in : col.inputs()) {
            consume(in, removedCreated, addedSpent);
          }
          byte[] ret = ConwayTx.rawCollateralReturn(bt.bodyBytes());
          if (ret != null) {
            create(new Transaction.Input(txId, bt.tx().outputs().size()), ret, addedCreated);
          }
        }
      }
    }
    history.addLast(new BlockDiff(point, addedCreated, removedCreated, addedSpent));
    while (history.size() > maxHistory) {
      history.removeFirst(); // beyond k — settled, never rolled back
    }
    currentPoint = point;
    if (overlayFile != null && ++sincePersist >= PERSIST_EVERY) {
      writeOverlay(); // periodic checkpoint so a restart resumes near here, not at the snapshot
      sincePersist = 0;
    }
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // Full-point equality with a known guard, mirroring LedgerDb.rollbackTo — a slot-only compare
    // could stop at a same-slot-different-hash block. The target must be the snapshot base or a
    // block
    // in our diff window; a reorg deeper than that window (never in honest Praos, where each slot
    // has
    // one block) is declined rather than rolling back too far (the overlay is a secondary mirror).
    boolean known =
        (basePoint != null && point.equals(basePoint))
            || history.stream().anyMatch(d -> d.point().equals(point));
    if (!known) {
      return;
    }
    while (!history.isEmpty() && !history.peekLast().point().equals(point)) {
      BlockDiff d = history.removeLast();
      for (Transaction.Input k : d.addedCreated()) {
        created.remove(k);
      }
      d.removedCreated().forEach(created::put); // restore outputs that block had spent
      for (Transaction.Input k : d.addedSpent()) {
        spent.remove(k);
      }
    }
    currentPoint = point;
  }

  /** The chain point the overlay is current at — where a restart resumes following. */
  public LedgerPoint currentPoint() {
    return currentPoint;
  }

  /**
   * Attach an off-heap base index over this snapshot's UTxO so {@code byTxIn} base lookups are
   * O(log n) rather than an O(n) table scan. Call once at startup before serving (the follow loop
   * and query threads then read it). The store must have been built from the same {@code tables}.
   */
  public void attachBaseStore(RawUtxoStore base) {
    this.base = base;
  }

  /**
   * The <b>single live UTxO view</b> {@code (TxIn -> UtxoEntry)} the mempool validates against
   * (POOL-1/STOR-1): the off-heap snapshot base kept current by the blocks we follow — a created
   * output (decoded on demand) shadows the base; a spent input is hidden. Because this is the same
   * state {@code query utxo} reads and block adoption mutates, submit-validation, queries, and
   * apply no longer diverge (the historic "submit≠query" bug). Read-only and not iterable (the base
   * is off-heap); reads are concurrent against block application, so a query mid-block may observe
   * an in-progress block (STOR-4, tracked separately). Requires {@link #attachBaseStore} first for
   * the base to be visible.
   */
  public java.util.Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry>
      liveEntryView() {
    return new LiveView();
  }

  private final class LiveView
      extends java.util.AbstractMap<
          Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> {
    @Override
    public com.zw3rk.bean.ledger.conway.UtxoEntry get(Object key) {
      if (!(key instanceof Transaction.Input in) || spent.contains(in)) {
        return null;
      }
      byte[] createdOut = created.get(in);
      if (createdOut != null) {
        return ConwayTx.decodeTxOutEntry(createdOut);
      }
      RawUtxoStore b = base;
      if (b == null) {
        return null; // no base attached (overlay-only) — only post-snapshot outputs are visible
      }
      return b.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry).orElse(null);
    }

    @Override
    public boolean containsKey(Object key) {
      return get(key) != null;
    }

    @Override
    public int size() {
      RawUtxoStore b = base;
      long n = (b == null ? 0 : b.size()) + created.size() - spent.size();
      return n <= 0 ? 0 : (n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n);
    }

    @Override
    public Set<Entry<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry>> entrySet() {
      throw new UnsupportedOperationException("SnapshotUtxo live view is off-heap; not iterable");
    }
  }

  /** Checkpoint the overlay to disk now (call on shutdown). No-op without persistence. */
  public synchronized void persist() {
    if (overlayFile != null) {
      writeOverlay();
    }
  }

  /** Discard the overlay and reset to {@code base} (when a checkpoint can't be reconciled). */
  public synchronized void reset(LedgerPoint base) {
    created.clear();
    spent.clear();
    history.clear();
    currentPoint = base;
  }

  /** Write {@code [version, base, current, created, spent]} atomically (temp file + rename). */
  private void writeOverlay() {
    CborWriter w = new CborWriter().writeArrayHeader(5);
    w.writeUInt(1); // format version
    writePoint(w, basePoint);
    writePoint(w, currentPoint == null ? basePoint : currentPoint);
    w.writeMapHeader(created.size());
    created.forEach((in, out) -> writeInput(w, in).writeBytes(out));
    w.writeArrayHeader(spent.size());
    for (Transaction.Input in : spent) {
      writeInput(w, in);
    }
    try {
      Path tmp = overlayFile.resolveSibling(overlayFile.getFileName() + ".tmp");
      Files.write(tmp, w.toByteArray());
      // STOR-11: fsync the temp file's data before the atomic rename, so a power loss cannot leave
      // a present-but-zero/partial checkpoint (which STOR-8 would then have to discard on restart).
      try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
        ch.force(true);
      }
      Files.move(
          tmp, overlayFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("persisting UTxO overlay " + overlayFile + " failed", e);
    }
  }

  /** Reload a saved overlay iff it was built on our base point (else leave it empty). */
  private void loadOverlay() {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(Files.readAllBytes(overlayFile)));
      r.readArrayHeader(); // [version, base, current, created, spent]
      r.readUInt(); // version
      LedgerPoint base = readPoint(r);
      LedgerPoint current = readPoint(r);
      if (!base.equals(basePoint)) {
        return; // a different snapshot (full point, not slot-only) — ignore, rebuild from basePoint
      }
      long n = r.readMapHeader();
      for (long i = 0; i < n; i++) {
        Transaction.Input in = readInput(r);
        created.put(in, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      }
      long s = r.readArrayHeader();
      for (long i = 0; i < s; i++) {
        spent.add(readInput(r));
      }
      currentPoint = current;
    } catch (IOException | RuntimeException e) {
      // STOR-8: a corrupt/unreadable checkpoint (truncated bytes → IOException, or garbled CBOR →
      // CborException/RuntimeException from a crash mid-write) must NOT crash startup — discard any
      // partial state and rebuild the overlay from the snapshot base. (Previously only IOException
      // was caught, so a torn-but-readable file threw past the constructor and aborted the node.)
      created.clear();
      spent.clear();
      currentPoint = basePoint;
    }
  }

  private static CborWriter writePoint(CborWriter w, LedgerPoint p) {
    return w.writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash());
  }

  private static LedgerPoint readPoint(CborReader r) {
    r.readArrayHeader();
    long slot = r.readUInt();
    return new LedgerPoint(slot, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  private static CborWriter writeInput(CborWriter w, Transaction.Input in) {
    return w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
  }

  private static Transaction.Input readInput(CborReader r) {
    r.readArrayHeader();
    byte[] txid = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new Transaction.Input(txid, r.readUInt());
  }

  /** Spend an input: drop a post-snapshot output if it was one, else mark a base input spent. */
  private void consume(
      Transaction.Input in,
      Map<Transaction.Input, byte[]> removedCreated,
      List<Transaction.Input> addedSpent) {
    byte[] prior = created.remove(in);
    if (prior != null) {
      removedCreated.put(in, prior);
    } else if (spent.add(in)) {
      addedSpent.add(in);
    }
  }

  private void create(
      Transaction.Input key, byte[] txOutCbor, List<Transaction.Input> addedCreated) {
    created.put(key, txOutCbor);
    addedCreated.add(key);
    spent.remove(key); // a fresh output is, by construction, unspent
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

  private static Transaction.Input inputOf(byte[] key) {
    return new Transaction.Input(Arrays.copyOf(key, 32), ixOf(key));
  }

  /** The big-endian TxIx packed after the 32-byte tx id in a MemPack TxIn key. */
  private static long ixOf(byte[] key) {
    long ix = 0;
    for (int b = 32; b < key.length; b++) {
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
