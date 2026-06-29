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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.sentry.enricher.CoordinatorEnricher.BodyFetcher;
import com.zw3rk.bean.sentry.event.BodyKeys;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.forktracker.BlockDag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Evolves a network's {@link LiveLedgerState} along the <b>winning chain</b> (ADR-0025 §1c): each
 * pass it rebuilds a {@link BlockDag} from the captured headers, takes its {@link
 * BlockDag#canonicalChain() canonical chain} (the furthest-ahead branch, losers skipped), and
 * brings the UTxO up to it — applying new blocks in consensus order and, on a reorg, rolling the
 * UTxO back to the fork point before applying the new branch.
 *
 * <p><b>How it stays node-correct on a fork.</b> The capture stream interleaves the eventual loser
 * and winner of a split; applying in capture order would spend outputs consensus orphans. Instead
 * the feed tracks the chain it has applied and, when the new canonical chain diverges from it (a
 * block it applied is no longer canonical), {@link LiveLedgerState#rollbackTo rolls back} to the
 * last common block and applies the canonical suffix. The block→body link is the captured {@code
 * block_header_seen} (the DAG: hash + prev + slot + block_no) joined to {@code block_body_seen}
 * (the coordinator object key) on the block hash.
 *
 * <p>Order is preserved: a canonical block whose body is not yet captured/available halts the pass
 * (retried next pass), never applied out of order. The winner is a passive vantage heuristic, not a
 * consensus verdict (see {@link BlockDag}); the #76 oracle is the standing correctness gate.
 */
public final class BlockEvolveFeed {

  private static final HexFormat HEX = HexFormat.of();

  private final Path eventLog;
  private final BodyFetcher fetcher;
  private final LiveLedgerState state;
  private final String network;

  /** The canonical-chain block hashes (hex) applied so far, in order — the feed's applied chain. */
  private final List<String> applied = new ArrayList<>();

  public BlockEvolveFeed(Path dataDir, BodyFetcher fetcher, LiveLedgerState state, String network) {
    this.eventLog = dataDir.resolve("events.cbor.log");
    this.fetcher = fetcher;
    this.state = state;
    this.network = network;
  }

  /**
   * Bring the UTxO up to the current winning chain (rolling back a reorg first if needed). Returns
   * how many blocks were applied this pass.
   */
  public synchronized int evolveOnce() {
    if (!Files.exists(eventLog)) {
      return 0;
    }
    BlockDag dag = new BlockDag(network);
    Map<String, String> bodyKey = new HashMap<>(); // blockHash hex -> coordinator object key
    CborEventLog.replay(
        eventLog,
        event -> {
          if (!event.network().equals(network)) {
            return;
          }
          switch (event.payload()) {
            case SentryPayload.BlockHeaderSeen h ->
                dag.addHeader(h.blockHash(), h.prevHash(), h.slotNo(), h.blockNo());
            case SentryPayload.ChainRollback r ->
                dag.recordRollback(HEX.formatHex(r.previousTipHash()));
            case SentryPayload.BlockBodySeen b -> {
              if (b.rawObjectKey() != null && !b.rawObjectKey().isBlank()) {
                bodyKey.putIfAbsent(HEX.formatHex(b.blockHash()), b.rawObjectKey());
              }
            }
            default -> {
              /* not a chain-plane event */
            }
          }
        });
    List<BlockDag.Node> canonical = dag.canonicalChain();

    handleReorg(canonical);

    int done = 0;
    for (int i = applied.size(); i < canonical.size(); i++) {
      BlockDag.Node node = canonical.get(i);
      // Already in the UTxO (a durable reopen resumed the tip past it, §5b) — record it as applied
      // without re-fetching the body (applyBlock would no-op it anyway, idempotent per point).
      if (node.slot() <= state.tip().map(LedgerPoint::slot).orElse(Long.MIN_VALUE)) {
        applied.add(node.hash());
        continue;
      }
      String key = bodyKey.get(node.hash());
      if (key == null) {
        break; // header seen but body not captured yet — preserve order, retry next pass
      }
      Optional<String> suffix = keySuffix(key);
      if (suffix.isEmpty()) {
        applied.add(node.hash());
        done++;
        continue;
      }
      Optional<byte[]> body = fetcher.apply(suffix.get());
      if (body.isEmpty()) {
        break; // not in R2 yet — preserve order, retry next pass
      }
      try {
        state.applyBlock(new LedgerPoint(node.slot(), HEX.parseHex(node.hash())), body.get());
      } catch (RuntimeException undecodable) {
        // A single undecodable block must not wedge the chain; advance past it (unapplied, so a tx
        // spending its outputs simply rejects at the tip until the gap is understood).
      }
      applied.add(node.hash());
      done++;
    }
    return done;
  }

  /**
   * If the new canonical chain diverges from what we have applied, roll the UTxO back to the last
   * common block (or the snapshot base) and drop the orphaned suffix from {@code applied}.
   */
  private void handleReorg(List<BlockDag.Node> canonical) {
    int common = 0;
    while (common < applied.size()
        && common < canonical.size()
        && applied.get(common).equals(canonical.get(common).hash())) {
      common++;
    }
    if (common >= applied.size()) {
      return; // applied is a prefix of canonical — a pure extension, no rollback
    }
    LedgerPoint forkPoint =
        common == 0
            ? state.basePoint().orElse(null)
            : new LedgerPoint(
                canonical.get(common - 1).slot(), HEX.parseHex(canonical.get(common - 1).hash()));
    if (forkPoint != null) {
      state.rollbackTo(
          forkPoint); // a deeper-than-window reorg is a no-op (honest Praos never does)
    }
    applied.subList(common, applied.size()).clear();
  }

  /** Distinct blocks applied (the length of the applied canonical chain). */
  public synchronized long appliedCount() {
    return applied.size();
  }

  /**
   * {@code raw/<network>/<tx|block>/<64-lowercase-hex>} → the coordinator path suffix.
   */
  private static Optional<String> keySuffix(String rawObjectKey) {
    return BodyKeys.publicSuffixForStoreKey(rawObjectKey);
  }
}
