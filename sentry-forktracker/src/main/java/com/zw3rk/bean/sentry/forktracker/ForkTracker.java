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
  private final int settleDepth;

  public ForkTracker(Path dataDir, Path outDir) {
    this(dataDir, outDir, DEFAULT_SETTLE_DEPTH);
  }

  public ForkTracker(Path dataDir, Path outDir, int settleDepth) {
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating fork-tracker out dir " + outDir, e);
    }
    this.eventLog = dataDir.resolve("events.cbor.log");
    this.forkOut = outDir.resolve("fork_events.jsonl");
    this.branchOut = outDir.resolve("fork_branch.jsonl");
    this.settleDepth = settleDepth;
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

    // Resolve every fork over each network's DAG; emit fork_resolved events + per-branch rows.
    List<String> branchRows = new ArrayList<>();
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
    return events.size();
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
