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

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.fork.BlockDag;
import com.zw3rk.bean.sentry.fork.ForkEvent;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Replays the ingest's {@code events.cbor.log} into a <b>per-network</b> {@link BlockDag},
 * surfacing competing tips (chain splits), observed rollbacks, and <b>resolved</b> forks
 * (winner/loser) (design §C/§9/§11.6). A shared central store can hold many networks
 * (preview/preprod/mainnet/leios/…); each event's {@code network} tag selects its own DAG so blocks
 * from different networks never share a tree. Each {@link #run} rebuilds the DAGs from the whole
 * feed and atomically rewrites {@code fork_events.jsonl} (the event stream) <em>and</em> {@code
 * fork_branch.jsonl} (one row per branch of each resolved/undecided fork) — idempotent, so the
 * service can poll the growing log.
 *
 * <p>Resolution is a passive heuristic over observed headers (design §C.2): the furthest-ahead
 * branch past the settle-depth K wins, corroborated by rollbacks. It is never an authoritative
 * consensus verdict — a real cardano-bean node's chain-selection is the eventual oracle (infra-
 * gated; see the §C status note).
 *
 * <p><b>Bounded output + bounded work (2026-07-04 disk-full incident, #52).</b> The feed is
 * append-only and unbounded, so a naive "rebuild the whole DAG from the whole log every pass, emit
 * every fork with its entire {@code block_hashes}" both re-reads a multi-GB log each interval AND
 * writes an unbounded {@code fork_branch.jsonl} — a full-history dump inflated {@code
 * sentry.fork_branch} to 260 GiB and filled the disk. Two bounds close that class:
 *
 * <ol>
 *   <li><b>Incremental replay + a persisted, pruned DAG.</b> This tracker is <em>stateful across
 *       {@link #run} calls</em>: it keeps the per-network DAGs and a byte offset into the log,
 *       folds only the bytes appended since last pass ({@link CborEventLog#replayFrom}), and prunes
 *       each DAG to a recent slot window ({@link BlockDag#pruneBelow}). So work per pass is O(new
 *       events) and memory is bounded by the window — not by the (growing) log.
 *   <li><b>Windowed, capped output.</b> Only forks whose newest branch tip is within {@code
 *       windowSlots} of the network's greatest observed slot are emitted — ancient forks have long
 *       since settled (past K they are immutable) and were already persisted, so re-emitting them
 *       is pure waste. And each emitted branch's {@code block_hashes} is capped to {@code
 *       maxBranchHashes}: the winner branch runs from an old anchor all the way to the tip (the
 *       340&nbsp;KB/row killer) and <em>no</em> consumer reads it — only a loser branch's
 *       (inherently short) orphaned set is read (the observatory's double-spend + mempool panels
 *       via {@code arrayJoin(block_hashes) WHERE role='loser'}). {@code length_blocks} still
 *       reports the true branch length and {@code branch_tip} always carries the tip, so the cap
 *       loses nothing a consumer needs.
 * </ol>
 *
 * <p>The window is over settled history, so the output stays a deterministic function of the log up
 * to the window: an incremental multi-pass run and a fresh single-pass run over the same log emit
 * the same rows (regression: {@code Regression_forktracker_unbounded_output_52}). <b>Log rotation
 * is a separate follow-up (J-workstream);</b> until then the offset assumes an append-only log,
 * with a shrink guard (size &lt; offset ⇒ rebuild from 0) as a safety net.
 *
 * <p><b>Mutable state (rule-documented).</b> The DAGs, the accumulated point-event list, and the
 * replay offset are mutable instance fields — a deliberate, confined exception to the codebase's
 * immutability default, justified by not re-reading the whole log every interval. Confinement: the
 * fork-tracker polls on a single thread, so the state is never shared and needs no synchronization;
 * a fresh {@code ForkTracker} always rebuilds from offset 0.
 *
 * <p><b>Lost-tx fate is not emitted here.</b> {@link LostTxFateClassifier} is the buildable, pure
 * seam, but classifying a loser branch's txs needs the per-block tx-id/input sets from the block
 * <em>bodies</em> (R2 / the enricher's {@code block_contents}), which the header feed this module
 * replays does not carry. Wiring that live feed is infra-gated (design §C status note).
 */
public final class ForkTracker {

  /** Default settle-depth K (design §C.2): a winner must lead the runner-up by this many blocks. */
  public static final int DEFAULT_SETTLE_DEPTH = 3;

  /**
   * Default emit window in slots (~3 days at 1-second slots). A fork whose newest branch tip is
   * older than this (relative to the network's greatest observed slot) is settled and no longer
   * emitted. Sized to comfortably cover the observatory's recent-fork panels (fork-tree = latest
   * few; the "forks are rare" hero stat = last ~1 day / 86 400 slots) with margin.
   */
  public static final long DEFAULT_WINDOW_SLOTS = 259_200L;

  /**
   * Default cap on the {@code block_hashes} array of an emitted branch row. Losers (the only
   * branches whose {@code block_hashes} any consumer reads) settle within a handful of blocks, so
   * this is never binding for them; it bounds the winner branch, which extends to the tip and is
   * read by no one — the 340&nbsp;KB/row that filled the disk.
   */
  public static final int DEFAULT_MAX_BRANCH_HASHES = 128;

  private final Path eventLog;
  private final Path forkOut;
  private final Path branchOut;
  private final Path lostFateOut;
  private final Path
      blockContentsFile; // nullable — the enricher's block_contents.jsonl (block→tx-ids)
  private final int settleDepth;
  private final long
      windowSlots; // emit window (slots) — forks older than this are settled, skipped
  private final int maxBranchHashes; // cap on an emitted row's block_hashes array

  // ── mutable state, confined to this single-threaded poller (see class note)
  // ──────────────────────
  private final Map<String, BlockDag> dags = new HashMap<>(); // one persisted tree per network tag
  // Accumulated point-in-time findings (fork_created / rollback_observed) — appended as the feed is
  // folded incrementally, pruned to the emit window each pass. fork_resolved + branch rows are NOT
  // here: they are recomputed from the DAG each pass (a branch's verdict evolves as it extends).
  private final List<ForkEvent> pointEvents = new ArrayList<>();
  private long replayOffset; // byte offset into events.cbor.log already folded into the DAGs

  public ForkTracker(Path dataDir, Path outDir) {
    this(dataDir, outDir, DEFAULT_SETTLE_DEPTH, null);
  }

  public ForkTracker(Path dataDir, Path outDir, int settleDepth) {
    this(dataDir, outDir, settleDepth, null);
  }

  /**
   * As above, plus {@code blockContentsFile} — the enricher's {@code block_contents.jsonl} (block →
   * tx-ids). When supplied, each resolved fork's loser-branch txs are classified against the
   * winning chain into {@code tx_lost_fate.jsonl} (REINCLUDED / ORPHANED; CONFLICTING needs tx
   * inputs, which block_contents does not carry).
   */
  public ForkTracker(Path dataDir, Path outDir, int settleDepth, Path blockContentsFile) {
    this(
        dataDir,
        outDir,
        settleDepth,
        blockContentsFile,
        DEFAULT_WINDOW_SLOTS,
        DEFAULT_MAX_BRANCH_HASHES);
  }

  /**
   * Full constructor. {@code windowSlots} bounds the emitted output to recent (unsettled) forks and
   * the persisted DAG to a recent slot window; {@code maxBranchHashes} caps each row's {@code
   * block_hashes}. See the class note for why both are needed (#52).
   *
   * @param windowSlots emit window in slots; a fork whose newest tip is more than this behind the
   *     network's greatest observed slot is settled and skipped (DAG pruned at 2× this floor so
   *     every emitted fork stays intact). Must be positive.
   * @param maxBranchHashes maximum {@code block_hashes} entries per emitted branch row. Must be
   *     positive.
   */
  public ForkTracker(
      Path dataDir,
      Path outDir,
      int settleDepth,
      Path blockContentsFile,
      long windowSlots,
      int maxBranchHashes) {
    if (windowSlots <= 0) {
      throw new IllegalArgumentException("windowSlots must be positive: " + windowSlots);
    }
    if (maxBranchHashes <= 0) {
      throw new IllegalArgumentException("maxBranchHashes must be positive: " + maxBranchHashes);
    }
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating fork-tracker out dir " + outDir, e);
    }
    this.eventLog = dataDir.resolve("events.cbor.log");
    this.forkOut = outDir.resolve("fork_events.jsonl");
    this.branchOut = outDir.resolve("fork_branch.jsonl");
    this.lostFateOut = outDir.resolve("tx_lost_fate.jsonl");
    this.blockContentsFile = blockContentsFile;
    this.settleDepth = settleDepth;
    this.windowSlots = windowSlots;
    this.maxBranchHashes = maxBranchHashes;
  }

  /** Parse the enricher's {@code block_contents.jsonl} into {@code blockHash → tx-ids}. */
  private Map<String, List<String>> loadBlockTxIds() {
    Map<String, List<String>> map = new HashMap<>();
    if (blockContentsFile == null || !Files.exists(blockContentsFile)) {
      return map;
    }
    try {
      for (String line : Files.readAllLines(blockContentsFile)) {
        if (line.isBlank()) {
          continue;
        }
        String hash = jsonStr(line, "block_hash");
        if (hash != null) {
          map.put(hash, jsonStrArray(line, "tx_ids"));
        }
      }
    } catch (IOException ignored) {
      // best-effort: lost-tx-fate is enrichment, never a hard dependency of fork resolution
    }
    return map;
  }

  /** Extract a string field's value from one JSONL line (the enricher's controlled hex output). */
  static String jsonStr(String line, String key) {
    String needle = "\"" + key + "\":\"";
    int i = line.indexOf(needle);
    if (i < 0) {
      return null;
    }
    i += needle.length();
    int j = line.indexOf('"', i);
    return j < 0 ? null : line.substring(i, j);
  }

  /** Extract a flat string-array field (e.g. {@code "tx_ids":["..","..."]}) from one JSONL line. */
  static List<String> jsonStrArray(String line, String key) {
    String needle = "\"" + key + "\":[";
    int i = line.indexOf(needle);
    if (i < 0) {
      return List.of();
    }
    i += needle.length();
    int j = line.indexOf(']', i);
    if (j < 0 || j <= i) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String part : line.substring(i, j).split(",")) {
      String t = part.trim();
      if (t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"') {
        out.add(t.substring(1, t.length() - 1));
      }
    }
    return out;
  }

  /**
   * Fold the events appended since the last pass into the persisted per-network DAGs, prune settled
   * history, resolve winners/losers, and rewrite {@code fork_events.jsonl} + {@code
   * fork_branch.jsonl} with the <b>windowed, capped</b> output; returns the {@code fork_events}
   * count. Bounded in both memory and output size regardless of how long the log grows (see the
   * class note). Stateful across calls — do not share a {@code ForkTracker} across threads.
   */
  public int run() {
    long size;
    try {
      size = Files.exists(eventLog) ? Files.size(eventLog) : 0L;
    } catch (IOException e) {
      throw new UncheckedIOException("sizing " + eventLog, e);
    }
    // Shrink guard: the log fell below our resume offset (a truncation / rotation) — the offset is
    // no
    // longer valid, so forget everything and rebuild from the start. (Rotation itself is a separate
    // follow-up; this keeps us correct if it happens.)
    if (size < replayOffset) {
      dags.clear();
      pointEvents.clear();
      replayOffset = 0L;
    }

    // Incremental replay: fold only the newly-appended bytes into the persisted DAGs, accumulating
    // the point-in-time findings (fork_created / rollback_observed) into pointEvents.
    replayOffset =
        CborEventLog.replayFrom(
            eventLog,
            replayOffset,
            event -> {
              String network = event.network();
              switch (event.payload()) {
                case SentryPayload.BlockHeaderSeen h ->
                    dags.computeIfAbsent(network, BlockDag::new)
                        .addHeader(h.blockHash(), h.prevHash(), h.slotNo(), h.blockNo())
                        .ifPresent(pointEvents::add);
                case SentryPayload.ChainRollback r -> {
                  // The abandoned (previous) tip is corroborating evidence its branch lost; feed it
                  // to the DAG so winner/loser resolution can use it as a tie-break.
                  dags.computeIfAbsent(network, BlockDag::new)
                      .recordRollback(hex(r.previousTipHash()));
                  pointEvents.add(
                      ForkEvent.rollbackObserved(
                          network,
                          hex(r.rollbackToHash()),
                          hex(r.previousTipHash()),
                          r.rollbackToSlot(),
                          Math.max(0, r.previousTipSlot() - r.rollbackToSlot())));
                }
                default -> {
                  // other event kinds carry no fork signal
                }
              }
            });

    // Per-network "now" = greatest observed slot → the recent-slot emit window. Prune each DAG to
    // TWICE the emit window so an emitted fork (tip ≥ emit floor) always keeps its anchor +
    // branches
    // (pruneBelow keeps an in-window block's direct parent; 2× guarantees a full margin below).
    Map<String, Long> emitFloor = new HashMap<>();
    for (var e : dags.entrySet()) {
      long netMax = e.getValue().maxSlot();
      if (netMax == Long.MIN_VALUE) {
        continue; // an empty DAG (all pruned) contributes nothing
      }
      emitFloor.put(e.getKey(), netMax - windowSlots);
      e.getValue().pruneBelow(netMax - 2L * windowSlots);
    }
    // Drop settled point-events that fell out of the emit window (keeps pointEvents bounded).
    pointEvents.removeIf(ev -> ev.slotNo() < emitFloor.getOrDefault(ev.network(), Long.MIN_VALUE));

    // Resolve every fork over each (pruned) DAG; emit fork_resolved events + per-branch rows for
    // forks still inside the window, and (when block contents are available) classify each loser
    // branch's txs. The windowed fork_created / rollback_observed lead the fork_events output.
    Map<String, List<String>> blockTxs = loadBlockTxIds();
    List<ForkEvent> events = new ArrayList<>(pointEvents);
    List<String> branchRows = new ArrayList<>();
    List<String> lostFateRows = new ArrayList<>();
    for (var e : dags.entrySet()) {
      String network = e.getKey();
      long floor = emitFloor.getOrDefault(network, Long.MIN_VALUE);
      for (BlockDag.ForkResolution fr : e.getValue().resolveForks(settleDepth)) {
        if (newestTipSlot(fr) < floor) {
          continue; // settled/ancient fork — immutable and already persisted, do not re-emit
        }
        if (fr.resolved()) {
          BlockDag.Branch w = fr.winner().orElseThrow();
          events.add(
              ForkEvent.forkResolved(
                  network,
                  fr.anchorHash(),
                  w.tipHash(),
                  fr.losers().stream().map(BlockDag.Branch::tipHash).toList(),
                  w.tipSlot(),
                  fr.settleDepth()));
          branchRows.add(branchJson(network, fr.anchorHash(), w, "winner"));
          for (BlockDag.Branch l : fr.losers()) {
            branchRows.add(branchJson(network, fr.anchorHash(), l, "loser"));
          }
          classifyLostTxs(network, fr, w, blockTxs, lostFateRows);
        } else {
          // Undecided fork: record every competing branch as 'undecided' for the viz.
          for (BlockDag.Branch b : fr.losers()) {
            branchRows.add(branchJson(network, fr.anchorHash(), b, "undecided"));
          }
        }
      }
    }

    writeAtomic(forkOut, events.stream().map(ForkEvent::toJson).toList());
    writeAtomic(branchOut, branchRows);
    if (blockContentsFile != null) {
      writeAtomic(lostFateOut, lostFateRows);
    }
    return events.size();
  }

  /** The greatest branch-tip slot of a resolution — its "recency" for the emit window. */
  private static long newestTipSlot(BlockDag.ForkResolution fr) {
    long newest = Long.MIN_VALUE;
    if (fr.winner().isPresent()) {
      newest = fr.winner().get().tipSlot();
    }
    for (BlockDag.Branch b : fr.losers()) {
      newest = Math.max(newest, b.tipSlot());
    }
    return newest;
  }

  /**
   * Classify the fate of every tx on each loser branch of a resolved fork against the winning chain
   * (REINCLUDED if its id reappears, else ORPHANED — CONFLICTING needs tx inputs, absent here).
   */
  private static void classifyLostTxs(
      String network,
      BlockDag.ForkResolution fr,
      BlockDag.Branch winner,
      Map<String, List<String>> blockTxs,
      List<String> out) {
    if (blockTxs.isEmpty()) {
      return;
    }
    List<LostTxFateClassifier.WinningBlock> winningChain = new ArrayList<>();
    for (String h : winner.blockHashes()) {
      winningChain.add(
          new LostTxFateClassifier.WinningBlock(
              h, new HashSet<>(blockTxs.getOrDefault(h, List.of())), Map.of()));
    }
    for (BlockDag.Branch loser : fr.losers()) {
      for (String losingBlock : loser.blockHashes()) {
        List<String> lostTxIds = blockTxs.getOrDefault(losingBlock, List.of());
        if (lostTxIds.isEmpty()) {
          continue;
        }
        for (LostTxFateClassifier.TxFate tf :
            LostTxFateClassifier.classify(
                network, fr.anchorHash(), losingBlock, lostTxIds, Map.of(), winningChain)) {
          out.add(tf.toJson());
        }
      }
    }
  }

  /**
   * One {@code sentry.fork_branch} row: a branch of a fork + its role + block set. The {@code
   * block_hashes} array is <b>capped to {@code maxBranchHashes}</b> (the anchor-side prefix, in
   * chain order): the winner branch runs to the tip and no consumer reads its hashes (only a
   * loser's short orphaned set is read), so capping bounds the row without loss. {@code
   * length_blocks} still carries the branch's true length (so a consumer can tell the array was
   * truncated) and {@code branch_tip} always carries the tip.
   */
  private String branchJson(String network, String forkAnchor, BlockDag.Branch b, String role) {
    StringBuilder sb = new StringBuilder(192);
    sb.append("{\"network\":\"").append(network).append('"');
    sb.append(",\"fork_anchor\":\"").append(forkAnchor).append('"');
    sb.append(",\"branch_tip\":\"").append(b.tipHash()).append('"');
    sb.append(",\"role\":\"").append(role).append('"');
    sb.append(",\"length_blocks\":").append(b.lengthBlocks());
    sb.append(",\"tip_block_no\":").append(b.tipBlockNo());
    sb.append(",\"tip_slot\":").append(b.tipSlot());
    sb.append(",\"block_hashes\":[");
    List<String> hashes = b.blockHashes();
    int emit = Math.min(hashes.size(), maxBranchHashes);
    for (int i = 0; i < emit; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('"').append(hashes.get(i)).append('"');
    }
    return sb.append("]}").toString();
  }

  // Package-private for the round-trip test. Streams the rows to disk line-by-line — it must NOT
  // concatenate the whole output into one StringBuilder/String/byte[] (a Java array can't exceed
  // ~2 GiB, so a full-history fork_branch dump threw "OutOfMemoryError: Required array length … too
  // large" — the same class as CborEventLog.replay). Memory is bounded by the writer buffer.
  void writeAtomic(Path out, List<String> lines) {
    Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
    try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
      for (String line : lines) {
        w.write(line);
        w.write('\n');
      }
    } catch (IOException e) {
      throw new UncheckedIOException("writing " + out, e);
    }
    try {
      Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("moving " + out, e);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
