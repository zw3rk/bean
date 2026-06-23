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
 * <p><b>Lost-tx fate is not emitted here.</b> {@link LostTxFateClassifier} is the buildable, pure
 * seam, but classifying a loser branch's txs needs the per-block tx-id/input sets from the block
 * <em>bodies</em> (R2 / the enricher's {@code block_contents}), which the header feed this module
 * replays does not carry. Wiring that live feed is infra-gated (design §C status note).
 */
public final class ForkTracker {

  /** Default settle-depth K (design §C.2): a winner must lead the runner-up by this many blocks. */
  public static final int DEFAULT_SETTLE_DEPTH = 3;

  private final Path eventLog;
  private final Path forkOut;
  private final Path branchOut;
  private final Path lostFateOut;
  private final Path
      blockContentsFile; // nullable — the enricher's block_contents.jsonl (block→tx-ids)
  private final int settleDepth;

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
   * Replay the feed, detect forks/rollbacks, resolve winners/losers, and rewrite {@code
   * fork_events.jsonl} + {@code fork_branch.jsonl}; returns the {@code fork_events} count.
   */
  public int run() {
    Map<String, BlockDag> dags = new HashMap<>(); // one tree per network tag
    List<ForkEvent> events = new ArrayList<>();
    CborEventLog.replay(
        eventLog,
        event -> {
          String network = event.network();
          switch (event.payload()) {
            case SentryPayload.BlockHeaderSeen h ->
                dags.computeIfAbsent(network, BlockDag::new)
                    .addHeader(h.blockHash(), h.prevHash(), h.slotNo(), h.blockNo())
                    .ifPresent(events::add);
            case SentryPayload.ChainRollback r -> {
              // The abandoned (previous) tip is corroborating evidence its branch lost; feed it to
              // the DAG so winner/loser resolution can use it as a tie-break.
              dags.computeIfAbsent(network, BlockDag::new).recordRollback(hex(r.previousTipHash()));
              events.add(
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

    // Resolve every fork over each network's DAG; emit fork_resolved events + per-branch rows, and
    // (when block contents are available) classify the fate of each loser branch's txs.
    Map<String, List<String>> blockTxs = loadBlockTxIds();
    List<String> branchRows = new ArrayList<>();
    List<String> lostFateRows = new ArrayList<>();
    for (var e : dags.entrySet()) {
      String network = e.getKey();
      for (BlockDag.ForkResolution fr : e.getValue().resolveForks(settleDepth)) {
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

  /** One {@code sentry.fork_branch} row: a branch of a fork + its role + block set. */
  private static String branchJson(
      String network, String forkAnchor, BlockDag.Branch b, String role) {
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
    for (int i = 0; i < hashes.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('"').append(hashes.get(i)).append('"');
    }
    return sb.append("]}").toString();
  }

  private void writeAtomic(Path out, List<String> lines) {
    StringBuilder sb = new StringBuilder(lines.size() * 160);
    for (String line : lines) {
      sb.append(line).append('\n');
    }
    try {
      Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
      Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("writing " + out, e);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
