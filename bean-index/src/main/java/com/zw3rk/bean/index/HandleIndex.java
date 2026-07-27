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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A rollback-aware, <b>historical</b> ADA Handle ({@code $handle}) → address index (Workstream F).
 * {@link HandleResolver} answers "who holds {@code $x} <em>now</em>"; this adds the time dimension
 * — "who held {@code $x} at slot S" ({@link #resolveAt}) and a handle's full ownership timeline
 * ({@link #historyOf}). It folds the same blocks as {@link InMemoryIndex} / {@link
 * LedgerProjection}, decoupled from the follow loop, with the same inverse-op {@code Undo} journal
 * for rollback.
 *
 * <p><b>Granularity.</b> Resolution is <b>block / slot</b> granular: per block, a handle's holder
 * is the address of the <em>last</em> output (in block transaction order) that carries the handle
 * NFT — the block-end holder. The precise unspent holder at the tip is {@link HandleResolver}'s job
 * (over {@link InMemoryIndex}); this index records the per-block ownership changes for
 * point-in-time lookups. Classic (CIP-25) and CIP-68 (222) encodings of the same name are tracked
 * together (keyed by {@link AdaHandle#handleName}).
 */
public final class HandleIndex {

  /** A handle's holder became {@code address} at {@code slot}. */
  public record Move(byte[] address, long slot) {
    public Move {
      address = address.clone();
    }

    /** The holder address. <b>Returns a copy.</b> */
    @Override
    public byte[] address() {
      return address.clone();
    }
  }

  /** Settled export state. Rollback undo entries are intentionally not part of the snapshot. */
  public record Snapshot(List<byte[]> policies, IndexPoint tip, Map<String, List<Move>> history) {
    public Snapshot {
      Objects.requireNonNull(policies, "policies");
      Objects.requireNonNull(history, "history");
      policies = policies.stream().map(byte[]::clone).toList();
      Map<String, List<Move>> copy = new LinkedHashMap<>();
      history.forEach(
          (handle, moves) -> copy.put(AdaHandle.normalize(handle), List.copyOf(moves)));
      history = Collections.unmodifiableMap(copy);
    }

    @Override
    public List<byte[]> policies() {
      return policies.stream().map(byte[]::clone).toList();
    }
  }

  private final List<byte[]> policies; // every handle minting policy this index recognises
  private final int maxRollbackDepth;
  private final Map<String, byte[]> holder = new HashMap<>(); // handle -> current holder address
  private final Map<String, List<Move>> history =
      new HashMap<>(); // handle -> moves (slot-ascending)
  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private IndexPoint tip;

  /** All known ADA Handle policies (original + DeMi; network-agnostic), default rollback depth. */
  public HandleIndex() {
    this(AdaHandle.allPolicies());
  }

  /** A single handle policy (convenience). */
  public HandleIndex(byte[] handlePolicy) {
    this(List.of(handlePolicy));
  }

  public HandleIndex(byte[] handlePolicy, int maxRollbackDepth) {
    this(List.of(handlePolicy), maxRollbackDepth);
  }

  public HandleIndex(List<byte[]> handlePolicies) {
    this(handlePolicies, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public HandleIndex(List<byte[]> handlePolicies, int maxRollbackDepth) {
    Objects.requireNonNull(handlePolicies, "handlePolicies");
    if (handlePolicies.isEmpty()) {
      throw new IllegalArgumentException("at least one handle policy is required");
    }
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.policies = handlePolicies.stream().map(byte[]::clone).toList();
    this.maxRollbackDepth = maxRollbackDepth;
  }

  /** Whether {@code asset} is a handle under any of this index's policies. */
  private boolean isHandleAsset(AssetId asset) {
    for (byte[] p : policies) {
      if (AdaHandle.isHandle(asset, p)) {
        return true;
      }
    }
    return false;
  }

  // ================================ ingest ======================================================

  /**
   * Seed the current handle→holder map from a node-snapshot's UTxO {@link Match}es (e.g. after
   * {@link SnapshotBootstrap}) as a settled prefix: each handle a match carries is held by that
   * match's address, with one baseline {@link Move} at the snapshot slot so {@link #resolveAt}
   * works from there forward (pre-snapshot moves are unknowable from a UTxO snapshot). No undo log
   * is created — a later {@link #apply} appends on top; a rollback into the seeded prefix is
   * refused. Without this, handle resolution after a snapshot bootstrap is blind to every existing
   * handle until it next moves. Pass the snapshot's handle-policy matches (the union of {@code
   * index.matchesByPolicy(p)} for each {@code p} in {@link #policies()}).
   */
  public void seedFromSnapshot(Iterable<Match> snapshotMatches, IndexPoint snapshotTip) {
    Objects.requireNonNull(snapshotTip, "snapshotTip");
    long slot = snapshotTip.slot();
    for (Match m : snapshotMatches) {
      byte[] address = m.address();
      for (AssetId asset : m.assets().quantities().keySet()) {
        if (isHandleAsset(asset)) {
          String handle = AdaHandle.handleName(asset.assetName());
          holder.put(handle, address.clone());
          history.computeIfAbsent(handle, k -> new ArrayList<>()).add(new Move(address, slot));
        }
      }
    }
    this.tip = snapshotTip;
  }

  /** Fold one block's handle ownership changes (valid transactions only). */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    long slot = block.point().slot();

    // The block-end holder of each handle touched here: last output (in block order) wins.
    Map<String, byte[]> blockHolder = new LinkedHashMap<>();
    for (BlockTransaction btx : block.transactions()) {
      LedgerIndexingProjection.IndexingView projected =
          LedgerIndexingProjection.fromBlockTransaction(btx);
      if (!projected.transaction().phase2Valid()) {
        continue; // phase-2-failed txs create only collateral
      }
      for (LedgerIndexingProjection.CreatedOutput created :
          projected.effects().createdOutputs()) {
        LedgerIndexingProjection.Output output = created.output();
        for (AssetId asset :
            LedgerValueAdapter.multiAsset(output.value()).quantities().keySet()) {
          if (isHandleAsset(asset)) {
            blockHolder.put(AdaHandle.handleName(asset.assetName()), output.address());
          }
        }
      }
    }

    Undo undo = new Undo(tip);
    blockHolder.forEach(
        (handle, address) -> {
          byte[] previous = holder.get(handle);
          if (Arrays.equals(previous, address)) {
            return; // re-output to the same holder — not a move
          }
          holder.put(handle, address.clone());
          List<Move> moves = history.computeIfAbsent(handle, k -> new ArrayList<>());
          moves.add(new Move(address, slot));
          undo.add(
              () -> {
                moves.remove(moves.size() - 1);
                if (moves.isEmpty()) {
                  history.remove(handle);
                }
                if (previous == null) {
                  holder.remove(handle);
                } else {
                  holder.put(handle, previous);
                }
              });
        });

    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  // ================================ rollback ====================================================

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      undoLog.removeLast().undoAll();
    }
    tip = null;
  }

  // ================================ queries =====================================================

  /** This index's handle minting-policy ids. <b>Returns fresh copies.</b> */
  public List<byte[]> policies() {
    return policies.stream().map(byte[]::clone).toList();
  }

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /**
   * Export a settled baseline snapshot. The undo log is deliberately excluded; live rollback
   * history starts fresh after {@link #restore(Snapshot)}.
   */
  public Snapshot snapshot() {
    Map<String, List<Move>> copy = new LinkedHashMap<>();
    history.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> copy.put(e.getKey(), List.copyOf(e.getValue())));
    return new Snapshot(policies(), tip, copy);
  }

  /** Restore a settled baseline snapshot and clear the live rollback journal. */
  public void restore(Snapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    if (!samePolicies(snapshot.policies(), policies)) {
      throw new IllegalArgumentException("handle snapshot policies do not match this index");
    }
    holder.clear();
    history.clear();
    snapshot.history().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            e -> {
              if (e.getValue().isEmpty()) {
                return;
              }
              List<Move> moves = new ArrayList<>(e.getValue());
              history.put(e.getKey(), moves);
              holder.put(e.getKey(), moves.get(moves.size() - 1).address());
            });
    undoLog.clear();
    tip = snapshot.tip();
  }

  /** The address that held {@code handle} at {@code slot} (the latest move at or before it). */
  public Optional<byte[]> resolveAt(String handle, long slot) {
    List<Move> moves = history.get(AdaHandle.normalize(handle));
    if (moves == null) {
      return Optional.empty();
    }
    byte[] address = null;
    for (Move m : moves) { // slot-ascending
      if (m.slot() <= slot) {
        address = m.address();
      } else {
        break;
      }
    }
    return Optional.ofNullable(address);
  }

  /** The current holder of {@code handle}, if any. Returns a copy. */
  public Optional<byte[]> resolveCurrent(String handle) {
    byte[] address = holder.get(AdaHandle.normalize(handle));
    return address == null ? Optional.empty() : Optional.of(address.clone());
  }

  /** {@code handle}'s ownership timeline (slot-ascending). Empty when unknown. */
  public List<Move> historyOf(String handle) {
    List<Move> moves = history.get(AdaHandle.normalize(handle));
    return moves == null ? List.of() : List.copyOf(moves);
  }

  /** The number of distinct handles tracked. */
  public int handleCount() {
    return holder.size();
  }

  private static boolean samePolicies(List<byte[]> a, List<byte[]> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  /** A block's inverse-op journal + the tip to restore. */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final Deque<Runnable> inverse = new ArrayDeque<>();

    Undo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      inverse.push(r);
    }

    void undoAll() {
      while (!inverse.isEmpty()) {
        inverse.pop().run();
      }
    }
  }
}
