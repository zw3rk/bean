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
package com.zw3rk.bean.storage;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link ChainDb}'s <em>volatile fragment</em>: the ≤{@code k} most-recent, still-rollback-able
 * blocks, held as one linear chain with the two lookup indices the serve path needs, plus the
 * lock-free tip snapshot readers observe it through.
 *
 * <p><b>Why this is a type and not three fields.</b> The fragment's correctness rests on its three
 * backing structures agreeing: a block is in the ordered deque <em>iff</em> it is in both indices.
 * In {@code ChainDb} that agreement was maintained by convention at six separate call sites
 * (append, settle removal, rollback trim, rollback clear, failed-switch restore, sidecar reload),
 * each spelling out the same trio of statements; a seventh that forgot one would leave a reader
 * able to resolve a block by hash that {@code atNumber} could not find. Here the trio is
 * unreachable from outside: the only mutators are {@link #append}, {@link #removeSettledFront},
 * {@link #truncateAfter} and {@link #clear}, and each moves all three together.
 *
 * <p><b>The published view (the {@code LsmUtxoStore} run-list pattern).</b> The fragment's
 * aggregate shape — front, tip, length — is published as an immutable {@link View} swapped
 * atomically into an {@link AtomicReference}, exactly as {@code LsmUtxoStore} publishes its
 * immutable run list. {@link ChainDb#tip()} reads it with no lock: the forge path, the late-forge
 * spin and every fork-choice comparison ask for the tip constantly, and a monitor read there queues
 * them behind block adoption and the settler for no benefit — the tip moves again the instant the
 * monitor is released, so blocking never bought a fresher answer, only contention.
 *
 * <p><b>The bulk barrier — a reorg publishes once.</b> A fork switch is a rollback followed by N
 * appends. Applied naively that would publish N+1 views, so a lock-free tip reader could observe
 * the chain part-way through a reorg — a state that never existed as a chain the node had selected.
 * {@link #beginBulk}/{@link #endBulk} suppress publication for the duration, so the whole switch
 * becomes ONE swap: a reader sees the pre-switch chain or the post-switch chain and nothing
 * between. This is the property that used to hold only <em>incidentally</em>, because every reader
 * happened to take the same monitor the switch held; it is now a property of the type, and it
 * survives readers that do not take the monitor.
 *
 * <p><b>Threading.</b> {@link #view()} is safe from any thread and takes no lock. Everything else —
 * every mutator, the two index probes, and the ordered-scan accessors — requires the caller to hold
 * {@link ChainDb}'s instance monitor, which is also what keeps a composite reader such as {@code
 * ChainDb.size()} atomic against the settler. The index probes deliberately stay monitor-guarded: a
 * concurrent index would resolve a single key atomically but would expose the half-applied reorg
 * the barrier exists to hide.
 */
final class VolatileFragment {

  /**
   * An immutable snapshot of the fragment's aggregate shape, swapped in atomically. {@code front}
   * is the oldest retained volatile block (the settler's next candidate), {@code tip} the newest
   * (the chain tip when non-null), {@code size} the block count; all three describe the
   * <em>same</em> instant, so a reader can never pair a fresh tip with a stale length. Both blocks
   * are {@code null} exactly when {@code size == 0}.
   */
  record View(StoredBlock front, StoredBlock tip, int size) {

    static final View EMPTY = new View(null, null, 0);

    boolean isEmpty() {
      return size == 0;
    }
  }

  // Chain order, oldest-first. Mutated and scanned only under ChainDb's monitor.
  private final Deque<StoredBlock> blocks = new ArrayDeque<>();

  // Keyed by HashKey (content-addressed over the raw hash bytes), not a hex String, so a
  // volatile-fragment lookup allocates only a tiny wrapper per probe instead of a 64-char String
  // (PERF-11) — several per adopted block on the follow/serve hot paths. The key BORROWS the hash
  // array rather than cloning it, which is sound because every hash keyed here belongs to an
  // immutable StoredBlock (PERF-4/5 borrow convention). Monitor-guarded, as before: see the class
  // doc on why these are not concurrent maps.
  private final Map<HashKey, StoredBlock> byHash = new HashMap<>();
  private final Map<Long, StoredBlock> byNumber = new HashMap<>();

  // The published aggregate view. Written only by the mutators below (under ChainDb's monitor, so
  // the swap needs no CAS loop), read lock-free from any thread.
  private final AtomicReference<View> view = new AtomicReference<>(View.EMPTY);

  // Bulk-publication barrier; guarded by ChainDb's monitor like every other writer-side field.
  // A counter rather than a flag so a nested bulk (a fork switch whose failure path restores the
  // displaced suffix) keeps the outer one suppressed.
  private int bulkDepth;
  private boolean bulkChanged;

  // ---- lock-free read (any thread) -----------------------------------------------------------

  /** The current aggregate snapshot — one read, internally consistent, never mid-reorg. */
  View view() {
    return view.get();
  }

  // ---- monitor-guarded reads (caller holds ChainDb's instance monitor) -----------------------

  /** The volatile block with header hash {@code hash}, or {@code null}. */
  StoredBlock byHash(byte[] hash) {
    return byHash(new HashKey(hash));
  }

  /** The volatile block with the prebuilt hash key {@code key}, or {@code null}. */
  StoredBlock byHash(HashKey key) {
    return byHash.get(key);
  }

  /** The volatile block at chain number {@code blockNo}, or {@code null}. */
  StoredBlock byNumber(long blockNo) {
    return byNumber.get(blockNo);
  }

  /**
   * The oldest block actually held right now, or {@code null} — the live deque, not the published
   * view, so writer-side logic inside a bulk sees the chain as it stands rather than as it was last
   * published.
   */
  StoredBlock liveFront() {
    return blocks.peekFirst();
  }

  /** The newest block actually held right now, or {@code null}. See {@link #liveFront}. */
  StoredBlock liveTip() {
    return blocks.peekLast();
  }

  /** The number of blocks currently held. */
  int count() {
    return blocks.size();
  }

  /**
   * How many front blocks have {@code blockNo <= frontier}, stopping at the first above it — the
   * mid-settle overlap {@code ChainDb.size()} deducts. Scans in chain order, so it stops at the
   * boundary instead of walking the whole fragment.
   */
  int countAtOrBelow(long frontier) {
    int overlap = 0;
    for (StoredBlock block : blocks) { // ascending blockNo (chain order); the overlap is at front
      if (block.blockNo() <= frontier) {
        overlap++;
      } else {
        break;
      }
    }
    return overlap;
  }

  /** The whole fragment, oldest-first, as an independent list. */
  List<StoredBlock> toList() {
    return new ArrayList<>(blocks);
  }

  /**
   * The blocks strictly after {@code ancestorHash}, oldest-first; empty when it is the tip. The
   * anchor is usually near the tip, so the tail-first walk stops at the boundary instead of
   * scanning the whole fragment.
   */
  List<StoredBlock> suffixAfter(byte[] ancestorHash) {
    if (ancestorHash == null
        || blocks.isEmpty()
        || !byHash.containsKey(new HashKey(ancestorHash))) {
      return List.of();
    }
    if (Arrays.equals(blocks.peekLast().hash(), ancestorHash)) {
      return List.of();
    }
    List<StoredBlock> suffix = new ArrayList<>();
    for (var it = blocks.descendingIterator(); it.hasNext(); ) {
      StoredBlock block = it.next();
      if (Arrays.equals(block.hash(), ancestorHash)) {
        java.util.Collections.reverse(suffix);
        return suffix;
      }
      suffix.add(block);
    }
    return List.of();
  }

  // ---- mutators (caller holds ChainDb's instance monitor) ------------------------------------

  /** Link {@code block} on as the new tip. */
  void append(StoredBlock block) {
    blocks.addLast(block);
    byHash.put(new HashKey(block.hash()), block);
    byNumber.put(block.blockNo(), block);
    publish();
  }

  /**
   * Drop the front block once it is durable in the settled store — the remove half of {@code
   * ChainDb}'s APPEND-THEN-REMOVE hinge. A no-op returning {@code false} unless the front is still
   * {@code settled} (defence-in-depth: the settler is the sole remover of the front, so it always
   * is).
   */
  boolean removeSettledFront(StoredBlock settled) {
    StoredBlock front = blocks.peekFirst();
    if (front == null || !Arrays.equals(front.hash(), settled.hash())) {
      return false;
    }
    blocks.removeFirst();
    byHash.remove(new HashKey(settled.hash()));
    byNumber.remove(settled.blockNo());
    publish();
    return true;
  }

  /**
   * Roll the fragment back so the block with header hash {@code hash} is the tip, dropping every
   * later block. Returns whether anything was dropped. As in the code this replaces, the caller
   * must have established that {@code hash} is in the fragment — an unknown hash would empty it.
   */
  boolean truncateAfter(byte[] hash) {
    boolean changed = false;
    while (!blocks.isEmpty() && !Arrays.equals(blocks.peekLast().hash(), hash)) {
      StoredBlock dropped = blocks.removeLast();
      byHash.remove(new HashKey(dropped.hash()));
      byNumber.remove(dropped.blockNo());
      changed = true;
    }
    if (changed) {
      publish();
    }
    return changed;
  }

  /** Drop the whole fragment back to empty. Returns whether anything was dropped. */
  boolean clear() {
    boolean changed = !blocks.isEmpty();
    blocks.clear();
    byHash.clear();
    byNumber.clear();
    if (changed) {
      publish();
    }
    return changed;
  }

  // ---- bulk barrier (caller holds ChainDb's instance monitor) --------------------------------

  /**
   * Begin a multi-step chain change (a fork switch: one rollback plus N appends). Publication is
   * suppressed until the matching {@link #endBulk}, so the whole change reaches readers as a single
   * atomic swap. Must be balanced in a {@code finally}.
   */
  void beginBulk() {
    bulkDepth++;
  }

  /** End a bulk begun by {@link #beginBulk}, publishing once if anything changed. */
  void endBulk() {
    if (--bulkDepth > 0 || !bulkChanged) {
      return;
    }
    bulkChanged = false;
    swapInCurrentState();
  }

  /** Swap in the snapshot describing the deque as it stands, unless a bulk is suppressing it. */
  private void publish() {
    if (bulkDepth > 0) {
      bulkChanged = true;
      return;
    }
    swapInCurrentState();
  }

  private void swapInCurrentState() {
    view.set(
        blocks.isEmpty()
            ? View.EMPTY
            : new View(blocks.peekFirst(), blocks.peekLast(), blocks.size()));
  }
}
