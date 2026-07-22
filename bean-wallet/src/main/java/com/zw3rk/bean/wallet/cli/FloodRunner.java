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
package com.zw3rk.bean.wallet.cli;

import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * The {@code flood} load-generator's execution engine — split out of {@link WalletCliMain} (which
 * stays limited to CLI dispatch + argument parsing) once {@code --chains} concurrency (P2) pushed
 * the combined logic past the project's ~1000-line file guideline.
 *
 * <p><b>Two chaining shapes</b>, sharing one per-hop loop ({@link #runChain}):
 *
 * <ul>
 *   <li><b>Single chain</b> ({@code --chains} omitted or {@code 1}) — the original sequential
 *       behaviour, byte-identical output to the pre-P2 implementation: one N2C connection, one
 *       working UTxO, forward-chained hop by hop.
 *   <li><b>N concurrent chains</b> ({@code --chains N > 1}, P2) — seeded from the N largest UTxOs
 *       at the flood address, each run on its <em>own</em> N2C connection + a virtual thread. Each
 *       chain gets its own connection deliberately: the mux/mini-protocol state machine a real
 *       {@code NodeSession} drives is sequential per connection, not designed for concurrent
 *       callers, so sharing one session across chains would risk corrupting the wire framing —
 *       independent connections are both simpler and the only safe option, and incidentally mirror
 *       how N independent load-test clients would really hit a busy node. Counters are aggregated
 *       thread-safely via {@link FloodAggregate} (lock-free {@link LongAdder}s + a CAS-gated
 *       combined progress line) and reported in one combined final summary.
 * </ul>
 *
 * <p>Per-chain recovery (reject → re-anchor → retry, bounded by {@link
 * #FLOOD_MAX_CONSECUTIVE_RECOVERIES}) is kept intact per chain in both paths. <b>Known limitation
 * in multi-chain mode:</b> a recovery re-query fetches the FULL UTxO set at the shared flood
 * address, which may include another chain's current frontier — a chain could in principle
 * re-anchor onto a UTxO another chain is about to spend. This is self-healing (the loser simply
 * gets rejected and recovers again, bounded by the same consecutive-recovery cap) rather than
 * silently incorrect, and is expected to be rare relative to the reason recoveries exist at all (a
 * transient mempool/forge visibility race) — but it is a real, documented trade-off, not a
 * proven-absent race.
 *
 * <p><b>Independent mode</b> ({@code --independent}, P3 — see
 * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §5, hypothesis H4): a third
 * shape, sharing this class's plumbing (connections-per-worker, {@link FloodAggregate}, pacing,
 * bounded recovery) but NOT {@link #runChain}'s forward-chaining loop — {@link
 * #runIndependentChain} instead. Every hop spends a distinct, pre-existing UTxO popped off a
 * worklist (never the previous hop's own output), so submitted txs have no producer-order
 * dependency on each other — the RCA's predicted fix for the deep self-chain's adversarial
 * drain-throttle. {@code --chains N} still means N workers, but partitions the UTxO worklist
 * round-robin across them ({@link #partitionRoundRobin}) instead of seeding one chain per largest
 * UTxO, so no two workers can ever be handed the same UTxO (no cross-worker double-spend by
 * construction, not just self-healing recovery as in the chained multi-chain case above).
 */
final class FloodRunner {

  private static final HexFormat HEX = HexFormat.of();

  private FloodRunner() {}

  /**
   * Progress line + final-summary cadence: print a progress line roughly this often (ms), never
   * more than once per hop (single-chain) or once per window across all chains (aggregate).
   */
  private static final long FLOOD_PROGRESS_INTERVAL_MS = 5_000;

  /**
   * Bound on consecutive recoveries (reject → re-anchor → retry) with no intervening accepted
   * submit before a chain gives up. Guards against a genuinely rejecting node (bad key, wrong
   * network, a real double-spend) spinning forever — as opposed to the transient mempool/forge
   * visibility race this whole mechanism exists to ride out, which self-heals within a handful of
   * attempts.
   */
  private static final int FLOOD_MAX_CONSECUTIVE_RECOVERIES = 5;

  /**
   * Wait after a reject, before re-querying the on-ledger UTxO set, to let the node's mempool/forge
   * settle — so the re-query has a fair chance of seeing the tx that raced it. Applied via {@link
   * WalletCliMain.Clock#sleep}, so tests inject a virtual clock and stay instant.
   */
  private static final long FLOOD_RECOVER_SETTLE_MS = 1_000;

  /**
   * Everything {@code WalletCliMain.flood} needs to hand off to this runner — bundled into one
   * record so the single-chain/multi-chain entry points don't carry a 13-parameter signature.
   * {@code skey}/{@code addr} are defensively copied (compact constructor) per this codebase's
   * record convention.
   */
  record Request(
      WalletCliMain.NodeSessionFactory factory,
      PrintStream out,
      WalletCliMain.Clock clock,
      Path socket,
      long magic,
      byte[] skey,
      byte[] addr,
      String addrBech,
      double rate,
      long durationSeconds,
      long amount,
      OptionalLong feeOverride,
      boolean rollForward,
      int chains,
      boolean independent) {
    Request {
      skey = skey.clone();
      addr = addr.clone();
    }
  }

  /** One chain's terminal counts + why it stopped + the UTxO it ended on. */
  private record ChainSummary(
      long submitted,
      long accepted,
      long rejected,
      long recoveries,
      long totalFee,
      String stopReason,
      boolean gaveUp,
      CoinSelector.Utxo finalWorking) {}

  /**
   * Thread-safe aggregate counters + a CAS-gated progress-print for concurrent {@code --chains > 1}
   * flood chains. Scoped to a single {@link #runMulti} invocation — not persistent/global state:
   * each chain's virtual thread increments its own hops via lock-free adders (no shared mutable
   * state beyond these atomics, and no locks on the hot path), and {@code lastProgressMs}'s
   * compare-and-set ensures exactly one thread prints the combined progress line per {@link
   * #FLOOD_PROGRESS_INTERVAL_MS} window instead of N threads racing to print it.
   */
  private static final class FloodAggregate {
    final LongAdder submitted = new LongAdder();
    final LongAdder accepted = new LongAdder();
    final LongAdder rejected = new LongAdder();
    final LongAdder recoveries = new LongAdder();
    final LongAdder totalFee = new LongAdder();
    final AtomicLong lastProgressMs;
    final int chainCount;

    FloodAggregate(long startMs, int chainCount) {
      this.lastProgressMs = new AtomicLong(startMs);
      this.chainCount = chainCount;
    }
  }

  /**
   * Entry point from {@link WalletCliMain#flood}: dispatch to the single-/multi-chain path, or (P3)
   * the independent-mode path — {@code --independent} and {@code --roll-forward} are mutually
   * exclusive (validated in {@code WalletCliMain.flood} before this is reached), so there is no
   * ambiguity about which shape a given {@link Request} wants.
   */
  static int run(Request req) throws Exception {
    // Checked ONCE up front, like buildBraid — buildFloodHop*/buildFloodRollHop* skip this per hop.
    PaymentTxBuilder.requireKeyOwnsAddress(req.skey(), req.addr(), "--addr");
    long intervalMs = Math.max(0, Math.round(1000.0 / req.rate()));
    long durationMs = req.durationSeconds() * 1000;
    if (req.independent()) {
      return req.chains() <= 1
          ? runSingleIndependent(req, intervalMs, durationMs)
          : runMultiIndependent(req, intervalMs, durationMs);
    }
    return req.chains() <= 1
        ? runSingle(req, intervalMs, durationMs)
        : runMulti(req, intervalMs, durationMs);
  }

  // --- single chain (chains omitted or 1) — output is byte-identical to the pre-P2 shape ---

  private static int runSingle(Request req, long intervalMs, long durationMs) throws Exception {
    try (NodeSession session = req.factory().connect(req.socket(), req.magic())) {
      // ONE query at start; every subsequent hop forward-chains off the prior tx's own remainder
      // output — never re-queried — UNLESS a submit is REJECTED (see runChain's recovery branch).
      List<CoinSelector.Utxo> utxos = session.utxosAt(req.addr());
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      req.out().printf("addr %s: %d UTxO(s), total %s%n", req.addrBech(), utxos.size(), ada(total));
      CoinSelector.Utxo seed =
          utxos.stream()
              .max(Comparator.comparingLong(CoinSelector.Utxo::lovelace))
              .orElseThrow(() -> new IllegalStateException("no UTxO at the flood address"));

      ProtocolParams params =
          req.feeOverride().isPresent() ? null : WalletCliMain.resolveProtocolParams(session);
      String feeMode = req.feeOverride().isPresent() ? "manual" : "auto";
      req.out()
          .printf(
              "flood: rate %.3f tx/s, duration %ds, amount %s, fee %s%n",
              req.rate(), req.durationSeconds(), ada(req.amount()), feeMode);

      long startMs = req.clock().nowMillis();
      ChainSummary s =
          runChain(
              session,
              req.addr(),
              req.skey(),
              req.rollForward(),
              req.amount(),
              req.feeOverride(),
              params,
              req.clock(),
              startMs,
              durationMs,
              intervalMs,
              seed,
              req.out(),
              "",
              null);

      long endMs = req.clock().nowMillis();
      double elapsedS = (endMs - startMs) / 1000.0;
      if (s.stopReason() != null) {
        req.out().println("flood: " + s.stopReason());
      }
      req.out()
          .printf(
              "flood done: %d submitted (%d accepted, %d rejected, %d recoveries) over %.1fs ="
                  + " %.2f tx/s (target %.2f) · fees ~%s · remaining UTxO %s%n",
              s.submitted(),
              s.accepted(),
              s.rejected(),
              s.recoveries(),
              elapsedS,
              achievedRate(s.submitted(), endMs - startMs),
              req.rate(),
              ada(s.totalFee()),
              ada(s.finalWorking().lovelace()));
      return s.gaveUp() ? 2 : 0;
    }
  }

  // --- multi chain (--chains N > 1, P2) ---

  private static int runMulti(Request req, long intervalMs, long durationMs) throws Exception {
    List<CoinSelector.Utxo> seeds;
    ProtocolParams params;
    try (NodeSession discovery = req.factory().connect(req.socket(), req.magic())) {
      List<CoinSelector.Utxo> utxos = discovery.utxosAt(req.addr());
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      req.out().printf("addr %s: %d UTxO(s), total %s%n", req.addrBech(), utxos.size(), ada(total));
      // The N largest UTxOs seed N independent chains — distinct seeds by construction, so no two
      // chains start from the same input (no cross-chain coordination needed on the happy path).
      seeds =
          utxos.stream()
              .sorted(Comparator.comparingLong(CoinSelector.Utxo::lovelace).reversed())
              .limit(req.chains())
              .toList();
      params =
          req.feeOverride().isPresent() ? null : WalletCliMain.resolveProtocolParams(discovery);
    }

    if (seeds.isEmpty()) {
      req.out().println("flood: no UTxO at the flood address — nothing to do");
      return 0;
    }
    if (seeds.size() < req.chains()) {
      req.out()
          .printf(
              "flood: requested --chains %d but only %d UTxO(s) available — using %d%n",
              req.chains(), seeds.size(), seeds.size());
    }
    String feeMode = req.feeOverride().isPresent() ? "manual" : "auto";
    req.out()
        .printf(
            "flood: rate %.3f tx/s per chain, duration %ds, amount %s, fee %s, chains %d%n",
            req.rate(), req.durationSeconds(), ada(req.amount()), feeMode, seeds.size());

    long startMs = req.clock().nowMillis();
    FloodAggregate agg = new FloodAggregate(startMs, seeds.size());
    List<ChainSummary> summaries;

    // Each chain gets its OWN connection + virtual thread — see the class javadoc for why a shared
    // session is not an option.
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<ChainSummary>> futures = new ArrayList<>(seeds.size());
      for (int i = 0; i < seeds.size(); i++) {
        CoinSelector.Utxo seed = seeds.get(i);
        String tag = "[chain " + (i + 1) + "/" + seeds.size() + "] ";
        futures.add(
            pool.submit(
                () -> {
                  try (NodeSession chainSession =
                      req.factory().connect(req.socket(), req.magic())) {
                    return runChain(
                        chainSession,
                        req.addr(),
                        req.skey(),
                        req.rollForward(),
                        req.amount(),
                        req.feeOverride(),
                        params,
                        req.clock(),
                        startMs,
                        durationMs,
                        intervalMs,
                        seed,
                        req.out(),
                        tag,
                        agg);
                  }
                }));
      }
      summaries = new ArrayList<>(futures.size());
      for (Future<ChainSummary> f : futures) {
        summaries.add(f.get());
      }
    }

    long endMs = req.clock().nowMillis();
    double elapsedS = (endMs - startMs) / 1000.0;
    for (int i = 0; i < summaries.size(); i++) {
      ChainSummary s = summaries.get(i);
      if (s.stopReason() != null) {
        req.out().printf("flood: [chain %d/%d] %s%n", i + 1, summaries.size(), s.stopReason());
      }
    }
    long totalSubmitted = agg.submitted.sum();
    long remainingTotal = summaries.stream().mapToLong(s -> s.finalWorking().lovelace()).sum();
    boolean anyGaveUp = summaries.stream().anyMatch(ChainSummary::gaveUp);

    req.out()
        .printf(
            "flood done: %d submitted (%d accepted, %d rejected, %d recoveries) over %.1fs ="
                + " %.2f tx/s aggregate (target %.2f tx/s/chain × %d chains) · fees ~%s ·"
                + " remaining UTxO (sum) %s%n",
            totalSubmitted,
            agg.accepted.sum(),
            agg.rejected.sum(),
            agg.recoveries.sum(),
            elapsedS,
            achievedRate(totalSubmitted, endMs - startMs),
            req.rate(),
            summaries.size(),
            ada(agg.totalFee.sum()),
            ada(remainingTotal));
    return anyGaveUp ? 2 : 0;
  }

  // --- independent mode (P3, --independent): single worker / N partitioned workers ---
  //
  // See the class javadoc's "Independent mode" section for why this gets its OWN dispatch +
  // per-hop loop rather than a branch inside runSingle/runMulti/runChain: the "advance" step (pop a
  // fresh UTxO off a worklist vs. derive the next input from this hop's own output) is different
  // enough at nearly every line that folding it into the chained path would read worse than a
  // parallel, equally-sized pair of methods.

  private static int runSingleIndependent(Request req, long intervalMs, long durationMs)
      throws Exception {
    try (NodeSession session = req.factory().connect(req.socket(), req.magic())) {
      List<CoinSelector.Utxo> utxos = session.utxosAt(req.addr());
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      req.out().printf("addr %s: %d UTxO(s), total %s%n", req.addrBech(), utxos.size(), ada(total));
      if (utxos.isEmpty()) {
        req.out().println("flood: no UTxO at the flood address — nothing to do");
        return 0;
      }
      req.out()
          .printf(
              "independent: %d spendable UTxO(s) at %s -> up to %d tx(s)%n",
              utxos.size(), req.addrBech(), utxos.size());

      ProtocolParams params =
          req.feeOverride().isPresent() ? null : WalletCliMain.resolveProtocolParams(session);
      String feeMode = req.feeOverride().isPresent() ? "manual" : "auto";
      req.out()
          .printf(
              "flood: rate %.3f tx/s, duration %ds, fee %s, mode independent%n",
              req.rate(), req.durationSeconds(), feeMode);

      long startMs = req.clock().nowMillis();
      ChainSummary s =
          runIndependentChain(
              session,
              req.addr(),
              req.skey(),
              req.feeOverride(),
              params,
              req.clock(),
              startMs,
              durationMs,
              intervalMs,
              new ArrayDeque<>(utxos),
              req.out(),
              "",
              null);

      long endMs = req.clock().nowMillis();
      double elapsedS = (endMs - startMs) / 1000.0;
      if (s.stopReason() != null) {
        req.out().println("flood: " + s.stopReason());
      }
      req.out()
          .printf(
              "flood done: %d submitted (%d accepted, %d rejected, %d recoveries) over %.1fs ="
                  + " %.2f tx/s (target %.2f) · fees ~%s · remaining UTxO %s%n",
              s.submitted(),
              s.accepted(),
              s.rejected(),
              s.recoveries(),
              elapsedS,
              achievedRate(s.submitted(), endMs - startMs),
              req.rate(),
              ada(s.totalFee()),
              ada(s.finalWorking().lovelace()));
      return s.gaveUp() ? 2 : 0;
    }
  }

  private static int runMultiIndependent(Request req, long intervalMs, long durationMs)
      throws Exception {
    List<CoinSelector.Utxo> utxos;
    ProtocolParams params;
    try (NodeSession discovery = req.factory().connect(req.socket(), req.magic())) {
      utxos = discovery.utxosAt(req.addr());
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      req.out().printf("addr %s: %d UTxO(s), total %s%n", req.addrBech(), utxos.size(), ada(total));
      params =
          req.feeOverride().isPresent() ? null : WalletCliMain.resolveProtocolParams(discovery);
    }

    if (utxos.isEmpty()) {
      req.out().println("flood: no UTxO at the flood address — nothing to do");
      return 0;
    }

    // Round-robin partition — never a shared UTxO between two workers, so (unlike the chained
    // multi-chain path's recovery-time caveat) there is no double-spend race to self-heal from.
    List<Deque<CoinSelector.Utxo>> partitions = partitionRoundRobin(utxos, req.chains());
    if (partitions.size() < req.chains()) {
      req.out()
          .printf(
              "flood: requested --chains %d but only %d UTxO(s) available — using %d%n",
              req.chains(), utxos.size(), partitions.size());
    }
    String feeMode = req.feeOverride().isPresent() ? "manual" : "auto";
    req.out()
        .printf(
            "independent: %d spendable UTxO(s) at %s, partitioned across %d chain(s) -> up to %d"
                + " tx(s)%n",
            utxos.size(), req.addrBech(), partitions.size(), utxos.size());
    req.out()
        .printf(
            "flood: rate %.3f tx/s per chain, duration %ds, fee %s, chains %d, mode independent%n",
            req.rate(), req.durationSeconds(), feeMode, partitions.size());

    long startMs = req.clock().nowMillis();
    FloodAggregate agg = new FloodAggregate(startMs, partitions.size());
    List<ChainSummary> summaries;

    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<ChainSummary>> futures = new ArrayList<>(partitions.size());
      for (int i = 0; i < partitions.size(); i++) {
        Deque<CoinSelector.Utxo> mine = partitions.get(i);
        String tag = "[chain " + (i + 1) + "/" + partitions.size() + "] ";
        futures.add(
            pool.submit(
                () -> {
                  try (NodeSession chainSession =
                      req.factory().connect(req.socket(), req.magic())) {
                    return runIndependentChain(
                        chainSession,
                        req.addr(),
                        req.skey(),
                        req.feeOverride(),
                        params,
                        req.clock(),
                        startMs,
                        durationMs,
                        intervalMs,
                        mine,
                        req.out(),
                        tag,
                        agg);
                  }
                }));
      }
      summaries = new ArrayList<>(futures.size());
      for (Future<ChainSummary> f : futures) {
        summaries.add(f.get());
      }
    }

    long endMs = req.clock().nowMillis();
    double elapsedS = (endMs - startMs) / 1000.0;
    for (int i = 0; i < summaries.size(); i++) {
      ChainSummary s = summaries.get(i);
      if (s.stopReason() != null) {
        req.out().printf("flood: [chain %d/%d] %s%n", i + 1, summaries.size(), s.stopReason());
      }
    }
    long totalSubmitted = agg.submitted.sum();
    long remainingTotal = summaries.stream().mapToLong(s -> s.finalWorking().lovelace()).sum();
    boolean anyGaveUp = summaries.stream().anyMatch(ChainSummary::gaveUp);

    req.out()
        .printf(
            "flood done: %d submitted (%d accepted, %d rejected, %d recoveries) over %.1fs ="
                + " %.2f tx/s aggregate (target %.2f tx/s/chain × %d chains) · fees ~%s ·"
                + " remaining UTxO (sum) %s%n",
            totalSubmitted,
            agg.accepted.sum(),
            agg.rejected.sum(),
            agg.recoveries.sum(),
            elapsedS,
            achievedRate(totalSubmitted, endMs - startMs),
            req.rate(),
            summaries.size(),
            ada(agg.totalFee.sum()),
            ada(remainingTotal));
    return anyGaveUp ? 2 : 0;
  }

  /**
   * Round-robin partition of {@code utxos} across {@code min(chains, utxos.size())} worklists —
   * never more workers than there are UTxOs to hand out (an empty-worklist worker would have
   * nothing to do and immediately report exhaustion). Round-robin (rather than contiguous slicing)
   * keeps worklist sizes within 1 of each other regardless of {@code utxos.size() % chains}.
   */
  private static List<Deque<CoinSelector.Utxo>> partitionRoundRobin(
      List<CoinSelector.Utxo> utxos, int chains) {
    int n = Math.min(chains, utxos.size());
    List<Deque<CoinSelector.Utxo>> parts = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      parts.add(new ArrayDeque<>());
    }
    for (int i = 0; i < utxos.size(); i++) {
      parts.get(i % n).addLast(utxos.get(i));
    }
    return parts;
  }

  /**
   * One independent-mode worker's full run: pop a fresh, never-before-spent UTxO off {@code pool}
   * for every hop, build the single-input single-output self-send {@link
   * PaymentTxBuilder#buildFloodRollHop}/{@code buildFloodRollHopAuto} shape uses, and submit it
   * WITHOUT enqueuing anything derived from its own output — the whole point of independent mode is
   * that hop {@code i+1}'s input has no dependency on hop {@code i} having landed. Shares {@link
   * #runChain}'s duration loop / pacing / progress-print / bounded-recovery shape (see the class
   * javadoc); the "advance" step is what differs.
   *
   * <p>A UTxO too small to cover even its own fee floor ({@link
   * PaymentTxBuilder#MIN_CHAIN_LOVELACE} remainder) is dropped from the pool and skipped —
   * deterministically un-spendable, not a transient condition, so (unlike a node reject) it is
   * never retried and never counted as a submit.
   *
   * <p>On a node reject, the recovery re-query is scoped to THIS worker's own remaining pool: fresh
   * on-ledger UTxOs are fetched, the pool is filtered down to entries still present in that fresh
   * set (dropping any that turn out to be already spent), and the just-rejected UTxO is re-queued
   * at the front for one more attempt if it is still on-ledger (the reject may have been the same
   * transient mempool/forge visibility race {@link #runChain}'s recovery exists for). A worker
   * never adopts a UTxO it wasn't already holding, so — unlike the chained multi-chain path — a
   * recovery re-query can never hand two workers the same UTxO.
   */
  private static ChainSummary runIndependentChain(
      NodeSession session,
      byte[] addr,
      byte[] skey,
      OptionalLong feeOverride,
      ProtocolParams params,
      WalletCliMain.Clock clock,
      long startMs,
      long durationMs,
      long intervalMs,
      Deque<CoinSelector.Utxo> pool,
      PrintStream out,
      String tag,
      FloodAggregate agg) {
    long lastProgressMs = startMs;
    long submitted = 0;
    long accepted = 0;
    long rejected = 0;
    long recoveries = 0;
    long totalFee = 0;
    int consecutiveRecoveries = 0;
    String stopReason = null;
    boolean gaveUp = false;

    while (clock.nowMillis() - startMs < durationMs) {
      if (pool.isEmpty()) {
        stopReason = "UTxO exhausted after " + submitted + " txs";
        break;
      }
      long hopStartMs = clock.nowMillis();
      CoinSelector.Utxo spend = pool.pollFirst();

      Optional<PaymentTxBuilder.BuiltTx> maybeTx =
          buildIndependentHop(spend, addr, feeOverride, params, skey);
      if (maybeTx.isEmpty()) {
        out.printf(
            "flood: %sSKIP %s#%d (%s) — below the chain floor, dropped from the pool%n",
            tag, HEX.formatHex(spend.txId()), spend.index(), ada(spend.lovelace()));
        continue; // pool shrank by one either way — the top-of-loop check bounds this loop
      }
      PaymentTxBuilder.BuiltTx tx = maybeTx.get();
      NodeSession.SubmitResult result = session.submit(tx.fullTx());
      submitted++;
      if (agg != null) {
        agg.submitted.increment();
      }

      if (!result.accepted()) {
        rejected++;
        if (agg != null) {
          agg.rejected.increment();
        }
        consecutiveRecoveries++;
        if (consecutiveRecoveries > FLOOD_MAX_CONSECUTIVE_RECOVERIES) {
          stopReason =
              String.format(
                  "gave up after %d recoveries — reject persisted (last: txid %s reason %s)",
                  FLOOD_MAX_CONSECUTIVE_RECOVERIES,
                  HEX.formatHex(tx.txId()),
                  HEX.formatHex(result.reasonCbor()));
          gaveUp = true;
          break;
        }
        clock.sleep(FLOOD_RECOVER_SETTLE_MS);
        List<CoinSelector.Utxo> fresh = session.utxosAt(addr);
        Set<CoinSelector.Utxo> freshSet = new HashSet<>(fresh);
        pool.removeIf(u -> !freshSet.contains(u));
        if (freshSet.contains(spend)) {
          pool.addFirst(spend);
        }
        recoveries++;
        if (agg != null) {
          agg.recoveries.increment();
        }
        out.printf(
            "flood: %sRECOVER txid %s reason %s — refreshed independent pool, %d UTxO(s) remain,"
                + " attempt %d/%d%n",
            tag,
            HEX.formatHex(tx.txId()),
            HEX.formatHex(result.reasonCbor()),
            pool.size(),
            consecutiveRecoveries,
            FLOOD_MAX_CONSECUTIVE_RECOVERIES);
        if (pool.isEmpty()) {
          stopReason = "UTxO exhausted after " + submitted + " txs (recovery found none)";
          break;
        }
        continue;
      }

      accepted++;
      if (agg != null) {
        agg.accepted.increment();
      }
      consecutiveRecoveries = 0;
      totalFee += tx.fee();
      if (agg != null) {
        agg.totalFee.add(tx.fee());
      }
      // No chaining: deliberately do NOT enqueue this hop's own output — see the method javadoc.

      long now = clock.nowMillis();
      long sleepMs = intervalMs - (now - hopStartMs);
      if (sleepMs > 0) {
        clock.sleep(sleepMs);
      }

      now = clock.nowMillis();
      if (agg == null) {
        if (now - lastProgressMs >= FLOOD_PROGRESS_INTERVAL_MS) {
          out.printf(
              "flood: t=%.1fs submitted=%d accepted=%d rejected=%d rate=%.2f tx/s%n",
              (now - startMs) / 1000.0,
              submitted,
              accepted,
              rejected,
              achievedRate(submitted, now - startMs));
          lastProgressMs = now;
        }
      } else {
        maybePrintAggregateProgress(agg, out, clock, startMs);
      }
    }

    // No single UTxO represents "where this worker ended up" (there was never one working UTxO to
    // begin with) — report the sum still sitting in the unconsumed pool instead, via a synthetic
    // Utxo whose only meaningful field (for the final-summary printers) is lovelace.
    long remainingLovelace = pool.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
    CoinSelector.Utxo remainingSynthetic =
        new CoinSelector.Utxo(new byte[32], 0, remainingLovelace, addr);
    return new ChainSummary(
        submitted,
        accepted,
        rejected,
        recoveries,
        totalFee,
        stopReason,
        gaveUp,
        remainingSynthetic);
  }

  /**
   * Dispatch to the manual- or auto-fee roll-forward hop builder — independent mode always uses
   * this shape (see the class javadoc), regardless of {@code --roll-forward} (mutually exclusive
   * with {@code --independent}, validated in {@code WalletCliMain.flood}).
   */
  private static Optional<PaymentTxBuilder.BuiltTx> buildIndependentHop(
      CoinSelector.Utxo spend,
      byte[] addr,
      OptionalLong feeOverride,
      ProtocolParams params,
      byte[] skey) {
    return feeOverride.isPresent()
        ? PaymentTxBuilder.buildFloodRollHop(spend, addr, feeOverride.getAsLong(), skey)
        : PaymentTxBuilder.buildFloodRollHopAuto(
            spend, addr, params.minFeeA(), params.minFeeB(), skey);
  }

  // --- the shared per-hop loop ---

  /**
   * One flood chain's full run: build+submit hops until the duration elapses, funds exhaust, or
   * (bounded) the chain gives up on a persistently rejecting node. Shared by the single-chain path
   * ({@code agg == null}, {@code tag == ""} — prints exactly as the pre-P2 implementation did) and
   * each concurrent {@code --chains} worker ({@code agg != null}, {@code tag} identifies the chain
   * in RECOVER lines; progress goes through the aggregate instead of a per-chain line).
   */
  private static ChainSummary runChain(
      NodeSession session,
      byte[] addr,
      byte[] skey,
      boolean rollForward,
      long amount,
      OptionalLong feeOverride,
      ProtocolParams params,
      WalletCliMain.Clock clock,
      long startMs,
      long durationMs,
      long intervalMs,
      CoinSelector.Utxo seed,
      PrintStream out,
      String tag,
      FloodAggregate agg) {
    CoinSelector.Utxo working = seed;
    long lastProgressMs = startMs;
    long submitted = 0;
    long accepted = 0;
    long rejected = 0;
    long recoveries = 0;
    long totalFee = 0;
    // Consecutive rejects since the last accepted submit — reset to 0 by any accept, bounded by
    // FLOOD_MAX_CONSECUTIVE_RECOVERIES (see its javadoc).
    int consecutiveRecoveries = 0;
    String stopReason = null;
    // Distinguishes "gave up on a persistently rejecting node" (exit 2) from every other stop
    // (duration elapsed, funds exhausted — both expected end states, not failures).
    boolean gaveUp = false;

    while (clock.nowMillis() - startMs < durationMs) {
      long hopStartMs = clock.nowMillis();

      Optional<PaymentTxBuilder.BuiltTx> maybeTx =
          buildFloodHop(rollForward, working, addr, amount, feeOverride, params, skey);
      if (maybeTx.isEmpty()) {
        stopReason = "UTxO exhausted after " + submitted + " txs";
        break;
      }
      PaymentTxBuilder.BuiltTx tx = maybeTx.get();
      NodeSession.SubmitResult result = session.submit(tx.fullTx());
      submitted++;
      if (agg != null) {
        agg.submitted.increment();
      }

      if (!result.accepted()) {
        rejected++;
        if (agg != null) {
          agg.rejected.increment();
        }
        consecutiveRecoveries++;
        if (consecutiveRecoveries > FLOOD_MAX_CONSECUTIVE_RECOVERIES) {
          stopReason =
              String.format(
                  "gave up after %d recoveries — reject persisted (last: txid %s reason %s)",
                  FLOOD_MAX_CONSECUTIVE_RECOVERIES,
                  HEX.formatHex(tx.txId()),
                  HEX.formatHex(result.reasonCbor()));
          gaveUp = true;
          break;
        }
        // A transient mempool/forge race (e.g. the just-submitted output isn't momentarily
        // visible) is recoverable: abandon the in-flight forward chain and re-anchor on the
        // address's current CONFIRMED on-ledger UTxO instead of stopping. See the class javadoc
        // for the multi-chain caveat (a re-query sees the WHOLE address, not just this chain).
        clock.sleep(FLOOD_RECOVER_SETTLE_MS);
        List<CoinSelector.Utxo> freshUtxos = session.utxosAt(addr);
        Optional<CoinSelector.Utxo> fresh =
            freshUtxos.stream().max(Comparator.comparingLong(CoinSelector.Utxo::lovelace));
        if (fresh.isEmpty()) {
          stopReason = "UTxO exhausted after " + submitted + " txs (recovery found none)";
          break;
        }
        recoveries++;
        if (agg != null) {
          agg.recoveries.increment();
        }
        working = fresh.get();
        out.printf(
            "flood: %sRECOVER txid %s reason %s — re-anchored to %s#%d (%s), attempt %d/%d%n",
            tag,
            HEX.formatHex(tx.txId()),
            HEX.formatHex(result.reasonCbor()),
            HEX.formatHex(working.txId()),
            working.index(),
            ada(working.lovelace()),
            consecutiveRecoveries,
            FLOOD_MAX_CONSECUTIVE_RECOVERIES);
        continue; // retry now (still bounded by the duration check at the top of the loop)
      }

      accepted++;
      if (agg != null) {
        agg.accepted.increment();
      }
      consecutiveRecoveries = 0; // an accepted submit is progress — reset the bound
      totalFee += tx.fee();
      if (agg != null) {
        agg.totalFee.add(tx.fee());
      }
      // Forward-chain: the next hop spends THIS tx's own remainder output — no re-query. Index
      // differs by mode: roll-forward's sole output lives at 0, the siphoning shape's remainder
      // at 1 (see buildFloodHop below).
      int rollingOutputIx = rollForward ? 0 : 1;
      working =
          new CoinSelector.Utxo(
              tx.txId(), rollingOutputIx, tx.outputs().get(rollingOutputIx).lovelace(), addr);

      // Pace: sleep out the rest of this hop's 1/rate window. If building+submitting already took
      // longer than the window, sleepMs is <= 0 — run flat out and let the achieved rate show the
      // shortfall, rather than trying to bank/burst to catch up later.
      long now = clock.nowMillis();
      long sleepMs = intervalMs - (now - hopStartMs);
      if (sleepMs > 0) {
        clock.sleep(sleepMs);
      }

      now = clock.nowMillis();
      if (agg == null) {
        if (now - lastProgressMs >= FLOOD_PROGRESS_INTERVAL_MS) {
          out.printf(
              "flood: t=%.1fs submitted=%d accepted=%d rejected=%d rate=%.2f tx/s%n",
              (now - startMs) / 1000.0,
              submitted,
              accepted,
              rejected,
              achievedRate(submitted, now - startMs));
          lastProgressMs = now;
        }
      } else {
        maybePrintAggregateProgress(agg, out, clock, startMs);
      }
    }

    return new ChainSummary(
        submitted, accepted, rejected, recoveries, totalFee, stopReason, gaveUp, working);
  }

  /** CAS-gated so exactly one of N concurrent chain threads prints the combined progress line. */
  private static void maybePrintAggregateProgress(
      FloodAggregate agg, PrintStream out, WalletCliMain.Clock clock, long startMs) {
    long now = clock.nowMillis();
    long last = agg.lastProgressMs.get();
    if (now - last >= FLOOD_PROGRESS_INTERVAL_MS && agg.lastProgressMs.compareAndSet(last, now)) {
      long sub = agg.submitted.sum();
      out.printf(
          "flood: t=%.1fs submitted=%d accepted=%d rejected=%d rate=%.2f tx/s (aggregate, %d"
              + " chains)%n",
          (now - startMs) / 1000.0,
          sub,
          agg.accepted.sum(),
          agg.rejected.sum(),
          achievedRate(sub, now - startMs),
          agg.chainCount);
    }
  }

  /**
   * Dispatch to the manual- or auto-fee flood hop builder, in either fuel mode: the default
   * siphoning [amount, remainder] shape ({@link PaymentTxBuilder#buildFloodHop}/{@code
   * buildFloodHopAuto}) or, when {@code --roll-forward} is set, the P1 non-siphoning single-output
   * shape ({@link PaymentTxBuilder#buildFloodRollHop}/{@code buildFloodRollHopAuto} — {@code
   * amount} is ignored in this mode).
   */
  private static Optional<PaymentTxBuilder.BuiltTx> buildFloodHop(
      boolean rollForward,
      CoinSelector.Utxo working,
      byte[] addr,
      long amount,
      OptionalLong feeOverride,
      ProtocolParams params,
      byte[] skey) {
    if (rollForward) {
      return feeOverride.isPresent()
          ? PaymentTxBuilder.buildFloodRollHop(working, addr, feeOverride.getAsLong(), skey)
          : PaymentTxBuilder.buildFloodRollHopAuto(
              working, addr, params.minFeeA(), params.minFeeB(), skey);
    }
    return feeOverride.isPresent()
        ? PaymentTxBuilder.buildFloodHop(working, addr, amount, feeOverride.getAsLong(), skey)
        : PaymentTxBuilder.buildFloodHopAuto(
            working, addr, amount, params.minFeeA(), params.minFeeB(), skey);
  }

  private static double achievedRate(long submitted, long elapsedMs) {
    return elapsedMs > 0 ? submitted * 1000.0 / elapsedMs : 0.0;
  }

  /** Same formatting as {@link WalletCliMain#ada} — delegated to avoid duplicating the format. */
  private static String ada(long lovelace) {
    return WalletCliMain.ada(lovelace);
  }
}
