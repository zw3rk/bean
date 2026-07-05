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
package com.zw3rk.bean.sentry.forktracker;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The block tree built from observed headers (design §C/§9). A <b>fork</b> is a common ancestor
 * with two distinct children — a chain split: two valid blocks extending the same parent. Adding a
 * header whose parent already has a different child surfaces a {@code fork_created}. Duplicate
 * sightings of the same block (from many sensors) are folded; the genesis-successor's empty parent
 * is ignored.
 *
 * <p>Beyond detecting splits, the DAG also <b>resolves</b> them (design §C.2): once a competing
 * branch extends past a configurable settle-depth K, {@link #resolveForks(int)} picks a winner via
 * a descendant-walk (the branch whose tip is furthest ahead) and labels the siblings as losers —
 * whose blocks are the orphaned set. {@code RollBackward} sightings ({@link #recordRollback}) are a
 * corroborating signal (a peer rewinding off branch X is evidence X lost).
 *
 * <p><b>The winner is a passive heuristic, not a consensus verdict.</b> The sentry never runs
 * chain-selection; it observes headers from a sparse vantage. "Winner" means <em>winner so far, at
 * the observed depth</em>. The authoritative oracle is a real cardano-bean node's chain-selection
 * (its {@code ChainOrder}/{@code SelectView}); cross-checking against that node is infra-gated
 * (design §C status note).
 *
 * <p>Not thread-safe — the fork-tracker replays the event feed on a single thread.
 */
public final class BlockDag {

  /** A block in the tree. */
  public record Node(String hash, String prevHash, long slot, long blockNo) {}

  /**
   * One branch of a fork: the maximal descendant chain from a child of the fork anchor down to a
   * tip, in order from the anchor's child to the tip.
   *
   * @param tipHash the furthest block of this branch (hex)
   * @param tipBlockNo the tip's block height
   * @param tipSlot the tip's slot
   * @param lengthBlocks the number of blocks on this branch (anchor's child … tip, inclusive)
   * @param blockHashes every block on this branch in chain order (the orphaned set, for a loser)
   */
  public record Branch(
      String tipHash, long tipBlockNo, long tipSlot, int lengthBlocks, List<String> blockHashes) {
    public Branch {
      blockHashes = List.copyOf(blockHashes);
    }
  }

  /**
   * The resolution of one fork: the anchor (common ancestor) and its competing branches split into
   * the winner and the loser(s). {@code resolved} is false while the fork is still undecided (the
   * winning lead has not reached the settle-depth K and no rollback corroborated it); then {@code
   * winner} is empty and all branches are reported as {@code losers}-candidates of an undecided
   * fork (callers should treat them as {@code undecided}).
   *
   * @param anchorHash the fork's common ancestor (hex)
   * @param anchorSlot the anchor's slot (0 if the anchor block itself was never observed)
   * @param resolved whether a winner is decided (lead ≥ K, or a rollback corroborated a loser)
   * @param winner the winning branch when resolved
   * @param losers the losing branch(es) when resolved; otherwise every competing branch (undecided)
   * @param settleDepth the K this was resolved at
   */
  public record ForkResolution(
      String anchorHash,
      long anchorSlot,
      boolean resolved,
      Optional<Branch> winner,
      List<Branch> losers,
      int settleDepth) {
    public ForkResolution {
      losers = List.copyOf(losers);
    }
  }

  private final String network;
  private final Map<String, Node> byHash = new HashMap<>();
  private final Map<String, List<String>> childrenOf =
      new HashMap<>(); // prevHash hex -> child hashes
  private final Set<String> reportedForks = new HashSet<>();
  // Tips a RollBackward was observed to abandon — corroborating evidence that branch lost. The
  // forktracker feeds the abandoned (previous) tip hex of each ChainRollback here.
  private final Set<String> rolledBackTips = new HashSet<>();

  /** A DAG for <em>one</em> network's blocks — networks must never share a tree. */
  public BlockDag(String network) {
    this.network = network;
  }

  /**
   * Record a header; returns a {@code fork_created} event the first time its parent gains a second
   * distinct child.
   */
  public Optional<ForkEvent> addHeader(byte[] hash, byte[] prevHash, long slot, long blockNo) {
    String h = HexFormat.of().formatHex(hash);
    if (byHash.containsKey(h)) {
      return Optional.empty(); // already seen this block (a re-sighting from another sensor)
    }
    String parent = HexFormat.of().formatHex(prevHash);
    byHash.put(h, new Node(h, parent, slot, blockNo));
    if (prevHash.length == 0) {
      return Optional.empty(); // genesis successor — no real parent to fork at
    }
    List<String> siblings = childrenOf.computeIfAbsent(parent, k -> new ArrayList<>());
    siblings.add(h);
    if (siblings.size() >= 2 && reportedForks.add(parent)) {
      return Optional.of(
          ForkEvent.forkCreated(network, parent, List.copyOf(siblings), slot, blockNo));
    }
    return Optional.empty();
  }

  /**
   * Record that a {@code RollBackward} abandoned the given tip (hex). Corroborates that the
   * abandoned tip's branch lost — used as a tie-breaker / confirmation in {@link #resolveForks}.
   */
  public void recordRollback(String abandonedTipHex) {
    rolledBackTips.add(abandonedTipHex);
  }

  /**
   * Resolve every observed fork over the prev-hash DAG (design §C.2). For each fork anchor (a block
   * with ≥2 distinct children), walk each child's maximal descendant chain; the branch whose tip is
   * furthest ahead (greater {@code block_no}, longer chain) is the heuristic <b>winner</b>. The
   * fork is marked {@code resolved} only once the winner leads the runner-up by at least the
   * <b>settle-depth K</b> blocks (Cardano's security param k; a loser ≥k behind is unrecoverable),
   * <b>or</b> a {@code RollBackward} was observed off a losing tip (direct corroboration). Below
   * that, it stays {@code undecided}.
   *
   * @param settleDepth K — the block lead a winner must hold over the runner-up to be decided
   *     (default ~2–3; Cardano's security parameter k on a live network)
   * @return one {@link ForkResolution} per observed fork (in no particular order)
   */
  public List<ForkResolution> resolveForks(int settleDepth) {
    List<ForkResolution> out = new ArrayList<>();
    // Deepest-reachable-block_no memo, shared across every fork/branch in this pass so each node's
    // subtree is folded once (O(nodes), not O(L²) — see longestDescendantChain).
    Map<String, Long> reachMemo = new HashMap<>();
    for (var fork : childrenOf.entrySet()) {
      List<String> children = fork.getValue();
      if (children.size() < 2) {
        continue; // not a fork
      }
      String anchor = fork.getKey();
      // Build the maximal descendant chain for each competing child.
      List<Branch> branches = new ArrayList<>(children.size());
      for (String child : children) {
        branches.add(longestDescendantChain(child, reachMemo));
      }
      // Winner candidate: the furthest-ahead branch. Order by (a) NOT being rolled back off — a
      // peer rewinding off a tip is direct evidence that branch lost, so it can never lead — then
      // (b) tip block_no, (c) chain length, (d) a stable tie-break on tip hash for determinism.
      branches.sort(
          // false (not rolled back) sorts before true (rolled back) — non-rolled-back first.
          Comparator.comparing((Branch b) -> rolledBackTips.contains(b.tipHash()))
              .thenComparing(
                  Comparator.comparingLong(Branch::tipBlockNo)
                      .thenComparingInt(Branch::lengthBlocks)
                      .thenComparing(Branch::tipHash)
                      .reversed()));
      Branch top = branches.get(0);
      Branch runnerUp = branches.get(1);

      // Lead in blocks of the leader over the runner-up (DAG-depth primary signal).
      long lead = top.tipBlockNo() - runnerUp.tipBlockNo();
      // Corroboration: any sibling tip a peer rolled back off → that branch demonstrably lost. The
      // leader was sorted to never be a rolled-back tip, so this only fires for genuine losers.
      boolean rollbackOffALoser =
          branches.stream().skip(1).anyMatch(b -> rolledBackTips.contains(b.tipHash()));

      Node anchorNode = byHash.get(anchor);
      long anchorSlot = anchorNode == null ? 0L : anchorNode.slot();

      // Resolve when the winner leads by the full settle-depth K (DAG-depth proof), OR when it
      // holds any positive lead AND a rollback was observed off a loser (corroboration shortens the
      // settle gate but never resolves a zero-lead, depth-less fork on a single sparse-vantage
      // rollback alone).
      if (lead >= settleDepth || (lead >= 1 && rollbackOffALoser)) {
        List<Branch> losers = branches.subList(1, branches.size());
        out.add(
            new ForkResolution(anchor, anchorSlot, true, Optional.of(top), losers, settleDepth));
      } else {
        // Undecided: report the competing branches but no winner.
        out.add(
            new ForkResolution(anchor, anchorSlot, false, Optional.empty(), branches, settleDepth));
      }
    }
    return out;
  }

  /**
   * The canonical winning chain — the observed blocks from the earliest ancestor down to the
   * furthest-ahead tip, in chain order (oldest first). "Winning" is the same passive depth
   * heuristic as {@link #resolveForks}: the best tip is the <em>non-rolled-back</em> block with the
   * greatest {@code block_no} (tie-break: earliest slot, then hash, for determinism); the chain is
   * the walk back from it via {@code prevHash} to the earliest observed ancestor. Used to evolve a
   * UTxO along the winner branch (skipping losers) and to detect a reorg (the chain no longer
   * extends a previously-applied block). Empty if no headers have been observed. A passive vantage
   * heuristic, not a consensus verdict (see the class note).
   */
  public List<Node> canonicalChain() {
    // Order so the BEST tip sorts first: live (not rolled back) before rolled-back, then higher
    // block_no, then earlier slot, then hash. The max-block_no node is necessarily a tip (any node
    // with children has a deeper descendant), so scanning all nodes finds the best tip.
    Comparator<Node> betterTip =
        Comparator.comparing((Node n) -> rolledBackTips.contains(n.hash()))
            .thenComparing(Comparator.comparingLong(Node::blockNo).reversed())
            .thenComparingLong(Node::slot)
            .thenComparing(Node::hash);
    Node best = null;
    for (Node n : byHash.values()) {
      if (best == null || betterTip.compare(n, best) < 0) {
        best = n;
      }
    }
    if (best == null) {
      return List.of();
    }
    Deque<Node> chain = new ArrayDeque<>();
    Set<String> seen = new HashSet<>(); // guard against a malformed cycle in observed headers
    Node cur = best;
    while (cur != null && seen.add(cur.hash())) {
      chain.addFirst(cur);
      cur = byHash.get(cur.prevHash());
    }
    return new ArrayList<>(chain);
  }

  /**
   * Follow the longest chain of descendants from {@code start} down the DAG. On a (rare) sub-fork
   * the deeper sub-branch is taken; this is a passive depth heuristic over observed headers, not a
   * consensus walk. The {@code reachMemo} (shared across the {@link #resolveForks} pass) makes each
   * step an O(1) lookup, so the whole walk is O(path length) instead of O(L²).
   */
  private Branch longestDescendantChain(String start, Map<String, Long> reachMemo) {
    List<String> path = new ArrayList<>();
    String cur = start;
    while (cur != null) {
      path.add(cur);
      List<String> kids = childrenOf.get(cur);
      if (kids == null || kids.isEmpty()) {
        break;
      }
      // Among sub-children, descend the one whose own longest chain reaches the highest block_no.
      String best = null;
      long bestReach = Long.MIN_VALUE;
      for (String kid : kids) {
        long reach = deepestReachableBlockNo(kid, reachMemo);
        if (reach > bestReach) {
          bestReach = reach;
          best = kid;
        }
      }
      cur = best;
    }
    String tip = path.get(path.size() - 1);
    Node tipNode = byHash.get(tip);
    long tipBlockNo = tipNode == null ? 0L : tipNode.blockNo();
    long tipSlot = tipNode == null ? 0L : tipNode.slot();
    return new Branch(tip, tipBlockNo, tipSlot, path.size(), path);
  }

  /**
   * The greatest {@code block_no} reachable in the subtree rooted at {@code start} (the node's own
   * block_no, or the deepest of its descendants). Computed <b>iteratively</b> over an explicit
   * stack — never recursively — so a multi-thousand-block descendant chain (the fork-tracker
   * rebuilds the DAG from the whole unpruned event feed) cannot overflow the JVM stack. Results are
   * memoized in {@code memo} (keyed by hash), so across a {@link #resolveForks} pass each node
   * folds once.
   *
   * <p>{@code childrenOf} is a forest — {@link #addHeader} dedups by the block's own hash and only
   * links a parent to a brand-new child, so every node has exactly one parent and no cycle can form
   * — hence the post-order DFS terminates without a cycle guard.
   */
  private long deepestReachableBlockNo(String start, Map<String, Long> memo) {
    Long cached = memo.get(start);
    if (cached != null) {
      return cached;
    }
    // Post-order DFS with an explicit stack: a node is visited twice — first to push its not-yet-
    // computed children, then (once they are memoized) to fold its own reach. The boolean marks the
    // second (fold) visit.
    Deque<Frame> stack = new ArrayDeque<>();
    stack.push(new Frame(start, false));
    while (!stack.isEmpty()) {
      Frame f = stack.pop();
      if (memo.containsKey(f.hash)) {
        continue; // already folded via another path
      }
      List<String> kids = childrenOf.get(f.hash);
      if (!f.childrenPushed) {
        // First visit: schedule the fold (after children), then push unresolved children above it.
        stack.push(new Frame(f.hash, true));
        if (kids != null) {
          for (String kid : kids) {
            if (!memo.containsKey(kid)) {
              stack.push(new Frame(kid, false));
            }
          }
        }
      } else {
        // Second visit: every child is memoized → fold this node's reach.
        Node n = byHash.get(f.hash);
        long best = n == null ? Long.MIN_VALUE : n.blockNo();
        if (kids != null) {
          for (String kid : kids) {
            Long kr = memo.get(kid);
            if (kr != null) {
              best = Math.max(best, kr);
            }
          }
        }
        memo.put(f.hash, best);
      }
    }
    return memo.get(start);
  }

  /** A node + whether its children have already been pushed, for the iterative post-order DFS. */
  private record Frame(String hash, boolean childrenPushed) {}

  /** Number of distinct blocks in the tree. */
  public int size() {
    return byHash.size();
  }

  /**
   * The greatest slot of any observed block, or {@code Long.MIN_VALUE} if the tree is empty. The
   * fork-tracker uses this as the network's "now" to derive the recent-slot retention/emit window.
   */
  public long maxSlot() {
    long max = Long.MIN_VALUE;
    for (Node n : byHash.values()) {
      if (n.slot() > max) {
        max = n.slot();
      }
    }
    return max;
  }

  /**
   * <b>Prune settled history</b>: drop every block strictly older than {@code floorSlot}, so the
   * DAG stays bounded to a recent slot window as the append-only feed grows without limit (the
   * fork-tracker replays the feed incrementally and keeps this DAG in memory across passes). A fork
   * older than {@code floorSlot} has long since settled — past the security-param depth it is
   * immutable and is never re-emitted — so forgetting it is safe.
   *
   * <p><b>Anchors are preserved.</b> A block is kept iff its slot ≥ {@code floorSlot} <em>or</em>
   * it is the direct parent (the fork anchor) of a kept block. That one-level parent margin means a
   * fork whose competing children are inside the window keeps its anchor even when the anchor
   * itself sits just below {@code floorSlot} — so callers must prune at a floor comfortably below
   * the <em>emit</em> window (the fork-tracker prunes at 2× the emit window) to guarantee every
   * emitted fork is intact. The resolution walk only descends toward newer (kept) blocks, so a
   * pruned ancestor never truncates a kept fork's branches.
   *
   * @param floorSlot blocks with {@code slot < floorSlot} are dropped (unless a kept block's
   *     parent)
   */
  public void pruneBelow(long floorSlot) {
    // Keep in-window blocks, then re-add the direct parent of each kept block (the fork anchor may
    // sit one block below the floor). Two passes over byHash, no recursion.
    Set<String> keep = new HashSet<>();
    for (Node n : byHash.values()) {
      if (n.slot() >= floorSlot) {
        keep.add(n.hash());
      }
    }
    // Parents of kept blocks that are themselves observed (a dangling/unobserved parent is
    // ignored).
    List<String> parents = new ArrayList<>();
    for (String h : keep) {
      Node n = byHash.get(h);
      if (n != null && byHash.containsKey(n.prevHash())) {
        parents.add(n.prevHash());
      }
    }
    keep.addAll(parents);

    // Nothing to drop — avoid churning the maps.
    if (keep.size() == byHash.size()) {
      return;
    }

    // The observed blocks we are dropping (were nodes, now aged out) — used to forget their tips.
    Set<String> dropped = new HashSet<>(byHash.keySet());
    dropped.removeAll(keep);

    byHash.keySet().retainAll(keep);
    // Rebuild childrenOf by dropping pruned children, then dropping now-childless entries. Keyed by
    // an entry's remaining (kept) children — NOT by whether the anchor itself survived: a fork
    // anchor
    // can be an UNOBSERVED hash (a sparse vantage saw two children but never their common parent),
    // so
    // its {@code childrenOf} key is not a node and must be kept as long as an in-window child
    // remains.
    for (var e : childrenOf.entrySet()) {
      e.getValue().removeIf(child -> !keep.contains(child));
    }
    childrenOf.values().removeIf(List::isEmpty);
    // Dedup guards: keep the fork-report guard only for anchors still tracked; forget pruned
    // rolled-back tips. A rollback whose abandoned tip we never observed as a header is left
    // pending
    // (it may still corroborate a recent fork); only tips whose observed block aged out are
    // dropped,
    // so both sets stay bounded to the window.
    reportedForks.retainAll(childrenOf.keySet());
    rolledBackTips.removeAll(dropped);
  }
}
