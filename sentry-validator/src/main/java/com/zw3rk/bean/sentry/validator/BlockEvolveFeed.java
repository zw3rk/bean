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

import com.zw3rk.bean.sentry.enricher.CoordinatorEnricher.BodyFetcher;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Evolves a network's {@link LiveLedgerState} by the blocks the sentry captured (ADR-0024, the
 * runnable-service evolve path): replay the {@code block_body_seen} feed, fetch each block body
 * from the coordinator, and {@link LiveLedgerState#applyBlock apply} it — advancing the UTxO + tip
 * the dry-run validates against.
 *
 * <p>Blocks are applied <b>strictly in order</b> and the pass <b>halts at the first unavailable
 * body</b> (applying out of order would corrupt the UTxO chain); each distinct block (deduped by
 * object key — a block is seen by many sensors) is applied once. {@link
 * LiveLedgerState#applyBlock(byte[])} is idempotent per chain point, so a re-applied block is a
 * no-op.
 *
 * <p><b>Ordering caveat (first cut).</b> The captured stream is in capture order, which on a fork
 * briefly differs from the winning-chain order; applying in capture order can momentarily diverge
 * from the node on a (rare, shallow) fork. The winning-chain order from the fork tracker is the
 * refinement; the #76 cross-check oracle is the standing correctness gate. The offset is in-memory
 * (a restart re-bootstraps the snapshot UTxO and re-applies); durable resume via LSM-reopen is the
 * matching refinement (see [[utxo-lsm-engine-status]]).
 */
public final class BlockEvolveFeed {

  private final Path eventLog;
  private final BodyFetcher fetcher;
  private final LiveLedgerState state;
  private final String network;
  private long applied; // contiguous distinct blocks already applied (in-memory offset)

  public BlockEvolveFeed(Path dataDir, BodyFetcher fetcher, LiveLedgerState state, String network) {
    this.eventLog = dataDir.resolve("events.cbor.log");
    this.fetcher = fetcher;
    this.state = state;
    this.network = network;
  }

  /**
   * Apply the next not-yet-applied distinct blocks for this network; returns how many were applied.
   */
  public synchronized int evolveOnce() {
    if (!Files.exists(eventLog)) {
      return 0;
    }
    // Distinct block bodies for this network, in first-seen order (dedup the multi-sensor repeats).
    Set<String> keys = new LinkedHashSet<>();
    CborEventLog.replay(
        eventLog,
        event -> {
          if (event.network().equals(network)
              && event.payload() instanceof SentryPayload.BlockBodySeen b
              && b.rawObjectKey() != null
              && !b.rawObjectKey().isBlank()) {
            keys.add(b.rawObjectKey());
          }
        });
    List<String> ordered = new ArrayList<>(keys);

    int done = 0;
    for (long i = applied; i < ordered.size(); i++) {
      Optional<byte[]> body = fetcher.apply(keySuffix(ordered.get((int) i)));
      if (body.isEmpty()) {
        break; // not in R2 yet — preserve order, retry next pass
      }
      try {
        state.applyBlock(body.get());
      } catch (RuntimeException undecodable) {
        // A single undecodable block must not wedge the chain; advance past it (it is not applied,
        // so a tx spending its outputs will simply reject at the tip until the gap is understood).
      }
      applied = i + 1;
      done++;
    }
    return done;
  }

  /** Distinct blocks applied so far (for the service log). */
  public synchronized long appliedCount() {
    return applied;
  }

  /**
   * {@code raw/<network>/<kind>/<id>} → the coordinator path suffix (mirrors CoordinatorEnricher).
   */
  private static String keySuffix(String rawObjectKey) {
    return rawObjectKey.startsWith("raw/") ? rawObjectKey.substring("raw/".length()) : rawObjectKey;
  }
}
