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
package com.zw3rk.bean.sentry.enricher;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.enricher.CoordinatorEnricher.BodyFetcher;
import com.zw3rk.bean.sentry.event.BodyKeys;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The <b>quarantined accept/reject-at-tip validator</b> (Phase 3.4). It replays the captured {@code
 * events.cbor.log} in order, fetches each block body from the coordinator (R2), decodes it with
 * bean's <em>own</em> ledger codec ({@link BlockView} + {@link ConwayBlockBody} + {@link
 * ConwayTx#decodeBody}), and runs every tx through a per-network {@link LedgerView} — the
 * param-free UTXO rule (input-existence + double-spend) over a self-accumulated, bounded UTxO. It
 * never touches the live node: its ledger view is built solely from the captured stream and
 * influences nothing.
 *
 * <p>Per block it writes one {@code block_validation_result} row (accepted / double_spent /
 * unresolved tx counts). On a clean, non-forking chain every tx is accepted (or unresolved before
 * the window warms) — the validator agreeing with consensus is the cross-check that it is correct.
 * {@code double_spent} means an input spent by two captured blocks: real UTxO contention, but it
 * also fires on a fork (competing branches spend the same output; consensus orphans one) because we
 * apply blocks in capture order, not winning-chain order. Isolating a true adversarial double-spend
 * means cross-referencing the fork tracker's loser set (the documented deepening); the count here
 * is "spent twice in the captured stream", forks included.
 *
 * <p>Blocks are processed strictly in capture order; a block whose body is not yet in R2 halts the
 * pass (never skipped — that would corrupt the UTxO chain) and is retried next pass. The verdicts
 * are a deterministic function of the captured sequence, so a restart (which re-warms the view from
 * the start) reproduces them; {@code block_validation_result} is a ReplacingMergeTree, so the
 * re-appended rows dedupe by block hash.
 */
public final class SentryValidator {

  private final Path eventLog;
  private final Path resultOut;
  private final Path dsOut;
  private final Path statePath;
  private final BodyFetcher fetcher;
  private final Map<String, LedgerView> views = new HashMap<>(); // one UTxO per network
  private long processedBlocks = 0; // contiguous block_body_seen events already classified

  public SentryValidator(Path dataDir, Path outDir, BodyFetcher fetcher) {
    this.eventLog = dataDir.resolve("events.cbor.log");
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating validator out dir " + outDir, e);
    }
    this.resultOut = outDir.resolve("block_validation_result.jsonl");
    this.dsOut = outDir.resolve("tx_double_spend.jsonl");
    this.statePath = outDir.resolve(".validator-state");
    this.fetcher = fetcher;
    restore(); // resume from the last snapshot (offset + warm UTxO) rather than reprocessing
               // genesis
  }

  /**
   * Bound the work per pass so the backlog drains progressively (output appears, passes stay
   * short).
   */
  private static final int MAX_PER_PASS = 1000;

  /**
   * Validate the next batch of not-yet-seen <b>distinct</b> blocks, in first-seen order, halting at
   * the first unavailable body (order must be preserved — applying out of order corrupts the UTxO).
   *
   * <p>A block is seen by many sensors, so {@code block_body_seen} repeats per block — we dedup by
   * the body's object key so each distinct block is applied <b>once</b> (applying a block twice
   * would spend its own inputs twice → a spurious double-spend).
   */
  public synchronized int validateOnce() {
    if (!Files.exists(eventLog)) {
      return 0;
    }
    // Distinct block bodies in first-seen order (dedup the multi-sensor repeats by object key).
    LinkedHashMap<String, String> keyToNetwork = new LinkedHashMap<>();
    CborEventLog.replay(
        eventLog,
        event -> {
          if (event.payload() instanceof SentryPayload.BlockBodySeen b
              && b.rawObjectKey() != null
              && !b.rawObjectKey().isBlank()) {
            keyToNetwork.putIfAbsent(b.rawObjectKey(), event.network());
          }
        });
    List<String> keys = new ArrayList<>(keyToNetwork.keySet());

    List<String> rows = new ArrayList<>();
    List<String> dsRows = new ArrayList<>(); // tx_double_spend records (with the contending block)
    int done = 0;
    for (long i = processedBlocks; i < keys.size() && done < MAX_PER_PASS; i++) {
      String key = keys.get((int) i);
      Optional<String> suffix = BodyKeys.publicSuffixForStoreKey(key);
      if (suffix.isEmpty()) {
        processedBlocks = i + 1;
        done++;
        continue;
      }
      Optional<byte[]> body = fetcher.apply(suffix.get());
      if (body.isEmpty()) {
        break; // not in R2 yet — preserve order, retry next pass
      }
      validateBlock(keyToNetwork.get(key), body.get(), dsRows).ifPresent(rows::add);
      processedBlocks = i + 1;
      done++;
    }
    if (!rows.isEmpty()) {
      appendLines(resultOut, rows);
    }
    if (!dsRows.isEmpty()) {
      appendLines(dsOut, dsRows);
    }
    if (done > 0) {
      snapshot(); // persist offset + UTxO so a restart resumes here, not at genesis
    }
    return done;
  }

  /** Atomically write the offset + every network's UTxO so a restart resumes warm. Best-effort. */
  private void snapshot() {
    Path tmp = statePath.resolveSibling(".validator-state.tmp");
    try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
      w.write("offset " + processedBlocks + "\n");
      for (Map.Entry<String, LedgerView> e : views.entrySet()) {
        w.write("net " + e.getKey() + "\n");
        e.getValue().writeState(w);
      }
    } catch (IOException ex) {
      return; // best-effort — a missed snapshot just means a colder resume
    }
    try {
      Files.move(
          tmp, statePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException ex) {
      // leave the previous snapshot in place
    }
  }

  /**
   * Restore the offset + per-network UTxO from the last snapshot; a corrupt one falls back to cold.
   */
  private void restore() {
    if (!Files.exists(statePath)) {
      return;
    }
    try {
      LedgerView current = null;
      for (String line : Files.readAllLines(statePath, StandardCharsets.UTF_8)) {
        if (line.startsWith("offset ")) {
          processedBlocks = Long.parseLong(line.substring("offset ".length()).trim());
        } else if (line.startsWith("net ")) {
          current =
              views.computeIfAbsent(line.substring("net ".length()).trim(), k -> new LedgerView());
        } else if (current != null) {
          current.readStateLine(line);
        }
      }
    } catch (IOException | RuntimeException corrupt) {
      processedBlocks = 0; // unreadable snapshot → start cold (correct, just slower)
      views.clear();
    }
  }

  /** Decode one captured block + classify its txs through the network's quarantined ledger view. */
  private Optional<String> validateBlock(String network, byte[] rawBlock, List<String> dsRows) {
    try {
      BlockView view = BlockView.decode(rawBlock);
      if (!view.isConway()) {
        return Optional.empty(); // only Conway is decodable here
      }
      ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
      LedgerView ledger = views.computeIfAbsent(network, k -> new LedgerView());
      String blockHash = HexFormat.of().formatHex(view.headerHash());
      long slot = view.header().slot();
      int accepted = 0;
      int doubleSpent = 0;
      int unresolved = 0;
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        Transaction tx = ConwayTx.decodeBody(bt.bodyBytes());
        String txId = HexFormat.of().formatHex(tx.txId());
        List<String> inputRefs = new ArrayList<>(tx.inputs().size());
        for (Transaction.Input in : tx.inputs()) {
          inputRefs.add(HexFormat.of().formatHex(in.txId()) + "#" + in.index());
        }
        LedgerView.Result r = ledger.classify(blockHash, txId, inputRefs, tx.outputs().size());
        switch (r.verdict()) {
          case ACCEPTED -> accepted++;
          case DOUBLE_SPENT -> {
            doubleSpent++;
            // Record the contended spend so the fork-aware pass can tell adversarial from fork
            // contention (whether the spending or contending block is a fork loser).
            dsRows.add(dsRow(network, blockHash, txId, r.contendingBlock(), slot));
          }
          case UNRESOLVED -> unresolved++;
        }
      }
      return Optional.of(
          row(
              network,
              blockHash,
              slot,
              view.header().blockNo(),
              body.transactions().size(),
              accepted,
              doubleSpent,
              unresolved));
    } catch (RuntimeException undecodable) {
      return Optional.empty(); // a single bad block never stalls the validator
    }
  }

  /**
   * One {@code sentry.tx_double_spend} row: a tx double-spending an input, naming the contender.
   */
  private static String dsRow(
      String network, String blockHash, String txId, String contendingBlock, long slot) {
    return "{\"network\":\""
        + network
        + "\",\"block_hash\":\""
        + blockHash
        + "\",\"tx_id\":\""
        + txId
        + "\",\"contending_block_hash\":\""
        + contendingBlock
        + "\",\"slot_no\":"
        + slot
        + ",\"detected_at\":"
        + (System.currentTimeMillis() / 1000)
        + "}";
  }

  private static String row(
      String network,
      String blockHash,
      long slot,
      long blockNo,
      int txCount,
      int accepted,
      int doubleSpent,
      int unresolved) {
    return "{\"network\":\""
        + network
        + "\",\"block_hash\":\""
        + blockHash
        + "\",\"slot_no\":"
        + slot
        + ",\"block_no\":"
        + blockNo
        + ",\"tx_count\":"
        + txCount
        + ",\"accepted\":"
        + accepted
        + ",\"double_spent\":"
        + doubleSpent
        + ",\"unresolved\":"
        + unresolved
        + ",\"validated_at\":"
        + (System.currentTimeMillis() / 1000)
        + "}";
  }

  private static void appendLines(Path file, List<String> rows) {
    try {
      Files.write(
          file,
          (String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("appending to " + file, e);
    }
  }

  /** Blocks validated so far (for the service log). */
  public synchronized long validatedCount() {
    return processedBlocks;
  }
}
