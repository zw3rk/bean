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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The deep dry-run validator's <b>live ledger state</b> (ADR-0025, foundation #86): a real,
 * resolvable UTxO + the current protocol parameters at the chain tip, against which a captured
 * transaction is judged by the full Conway rules.
 *
 * <p>The UTxO is a single {@link LsmUtxoStore} holding <em>Conway TxOut bytes</em> end-to-end — its
 * oldest run is bootstrapped from a Mithril snapshot ({@link SnapshotUtxoScan}) and post-snapshot
 * activity (the winning chain's creates/spends) lands in the memtable + newer runs, so the heap
 * stays bounded to the volatile window however long it runs (ADR-0022). A lookup ({@link #resolve})
 * is therefore overlay-first-then-base for free — the store merges its layers — and the bytes it
 * returns decode uniformly via {@link ConwayTx#decodeTxOutEntry}, whether they came from the
 * snapshot (re-encoded MemPack→Conway at scan time) or a followed block (raw outputs).
 *
 * <p><b>Quarantine (ADR-0025).</b> This view is read-only with respect to the network: it is fed by
 * the captured/winning-chain feed and never admits, diffuses, or forges anything. {@link
 * #applyBlock} mirrors the node's canonical {@code SnapshotUtxo} application (spend inputs, create
 * outputs; a phase-2-invalid tx consumes its collateral and emits its collateral return) so the
 * evolved set matches the node's — the cross-check oracle (#76) is the standing guard against
 * divergence.
 *
 * <p><b>Threading.</b> Single-writer: {@link #applyBlock} is the sole mutator (serialized here),
 * matching {@link LsmUtxoStore}'s contract. The validator applies a block then validates against
 * the resulting tip on the same thread, so reads never race a half-applied block.
 */
public final class LiveLedgerState implements AutoCloseable {

  /** The Praos security parameter k — the maximum rollback depth (the undo-journal depth). */
  static final int SECURITY_PARAM_K = 2160;

  private static final int DEFAULT_FLUSH_EVERY = 200; // blocks between settled-prefix flushes

  private final LsmUtxoStore utxo;
  private volatile ActiveProtocolParams pparams; // atomically re-pinned on a ParameterChange (§3b)
  private final LedgerPoint basePoint; // the snapshot point — the rollback floor
  private final int maxHistory; // bounded undo-journal depth (≥ k)
  private final int flushEvery;
  private LedgerPoint tip; // the chain point this UTxO is current at (may be the snapshot point)

  // Bounded per-block undo journal (newest last) — reverses the overlay on a rollback (reorg).
  // Mirrors node-app's SnapshotUtxoLsm: a block ≥ maxHistory deep falls out (settled) and becomes a
  // flush candidate, so the journal stays bounded and the k-window stays in the (rollback-able)
  // memtable.
  private final Deque<BlockDiff> history = new ArrayDeque<>();
  private LedgerPoint pendingSettled; // oldest block that fell out of the window — safe to flush
  private int sinceFlush;
  private Path checkpointFile; // §5b: persists the durable (flushed) resume point; null = no resume

  /** Immutable raw-CBOR/hash pair used by one validation request. */
  record ProtocolParamsSnapshot(byte[] cbor, String hash) {
    public ProtocolParamsSnapshot {
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
      hash = Objects.requireNonNull(hash, "hash");
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }
  }

  /** Decoded and externally attributable forms swapped as one volatile value. */
  private record ActiveProtocolParams(ProtocolParams decoded, ProtocolParamsSnapshot attributable) {
    private ActiveProtocolParams {
      Objects.requireNonNull(decoded, "decoded");
      Objects.requireNonNull(attributable, "attributable");
    }
  }

  /** One block's overlay diff — the inverse ops a rollback replays (mirrors SnapshotUtxoLsm). */
  private static final class BlockDiff {
    final LedgerPoint point;
    final List<Transaction.Input> addedCreated = new ArrayList<>(); // outputs to remove on undo
    final Map<Transaction.Input, byte[]> removedCreated =
        new HashMap<>(); // in-window spends to restore
    final List<Transaction.Input> addedSpent =
        new ArrayList<>(); // base/flushed spends to un-tombstone

    BlockDiff(LedgerPoint point) {
      this.point = point;
    }
  }

  /**
   * Wrap an already-bootstrapped UTxO store + protocol parameters. The store's oldest run is the
   * snapshot; {@code basePoint} is the snapshot's chain point (the tip until blocks are applied).
   * The injectable form is what {@link SnapshotUtxoScan}-based bootstrap and the unit tests share.
   *
   * @param utxo the off-heap UTxO (Conway TxOut bytes), owned by this state and closed by {@link
   *     #close()}
   * @param pparams the deployed protocol parameters at the tip
   * @param pparamsRaw the on-chain pparams CBOR the {@link #protocolParamsHash()} is taken over
   *     (the bytes a verdict row records, so a reject is attributable to an exact parameter set)
   * @param basePoint the chain point the UTxO is current at, or {@code null} at origin
   */
  public LiveLedgerState(
      LsmUtxoStore utxo, ProtocolParams pparams, byte[] pparamsRaw, LedgerPoint basePoint) {
    this(utxo, pparams, pparamsRaw, basePoint, SECURITY_PARAM_K, DEFAULT_FLUSH_EVERY);
  }

  /**
   * As above with an explicit journal depth + flush cadence (tests exercise the flush/rollback
   * edge).
   */
  LiveLedgerState(
      LsmUtxoStore utxo,
      ProtocolParams pparams,
      byte[] pparamsRaw,
      LedgerPoint basePoint,
      int maxHistory,
      int flushEvery) {
    this.utxo = utxo;
    this.pparams = activeProtocolParams(pparams, pparamsRaw);
    this.basePoint = basePoint;
    this.tip = basePoint;
    this.maxHistory = maxHistory;
    this.flushEvery = flushEvery;
  }

  /**
   * Bootstrap a live state from a node ledger snapshot directory (its {@code state} file + UTxO
   * {@code tables}). The UTxO is scanned off-heap into a fresh {@link LsmUtxoStore} under {@code
   * lsmDir} ({@link SnapshotUtxoScan}); the protocol parameters + their raw CBOR (for the verdict
   * hash) and the chain point come from the snapshot state ({@link SnapshotLoader}). The snapshot
   * is the one a co-located bean node produced and already verified (ADR-0013/0014); this side-car
   * does not re-verify it.
   *
   * @param snapshotDir the snapshot directory ({@code state} + {@code tables}/{@code tables/tvar})
   * @param networkId 0 testnet / 1 mainnet (to reconstruct compact ada-only addresses)
   * @param lsmDir a fresh working directory for the off-heap UTxO store
   */
  public static LiveLedgerState bootstrap(Path snapshotDir, int networkId, Path lsmDir)
      throws IOException {
    Path stateFile = snapshotDir.resolve("state");
    if (!Files.isRegularFile(stateFile)) {
      throw new NoSuchFileException("no snapshot state file at " + stateFile);
    }
    byte[] stateBytes = Files.readAllBytes(stateFile);
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes); // null at origin
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
    byte[] pparamsRaw = SnapshotLoader.rawProtocolParams(stateBytes);
    Path tables = resolveTables(snapshotDir);
    long baseSlot = point != null ? point.slot() : 0;
    LsmUtxoStore utxo = SnapshotUtxoScan.bootstrap(tables, networkId, lsmDir, baseSlot);
    return new LiveLedgerState(utxo, pparams, pparamsRaw, point);
  }

  /**
   * Reopen a previously-persisted UTxO at its durable resume point (§5b) — no snapshot re-scan. The
   * LSM at {@code lsmDir} holds everything flushed up to {@code resumePoint} (the last checkpoint);
   * the caller re-applies the chain after it. pparams come from the snapshot {@code state} as
   * usual.
   */
  public static LiveLedgerState reopen(
      Path lsmDir, ProtocolParams pparams, byte[] pparamsRaw, LedgerPoint resumePoint)
      throws IOException {
    LsmUtxoStore utxo = LsmUtxoStore.open(lsmDir, BloomFilter.DEFAULT_BITS_PER_KEY);
    return new LiveLedgerState(utxo, pparams, pparamsRaw, resumePoint);
  }

  /**
   * The durable resume point a prior run persisted to {@code checkpointFile}, if readable (§5b).
   */
  public static Optional<LedgerPoint> readCheckpoint(Path checkpointFile) {
    if (checkpointFile == null || !Files.isRegularFile(checkpointFile)) {
      return Optional.empty();
    }
    try {
      String[] parts = Files.readString(checkpointFile, StandardCharsets.UTF_8).trim().split(" ");
      if (parts.length != 2) {
        return Optional.empty();
      }
      return Optional.of(
          new LedgerPoint(Long.parseLong(parts[0]), HexFormat.of().parseHex(parts[1])));
    } catch (IOException | RuntimeException corrupt) {
      return Optional.empty(); // unreadable → fall back to a full bootstrap (correct, just slower)
    }
  }

  /**
   * Persist the durable resume point to {@code file} on each flush, so a restart can {@link
   * #reopen}.
   */
  public LiveLedgerState checkpointTo(Path file) {
    this.checkpointFile = file;
    return this;
  }

  /**
   * Resolve the snapshot's UTxO tables file: {@code tables/tvar} (UTxO-HD) or a flat {@code
   * tables}.
   */
  private static Path resolveTables(Path snapshotDir) throws IOException {
    Path tvar = snapshotDir.resolve("tables").resolve("tvar");
    if (Files.isRegularFile(tvar)) {
      return tvar;
    }
    Path flat = snapshotDir.resolve("tables");
    if (Files.isRegularFile(flat)) {
      return flat;
    }
    throw new NoSuchFileException(
        "no UTxO tables file under " + snapshotDir + " (expected tables/tvar or tables)");
  }

  // ------------------------------------------------------------------ resolve

  /**
   * Resolve an input to its unspent output, or empty if it is spent or was never in the captured
   * window. Empty does <em>not</em> distinguish "spent" from "unknown" — both mean the input does
   * not resolve <em>at this tip</em>, which is exactly the phase-1 "input not found" signal.
   */
  public Optional<UtxoEntry> resolve(Transaction.Input in) {
    return utxo.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry);
  }

  /**
   * Resolve an input through the provider facade as exact Conway TxOut CBOR. The store result is
   * copied before it crosses the state boundary, so a validator cannot mutate the live view.
   */
  Optional<byte[]> resolveRaw(LedgerDryRun.InputRef in) {
    Objects.requireNonNull(in, "in");
    byte[] transactionId = in.transactionId();
    return utxo.get(transactionId, in.index()).map(bytes -> bytes.clone());
  }

  /**
   * Resolve a set of inputs to a {@code Map<Input, UtxoEntry>} of those that resolve — the exact
   * shape {@link com.zw3rk.bean.ledger.conway.LedgerValidator} / {@code Phase2Validator}
   * consume. Inputs that do not resolve are simply absent from the map (the caller treats a missing
   * input as a reject-at-tip).
   */
  public Map<Transaction.Input, UtxoEntry> resolveInputs(Collection<Transaction.Input> inputs) {
    Map<Transaction.Input, UtxoEntry> resolved = new LinkedHashMap<>(inputs.size());
    for (Transaction.Input in : inputs) {
      resolve(in).ifPresent(e -> resolved.put(in, e));
    }
    return resolved;
  }

  /** The deployed protocol parameters at the current tip. */
  public ProtocolParams protocolParams() {
    return pparams.decoded();
  }

  /**
   * Re-pin the protocol parameters (§3b) — e.g. after a governance {@code ParameterChange} is
   * enacted at an epoch boundary. The dry-run does not re-implement Conway governance ratification
   * (that is the node's job); the orchestrator refreshes pparams from the node-produced snapshot's
   * {@code state} (which already reflects the enacted change) and calls this. Updates {@link
   * #protocolParams()} and the {@link #protocolParamsHash()} so subsequent verdicts (and their
   * rows) are judged under — and attributable to — the current parameter set.
   */
  public void repin(ProtocolParams pparams, byte[] pparamsRaw) {
    this.pparams = activeProtocolParams(pparams, pparamsRaw);
  }

  /** The exact active protocol-parameter CBOR and its hash, read from one atomic snapshot. */
  ProtocolParamsSnapshot protocolParamsSnapshot() {
    return pparams.attributable();
  }

  /**
   * Blake2b-256 (lowercase hex) of the on-chain protocol-params CBOR — the verdict's pparams tag.
   */
  public String protocolParamsHash() {
    return pparams.attributable().hash();
  }

  private static ActiveProtocolParams activeProtocolParams(
      ProtocolParams decoded, byte[] pparamsRaw) {
    byte[] raw = Objects.requireNonNull(pparamsRaw, "pparamsRaw").clone();
    String hash = HexFormat.of().formatHex(Blake2b.hash256(raw));
    return new ActiveProtocolParams(decoded, new ProtocolParamsSnapshot(raw, hash));
  }

  /** The chain point the UTxO is current at, or empty at origin. */
  public Optional<LedgerPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /** The snapshot point the UTxO was bootstrapped at (the rollback floor), or empty at origin. */
  public Optional<LedgerPoint> basePoint() {
    return Optional.ofNullable(basePoint);
  }

  /**
   * The deepest <em>settled</em> (reorg-proof) point: the most recent block evicted from the k-deep
   * undo window, or the snapshot base if none has fallen out yet. A verdict made against a tip at
   * or below this point cannot flip on a rollback (no in-window reorg can reach it).
   */
  public Optional<LedgerPoint> settledTip() {
    return Optional.ofNullable(pendingSettled != null ? pendingSettled : basePoint);
  }

  // ------------------------------------------------------- block application

  /**
   * Evolve the UTxO by a followed winning-chain block (raw block bytes). Conway-only; non-Conway
   * blocks are ignored. Idempotent per chain point: a block at or before the current tip is a
   * no-op, so a re-delivery after a transient follow failure cannot double-spend / double-create.
   */
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    if (!view.isConway()) {
      return; // we evolve only the Conway tip
    }
    if (tip != null && point.slot() <= tip.slot()) {
      return; // already applied this (or a later) point — idempotent
    }
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    BlockDiff diff = new BlockDiff(point); // record the inverse ops so a reorg can undo this block
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      applyTxInto(bt.bodyBytes(), bt.valid(), point.slot(), diff);
    }
    history.addLast(diff);
    while (history.size() > maxHistory) {
      pendingSettled = history.removeFirst().point; // ≥ k deep — settled, safe to flush
    }
    tip = point;
    if (++sinceFlush >= flushEvery && pendingSettled != null) {
      flushSettled(pendingSettled.slot());
      writeCheckpoint(pendingSettled); // §5b: the durable resume point (everything ≤ it is on disk)
      sinceFlush = 0;
    }
  }

  /**
   * Evolve the UTxO by a followed block, deriving its chain point from the block header (the
   * convenience the live feed uses, where the block carries its own point). Conway-only.
   */
  public synchronized void applyBlock(byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    if (!view.isConway()) {
      return;
    }
    applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), rawBlock);
  }

  /**
   * Evolve the UTxO by a single transaction's raw body (spend inputs, create outputs; a
   * phase-2-invalid tx consumes its collateral and emits its collateral return at index = the
   * number of regular outputs — the Babbage rule). Does <em>not</em> move the tip or record an undo
   * diff — the forward-only primitive the #76 oracle uses for per-tx validate-then-apply replay
   * (settled history, no rollback), where a later tx in a block can spend an earlier one's output.
   * The live feed uses {@link #applyBlock} (journaled, rollback-able) instead.
   */
  public synchronized void applyTx(byte[] rawBody, boolean valid, long slot) {
    applyTxInto(rawBody, valid, slot, null);
  }

  /** Apply one tx, recording the inverse ops into {@code diff} when non-null (for rollback). */
  private void applyTxInto(byte[] rawBody, boolean valid, long slot, BlockDiff diff) {
    byte[] txId = ConwayTx.txId(rawBody);
    Transaction tx = ConwayTx.decodeBody(rawBody);
    if (valid) {
      for (Transaction.Input in : tx.inputs()) {
        consume(in, slot, diff);
      }
      List<byte[]> outs = ConwayTx.rawOutputs(rawBody);
      for (int i = 0; i < outs.size(); i++) {
        create(new Transaction.Input(txId, i), outs.get(i), slot, diff);
      }
    } else {
      Transaction.Collateral col = tx.collateral();
      if (col != null && !col.isEmpty()) {
        for (Transaction.Input in : col.inputs()) {
          consume(in, slot, diff);
        }
        byte[] ret = ConwayTx.rawCollateralReturn(rawBody);
        if (ret != null) {
          create(new Transaction.Input(txId, tx.outputs().size()), ret, slot, diff);
        }
      }
    }
  }

  /** Spend an input: drop an unflushed in-window create if it was one, else tombstone it. */
  private void consume(Transaction.Input in, long slot, BlockDiff diff) {
    if (utxo.memtableGet(in.txId(), in.index()) instanceof UtxoLookup.Present p) {
      utxo.removeUnflushed(in.txId(), in.index()); // an unflushed create cancels out
      if (diff != null) {
        diff.removedCreated.put(in, p.value()); // … restored on rollback
      }
    } else {
      utxo.delete(in.txId(), in.index(), slot); // tombstone a base / flushed value
      if (diff != null) {
        diff.addedSpent.add(in); // … un-tombstoned on rollback
      }
    }
  }

  private void create(Transaction.Input key, byte[] txOutCbor, long slot, BlockDiff diff) {
    utxo.put(key.txId(), key.index(), txOutCbor, slot);
    if (diff != null) {
      diff.addedCreated.add(key); // … removed on rollback
    }
  }

  /**
   * Roll the UTxO back to {@code point} (a reorg): undo every block applied after it, in reverse.
   * {@code point} must be the snapshot base or a block still within the undo window; a request
   * deeper than the window is a no-op (in honest Praos a reorg never exceeds k — the caller is the
   * authority). Replays each {@link BlockDiff}'s inverse: remove created outputs, restore in-window
   * spends, and un-tombstone base spends.
   */
  public synchronized void rollbackTo(LedgerPoint point) {
    boolean known =
        (basePoint != null && point.equals(basePoint))
            || history.stream().anyMatch(d -> d.point.equals(point));
    if (!known) {
      return; // deeper than our window — never in honest Praos; caller's chain DB is authority
    }
    while (!history.isEmpty() && !history.peekLast().point.equals(point)) {
      BlockDiff d = history.removeLast();
      for (Transaction.Input k : d.addedCreated) {
        utxo.removeUnflushed(k.txId(), k.index()); // undo a create
      }
      d.removedCreated.forEach(
          (k, v) -> utxo.put(k.txId(), k.index(), v, d.point.slot())); // restore an in-window spend
      for (Transaction.Input k : d.addedSpent) {
        utxo.removeUnflushed(k.txId(), k.index()); // undo a base spend (remove the tombstone)
      }
    }
    tip = point;
  }

  /** Advance the tip forward to {@code point} (a no-op if it is not strictly ahead). */
  public synchronized void advanceTip(LedgerPoint point) {
    if (tip == null || point.slot() > tip.slot()) {
      tip = point;
    }
  }

  /**
   * Flush the settled prefix (entries at or below {@code settledSlot}) of the memtable into a run,
   * bounding the heap. Only entries the k-window has passed are flushed, so anything still
   * rollback-able stays in the memtable. The forward-only replay path (#76 oracle) calls this
   * directly to bound memory over a long soak; the live {@link #applyBlock} calls it on its
   * cadence.
   */
  public synchronized void flushSettled(long settledSlot) {
    try {
      utxo.flush(settledSlot);
      utxo.compactOnce();
    } catch (IOException e) {
      throw new UncheckedIOException("flushing the dry-run UTxO failed", e);
    }
  }

  /**
   * Atomically persist the durable resume point (§5b). Best-effort — a miss just means a colder
   * resume.
   */
  private void writeCheckpoint(LedgerPoint point) {
    if (checkpointFile == null) {
      return;
    }
    try {
      Path tmp = checkpointFile.resolveSibling(checkpointFile.getFileName() + ".tmp");
      Files.writeString(
          tmp, point.slot() + " " + HexFormat.of().formatHex(point.hash()), StandardCharsets.UTF_8);
      Files.move(
          tmp, checkpointFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException best) {
      // a missed checkpoint just means the next restart falls back to a full snapshot re-scan
    }
  }

  @Override
  public void close() throws IOException {
    utxo.close();
  }
}
