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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.node.forge.SentryChainWindowClient.Block;
import com.zw3rk.bean.node.forge.SentryChainWindowClient.Snapshot;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A {@link ForgeAdoptionOracle} backed by the sentry fleet's passive fork oracle ({@code GET
 * /v1/chain}, {@link SentryChainWindowClient}) instead of Koios/KleioScan (Phase 3 consumer C).
 *
 * <p><b>This is a SHADOW oracle</b> — {@link SentryAdoptionMain} runs it into its own {@code
 * forge-adoption-sentry-<net>.csv}, kept separate from the authoritative {@code
 * forge-adoption-authoritative-<net>.csv} Koios/KleioScan produces. Nothing reads it as truth yet;
 * it exists to be diffed against the authoritative verdicts over an epoch before it is trusted.
 *
 * <p><b>One fetch, cached for the instance's lifetime.</b> Unlike the per-block-HTTP
 * Koios/KleioScan oracles, {@code /v1/chain} returns a whole windowed view in one call — so the
 * window is fetched lazily on the first {@link #verdict} and reused for every subsequent call.
 * Re-fetching per block would be both wasteful and pointless: the window does not change fast
 * enough within one CLI run to matter, and the endpoint is rate-limited by a beta gate, not a query
 * budget.
 *
 * <p><b>Fail-soft is the contract</b> (mirrors {@link ForgeAdoptionOracle}): if the one fetch
 * fails, every {@link #verdict} call for this instance's lifetime returns {@link
 * AdoptionStatus#UNKNOWN} — a dead or unreachable sentry fleet must never manufacture a false
 * {@link AdoptionStatus#ORPHANED}. The verdict rule below is deliberately conservative about when
 * it is willing to say ORPHANED at all:
 *
 * <ol>
 *   <li>Empty window / fetch failed → {@code UNKNOWN}.
 *   <li>Hash on the canonical spine <b>and</b> settled ({@code bestBlockNo() - blockNo >=
 *       settleDepth}) → {@code ADOPTED}.
 *   <li>Hash present in the window, <b>not</b> on the spine, settled, <b>and</b> some other block
 *       at the same height <b>is</b> on the spine (a sibling won the height) → {@code ORPHANED}.
 *   <li>Hash present but not yet settled (too close to {@link ChainDag#bestBlockNo()}) → {@code
 *       UNKNOWN} (pending — still could win).
 *   <li>Hash absent from the window → {@code UNKNOWN}. A passive sentry "never seen" is <b>not</b>
 *       an authoritative "not on chain": the fetch is bounded to at most a 6-hour window (see
 *       {@link SentryChainWindowClient#fetch}), so a genuinely older/settled block can be
 *       legitimately outside it — absence proves nothing.
 * </ol>
 *
 * <p>Input hashes are normalized (trimmed, {@code 0x}-stripped, lower-cased) before lookup,
 * matching the lower-hex {@code block_hash} format {@code /v1/chain} reports.
 */
public final class SentryAdoptionOracle implements ForgeAdoptionOracle {

  /** Default fetch window: 360 minutes — {@link SentryChainWindowClient}'s maximum reach. */
  public static final int DEFAULT_MINUTES = 360;

  private final String network;
  private final SentryChainWindowClient client;
  private final int minutes;

  // Lazy, memoized single fetch (documented mutable state — see the class javadoc: re-fetching per
  // verdict() would be wasteful and the window is stable within one CLI run). `result` starts null
  // ("not yet attempted") and is assigned exactly once, inside `fetchLock`, to a non-null
  // FetchResult
  // (success or FetchResult.FAILED) — so after the first assignment every reader sees a fully
  // formed,
  // immutable snapshot with no further synchronization needed (safe publication via the volatile
  // field).
  private volatile FetchResult result;
  private final Object fetchLock = new Object();

  public SentryAdoptionOracle(String network, SentryChainWindowClient client, int minutes) {
    this.network = Objects.requireNonNull(network, "network");
    this.client = Objects.requireNonNull(client, "client");
    this.minutes = minutes;
  }

  /**
   * As {@link #SentryAdoptionOracle(String, SentryChainWindowClient, int)} with {@link
   * #DEFAULT_MINUTES}.
   */
  public SentryAdoptionOracle(String network, SentryChainWindowClient client) {
    this(network, client, DEFAULT_MINUTES);
  }

  @Override
  public AdoptionStatus verdict(long blockNo, String forgedHashHex) {
    if (forgedHashHex == null || forgedHashHex.isBlank()) {
      return AdoptionStatus.UNKNOWN;
    }
    FetchResult r = ensureFetched();
    if (r.failed()) {
      return AdoptionStatus.UNKNOWN;
    }
    Dag dag = r.dag();
    if (dag.bestTip().isEmpty()) {
      // Rule 1: an empty window has nothing authoritative to say about any hash.
      return AdoptionStatus.UNKNOWN;
    }
    String hash = normalizeHash(forgedHashHex);
    Optional<Block> block = dag.block(hash);
    if (block.isEmpty()) {
      // Rule 5: absence from a bounded window is not an authoritative "not on chain".
      return AdoptionStatus.UNKNOWN;
    }
    boolean settled = dag.bestBlockNo() - blockNo >= r.settleDepth();
    if (dag.onSpine(hash)) {
      // Rule 2 / 4: on the canonical spine — ADOPTED only once settled, else still pending.
      return settled ? AdoptionStatus.ADOPTED : AdoptionStatus.UNKNOWN;
    }
    // Rule 3: off-spine is only an authoritative ORPHANED once settled AND a sibling at the same
    // height won the spine — an unsettled or heightless-on-spine off-spine block stays UNKNOWN
    // rather than risk a false orphan.
    if (settled && r.spineBlockNumbers().contains(blockNo)) {
      return AdoptionStatus.ORPHANED;
    }
    return AdoptionStatus.UNKNOWN;
  }

  /**
   * Normalize to the map key: trimmed, {@code 0x}-stripped, lowercase (matches the wire format).
   */
  private static String normalizeHash(String hash) {
    String h = hash.trim();
    if (h.startsWith("0x") || h.startsWith("0X")) {
      h = h.substring(2);
    }
    return h.toLowerCase(Locale.ROOT);
  }

  /** Double-checked-locking memoization of the single {@code /v1/chain} fetch. */
  private FetchResult ensureFetched() {
    FetchResult r = result;
    if (r != null) {
      return r;
    }
    synchronized (fetchLock) {
      r = result;
      if (r != null) {
        return r;
      }
      r = fetchOnce();
      result = r;
      return r;
    }
  }

  private FetchResult fetchOnce() {
    try {
      Snapshot snapshot = client.fetch(network, minutes);
      Dag dag = Dag.of(snapshot.blocks());
      return new FetchResult(dag, snapshot.settleDepth(), spineBlockNumbersOf(dag));
    } catch (IOException e) {
      // Fail-soft (the class contract): a dead/unreachable oracle never manufactures a false
      // ORPHANED — every verdict() for the rest of this instance's life returns UNKNOWN.
      return FetchResult.FAILED;
    }
  }

  /** The set of chain heights ({@code blockNo}) that have a block on the canonical spine. */
  private static Set<Long> spineBlockNumbersOf(Dag dag) {
    Set<Long> out = new HashSet<>();
    for (String hash : dag.canonicalSpine()) {
      dag.block(hash).ifPresent(b -> out.add(b.blockNo()));
    }
    return Set.copyOf(out);
  }

  /**
   * The outcome of the one-time {@code /v1/chain} fetch: either a usable DAG, or a failure marker.
   */
  private record FetchResult(Dag dag, int settleDepth, Set<Long> spineBlockNumbers) {
    static final FetchResult FAILED = new FetchResult(null, 0, Set.of());

    boolean failed() {
      return dag == null;
    }
  }

  /** Narrow immutable prev-hash DAG for the adoption decision. */
  private record Dag(
      Map<String, Block> byHash, Optional<Block> bestTip, Set<String> canonicalSpine) {

    private static final Comparator<Block> BEST_TIP_ORDER =
        Comparator.comparingLong(Block::blockNo)
            .thenComparingLong(Block::slot)
            .thenComparing(Block::hash);

    static Dag of(List<Block> blocks) {
      Map<String, Block> indexed = new LinkedHashMap<>();
      for (Block block : blocks) {
        indexed.put(block.hash(), block);
      }
      Map<String, Block> frozen = Map.copyOf(indexed);
      Optional<Block> tip = frozen.values().stream().max(BEST_TIP_ORDER);
      Set<String> spine = new LinkedHashSet<>();
      if (tip.isPresent()) {
        String cursor = tip.get().hash();
        while (frozen.containsKey(cursor) && spine.add(cursor)) {
          cursor = frozen.get(cursor).prevHash();
        }
      }
      return new Dag(frozen, tip, Set.copyOf(spine));
    }

    Optional<Block> block(String hash) {
      return Optional.ofNullable(byHash.get(hash));
    }

    long bestBlockNo() {
      return bestTip.map(Block::blockNo).orElse(-1L);
    }

    boolean onSpine(String hash) {
      return canonicalSpine.contains(hash);
    }
  }
}
