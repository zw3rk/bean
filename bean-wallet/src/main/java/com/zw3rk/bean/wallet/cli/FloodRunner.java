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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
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
 * <p>Two paths share one per-hop loop ({@link #runChain}):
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
      int chains) {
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

  /** Entry point from {@link WalletCliMain#flood}: dispatch to the single- or multi-chain path. */
  static int run(Request req) throws Exception {
    // Checked ONCE up front, like buildBraid — buildFloodHop*/buildFloodRollHop* skip this per hop.
    PaymentTxBuilder.requireKeyOwnsAddress(req.skey(), req.addr(), "--addr");
    long intervalMs = Math.max(0, Math.round(1000.0 / req.rate()));
    long durationMs = req.durationSeconds() * 1000;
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
