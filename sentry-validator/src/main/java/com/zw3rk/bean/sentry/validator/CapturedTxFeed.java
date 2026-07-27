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

import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.sentry.body.BodyFetcher;
import com.zw3rk.bean.sentry.body.HttpBodyFetcher;
import com.zw3rk.bean.sentry.event.BodyKeys;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The deep validator's <b>captured-tx ingestion</b> (ADR-0025, #87): replay the captured {@code
 * events.cbor.log}, fetch each {@code tx_body_seen}'s body from the coordinator (R2), prevalidate
 * the standalone {@code [body, wits, valid, aux]} envelope through {@link
 * LedgerTransactionProjection#fromStandalone}, derive its transaction id, and hand the exact
 * standalone bytes to a {@link Sink} for validation.
 *
 * <p>It is the tx-level analogue of {@code sentry-enricher}'s {@code SentryValidator} block feed
 * and reuses its coordinator client ({@link BodyFetcher} / {@link HttpBodyFetcher}; the {@code
 * raw/} key suffix transform is mirrored locally). Two deliberate differences from the block feed:
 *
 * <ul>
 *   <li><b>No ordering constraint.</b> A captured tx is judged independently against the tip, so an
 *       unavailable body is <em>skipped</em> (retried next pass), not a halt — there is no UTxO
 *       chain to corrupt by processing out of order.
 *   <li><b>Dedup by object key.</b> A tx seen by ~N sensors yields N {@code tx_body_seen} events
 *       for the same body; each distinct key is processed once.
 * </ul>
 *
 * <p>Marking discipline: a body that is <em>present but undecodable</em> is marked processed (it
 * never decodes, so retrying is pointless); a body that is <em>absent</em> (fetch empty) is left
 * unmarked (it may yet land in R2); a {@link Sink} that throws leaves the key unmarked (the verdict
 * is retried). The {@code processed} set is persisted so a restart resumes rather than
 * re-ingesting.
 */
public final class CapturedTxFeed {

  /**
   * A captured transaction ready for validation: its network, real txid (hex), and exact standalone
   * envelope. The mutable bytes are copied at construction and access.
   */
  public record CapturedTx(String network, String txId, byte[] standaloneCbor) {
    public CapturedTx {
      network = Objects.requireNonNull(network, "network");
      txId = Objects.requireNonNull(txId, "txId");
      standaloneCbor = Objects.requireNonNull(standaloneCbor, "standaloneCbor").clone();
    }

    @Override
    public byte[] standaloneCbor() {
      return standaloneCbor.clone();
    }
  }

  /** Consumer of captured standalone txs (the dry-run validator). May throw to request a retry. */
  @FunctionalInterface
  public interface Sink {
    void accept(CapturedTx tx);
  }

  /** Bound the work per pass so the backlog drains progressively. */
  private static final int MAX_PER_PASS = 1000;

  private final Path eventLog;
  private final Path processedFile;
  private final Set<String> processed = new HashSet<>(); // rawObjectKeys already ingested
  private final BodyFetcher fetcher;

  public CapturedTxFeed(Path dataDir, Path stateDir, BodyFetcher fetcher) {
    this.eventLog = dataDir.resolve("events.cbor.log");
    try {
      Files.createDirectories(stateDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating feed state dir " + stateDir, e);
    }
    this.processedFile = stateDir.resolve("tx-processed.txt");
    this.fetcher = fetcher;
    loadProcessed();
  }

  /**
   * Ingest the next batch of not-yet-seen captured txs, handing each decoded tx to {@code sink}.
   * Returns how many bodies were processed this pass (decoded-and-sunk plus
   * present-but-undecodable).
   */
  public synchronized int drainOnce(Sink sink) {
    if (!Files.exists(eventLog)) {
      return 0;
    }
    // Distinct, not-yet-processed tx bodies in first-seen order (dedup the multi-sensor repeats).
    LinkedHashMap<String, String> keyToNetwork = new LinkedHashMap<>();
    CborEventLog.replay(
        eventLog,
        event -> {
          if (event.payload() instanceof SentryPayload.TxBodySeen t
              && t.rawObjectKey() != null
              && !t.rawObjectKey().isBlank()
              && !processed.contains(t.rawObjectKey())) {
            keyToNetwork.putIfAbsent(t.rawObjectKey(), event.network());
          }
        });

    int done = 0;
    for (Map.Entry<String, String> e : keyToNetwork.entrySet()) {
      if (done >= MAX_PER_PASS) {
        break;
      }
      Optional<String> suffix = keySuffix(e.getKey());
      if (suffix.isEmpty()) {
        markProcessed(e.getKey());
        done++;
        continue;
      }
      Optional<byte[]> body = fetcher.apply(suffix.get());
      if (body.isEmpty()) {
        continue; // not in R2 yet — order-independent, so skip and retry next pass (not a halt)
      }
      LedgerTransactionProjection.TransactionView projected;
      try {
        projected = LedgerTransactionProjection.fromStandalone(body.get());
      } catch (RuntimeException undecodable) {
        markProcessed(e.getKey()); // present but never decodes — don't retry forever
        done++;
        continue;
      }
      String txId = HexFormat.of().formatHex(projected.txId());
      sink.accept(
          new CapturedTx(
              e.getValue(), txId, projected.standaloneCbor())); // may throw → key left unmarked
      markProcessed(e.getKey());
      done++;
    }
    return done;
  }

  /** Distinct captured-tx bodies ingested so far (for the service log). */
  public synchronized long processedCount() {
    return processed.size();
  }

  /**
   * {@code raw/<network>/<tx|block>/<64-lowercase-hex>} → the coordinator path suffix {@code
   * <network>/<kind>/<id>}.
   */
  private static Optional<String> keySuffix(String rawObjectKey) {
    return BodyKeys.publicSuffixForStoreKey(rawObjectKey);
  }

  private void loadProcessed() {
    if (Files.exists(processedFile)) {
      try {
        processed.addAll(Files.readAllLines(processedFile, StandardCharsets.UTF_8));
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + processedFile, e);
      }
    }
  }

  private void markProcessed(String key) {
    processed.add(key);
    try {
      Files.writeString(
          processedFile,
          key + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("appending to " + processedFile, e);
    }
  }
}
