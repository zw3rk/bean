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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Budgeted forge-body benchmark ({@code make forge-bench}). Not part of any unit gate: it is
 * excluded from {@code test} and runs only through the {@code forgeBench} Gradle task.
 *
 * <p>Fixture at production scale and shape: a 10,000-tx mempool, one tx in ten chained (spends
 * output 0 of the previous mempool tx), a few spending a reference-script output through a
 * reference input, the rest plain two-output spends. The parent UTxO base is the real LSM engine
 * ({@link LsmUtxoStore} behind {@link LedgerHandle}, the same lookup path as the live view) on a
 * temp dir. It holds only the ~10k fixture entries where the live one holds hundreds of millions,
 * so per-lookup cost here UNDERestimates the live ~7 us.
 *
 * <p>The code under test is {@link ProducerWiring#productionForgeBody}, the production closure
 * ({@code body_build_ms} at the slot), with {@link ForgePhaseTimers} on, W42 armed and the Leios
 * service wired so the reserved-tx filter and the EB overflow share run. Two scenarios:
 *
 * <ol>
 *   <li>{@code fresh}: pre-build disabled, the slot-time build from scratch.
 *   <li>{@code hit}: {@code prebuildNow(slot)} first (untimed, reported as {@code prebuild
 *       compute}), then the timed slot-time supplier call, which must report {@code hit}.
 * </ol>
 *
 * <p>Budget: a scenario is over budget when its p50 exceeds {@code factor x baseline} OR its
 * absolute cap; that is ADVISORY (reported) unless {@code BEAN_FORGE_BENCH_STRICT_MS=1}. The run
 * always fails on a work-bound violation, a missing counter or a non-hit pre-build. Baseline:
 * {@code forge-bench-baseline.properties} (test resources). Knobs, read from the environment or the
 * same-named system property: {@code BEAN_FORGE_BENCH=1} (required), {@code _TXS}, {@code _N},
 * {@code _WARMUP}, {@code _FACTOR} (1.5), {@code _FRESH_CAP_MS} (150), {@code _HIT_CAP_MS} (50),
 * {@code _SLACK_MS} (2: the limit is never below baseline + this), {@code _BASELINE} (properties
 * file to use instead of the resource), {@code _UPDATE_BASELINE=1} (write the measured p50s instead
 * of checking), {@code _REPORT} (report path).
 */
@Tag("forge-bench")
final class ForgeBodyBench {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;
  private static final ProtocolParams PPARAMS = new ProtocolParams(44, 155_381);
  private static final long SLOT = 865_863L;
  private static final int REF_SCRIPT_OUTPUTS = 4;
  private static final long EB_REF_SCRIPT_CAP = 8L << 20;
  private static final String RESOURCE = "forge-bench-baseline.properties";

  private static String conf(String suffix) {
    String name = "BEAN_FORGE_BENCH" + suffix;
    String v = System.getenv(name);
    return v != null ? v : System.getProperty(name);
  }

  private static double conf(String suffix, double d) {
    String v = conf(suffix);
    return v == null || v.isBlank() ? d : Double.parseDouble(v.trim());
  }

  /** One fixture tx: its bytes and its id (a later tx chains on the id). */
  private record Fixture(byte[] raw, byte[] txId) {}

  @Test
  void bench() throws Exception {
    assumeTrue("1".equals(conf("")), "set BEAN_FORGE_BENCH=1 (make forge-bench)");
    final int txs = (int) conf("_TXS", 10_000);
    final int n = (int) conf("_N", 40);
    final int warm = (int) conf("_WARMUP", 15);
    final double factor = conf("_FACTOR", 1.5);
    final double freshCap = conf("_FRESH_CAP_MS", 150);
    final double hitCap = conf("_HIT_CAP_MS", 50);
    final StringBuilder report = new StringBuilder();

    Path dir = Files.createTempDirectory("bean-forge-bench");
    List<String> phaseLines = Collections.synchronizedList(new ArrayList<>());
    ForgePhaseTimers.configureForTest(true, null, null);
    ForgePhaseTimers.tapLinesForTest(phaseLines::add);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      byte[] vkey = Ed25519.derivePublicKey(SEED);
      byte[] addr = enterprise(Blake2b.hash224(vkey));
      for (int i = 0; i < txs; i++) {
        store.put(inputTxId(i), 0, txOut(addr, INPUT_COIN), 5);
      }
      for (int r = 0; r < REF_SCRIPT_OUTPUTS; r++) {
        store.put(refTxId(r), 0, refScriptOut(addr, r), 5);
      }
      store.flush(5);
      Map<Transaction.Input, UtxoEntry> base = viewOf(LedgerHandle.base(store));

      Fixture[] fx = new Fixture[txs];
      long bytes = 0;
      int chained = 0;
      int withRef = 0;
      for (int i = 0; i < txs; i++) {
        boolean chain = i % 10 == 9;
        int ref = !chain && i % 200 == 5 ? (i / 200) % REF_SCRIPT_OUTPUTS : -1;
        fx[i] =
            chain
                ? spendTx(fx[i - 1].txId(), INPUT_COIN - FEE - 2_000_000, -1, vkey, addr)
                : spendTx(inputTxId(i), INPUT_COIN, ref, vkey, addr);
        chained += chain ? 1 : 0;
        withRef += ref >= 0 ? 1 : 0;
        bytes += fx[i].raw().length;
      }
      Mempool mempool = new Mempool(base, PPARAMS, -1, 1L << 28);
      for (Fixture f : fx) {
        if (!(mempool.admit(f.raw()) instanceof Mempool.Accepted)) {
          throw new IllegalStateException("fixture tx refused");
        }
      }
      line(
          report,
          "fixture: %d txs held (%d chained, %d with a reference script), avg %d B/tx;"
              + " UTxO base = LsmUtxoStore (%d entries)",
          mempool.size(),
          chained,
          withRef,
          bytes / txs,
          txs + REF_SCRIPT_OUTPUTS);

      byte[] pool = new byte[28];
      for (int i = 0; i < 28; i++) {
        pool[i] = (byte) (1 + i);
      }
      LeiosParams params = new LeiosParams(1, 4, 40, 90_000, 312_000, 12_000_000, 1, 1, 3, 4);
      LeiosProducerService leios =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
                  LeiosTestStake.operators(List.of(pool)),
                  List.of(pool),
                  params,
                  mempool,
                  new LeiosProducerStore())
              .orElseThrow();
      // Arm W42 only after the committee is built (it derives under the prototype in force); the
      // forge generation, body format and EB caps all read LeiosPrototype.active() per call.
      LeiosPrototype.arm(LeiosPrototype.W42);
      leios.enableDemoWire();
      leios.setDemoWireGeneration(WireGeneration.W42);

      BlockPacker.Limits limits = new BlockPacker.Limits(90_112, 62_000_000L, 20_000_000_000L);
      int major = Era.DIJKSTRA.protocolMajorLow();
      AtomicReference<List<Mempool.Tx>> captured = new AtomicReference<>(List.of());
      ProducerWiring.ForgeBody fresh = body(mempool, limits, major, leios, captured, 0L, null);
      // BEAN_FORGE_BENCH_TX_FACTS=1 turns per-transaction forge facts on (plan item 1): the first
      // iteration measures every tx, later ones reuse the facts, so the report splits cold from
      // warm and shows the lookup counts. Off (set explicitly, the production default is on), the
      // run is the old-path bench exactly.
      final boolean factsOn = "1".equals(conf("_TX_FACTS"));
      System.setProperty(
          com.zw3rk.bean.node.forge.ForgeTxFacts.PROPERTY, Boolean.toString(factsOn));
      // BEAN_FORGE_BENCH_PREBUILD_EB=1 also pre-builds the EB with the hit body (plan item 2).
      final boolean ebOn = "1".equals(conf("_PREBUILD_EB"));
      final AtomicReference<LeiosProducerService.PreparedEb> delivered = new AtomicReference<>();
      final ForgeBodyPrebuild.EbPrebuilder ebPrebuilder =
          !ebOn
              ? null
              : new ForgeBodyPrebuild.EbPrebuilder() {
                @Override
                public Object prepare(long slot, List<Mempool.Tx> overflow) {
                  return leios.prepareEbAhead(slot, overflow).orElse(null);
                }

                @Override
                public void deliver(Object prepared) {
                  delivered.set((LeiosProducerService.PreparedEb) prepared);
                }
              };
      ProducerWiring.ForgeBody hit =
          body(mempool, limits, major, leios, captured, 400L, ebPrebuilder);

      // Deterministic work bounds (the hard regression signal; the ms budget is a coarse backstop).
      // RB walk: each walked tx resolves its spent inputs plus its reference inputs, once each
      // (a chained tx's single input is a mempool output, still one parent miss). EB walk: only the
      // txs that did not resolve from the parent-only memo, i.e. the chained ones, one input each.
      final long rbLookupBound = (long) txs + withRef;
      final long ebLookupBound = chained;
      List<String> workFails = new ArrayList<>();
      List<Double> freshMs = new ArrayList<>();
      List<Double> hitMs = new ArrayList<>();
      List<Double> prebuildMs = new ArrayList<>();
      List<Double> ebReserveMs = new ArrayList<>();
      List<Double> ebPreparedReserveMs = new ArrayList<>();
      List<Map<String, Double>> freshPhases = new ArrayList<>();
      List<Map<String, Double>> hitPhases = new ArrayList<>();
      int rbTxs = 0;
      int ebTxs = 0;
      Map<String, Double> coldSplit = null;
      double coldMs = Double.NaN;
      for (int it = 0; it < warm + n; it++) {
        long slot = SLOT + it;

        phaseLines.clear();
        long a0 = System.nanoTime();
        List<RawTx> body = fresh.supplier().apply(slot);
        long a1 = System.nanoTime();
        Map<String, Double> freshSplit = lastPhases(phaseLines);
        if (it == 0) {
          coldSplit = freshSplit; // with facts on: every tx measured for the first time
          coldMs = (a1 - a0) / 1e6;
        }
        if (it >= warm) {
          checkWork(workFails, it, freshSplit, rbLookupBound, ebLookupBound);
        }
        List<Mempool.Tx> overflow = captured.get();

        // The EB reservation the announce path runs on the same overflow (informational).
        long e0 = System.nanoTime();
        Optional<ForgeLoop.LeiosAnnouncement> ann =
            leios.reserveOverflowAnnouncement(slot, overflow);
        long e1 = System.nanoTime();
        byte[] freshAnnouncement = ann.map(ForgeLoop.LeiosAnnouncement::encoded).orElse(null);
        if (ann.isPresent()) {
          abortReservation(ann.get());
        }

        long p0 = System.nanoTime();
        hit.prebuild().prebuildNow(slot);
        long p1 = System.nanoTime();
        phaseLines.clear(); // the hit replays the pre-build's deferred phase line; read that one
        long h0 = System.nanoTime();
        List<RawTx> hitBody = hit.supplier().apply(slot);
        long h1 = System.nanoTime();
        Map<String, Double> hitSplit = lastPhases(phaseLines);
        if (!"hit".equals(hit.prebuild().lastStatus())) {
          throw new AssertionError("pre-build was not a hit: " + hit.prebuild().lastStatus());
        }
        if (hitBody.size() != body.size()) {
          throw new AssertionError(
              "hit body differs from fresh: " + hitBody.size() + " vs " + body.size());
        }
        double preparedReserve = Double.NaN;
        if (ebOn) {
          LeiosProducerService.PreparedEb prepared = delivered.getAndSet(null);
          if (prepared == null) {
            throw new AssertionError("pre-build hit delivered no prepared EB");
          }
          long q0 = System.nanoTime();
          Optional<ForgeLoop.LeiosAnnouncement> preparedAnn =
              leios.reserveOverflowAnnouncement(slot, captured.get(), prepared);
          long q1 = System.nanoTime();
          if (preparedAnn.isEmpty()
              || freshAnnouncement == null
              || !java.util.Arrays.equals(freshAnnouncement, preparedAnn.get().encoded())) {
            throw new AssertionError("prepared EB announcement differs from the fresh build");
          }
          abortReservation(preparedAnn.get());
          preparedReserve = (q1 - q0) / 1e6;
        }
        if (it == warm) {
          rbTxs = body.size();
          ebTxs = overflow.size();
        }
        if (it >= warm) {
          freshMs.add((a1 - a0) / 1e6);
          hitMs.add((h1 - h0) / 1e6);
          prebuildMs.add((p1 - p0) / 1e6);
          ebReserveMs.add((e1 - e0) / 1e6);
          if (ebOn) {
            ebPreparedReserveMs.add(preparedReserve);
          }
          freshPhases.add(freshSplit);
          hitPhases.add(hitSplit);
        }
      }
      line(
          report,
          "body: %d txs in the RB, %d in the EB overflow; %d warmup + %d measured iterations",
          rbTxs,
          ebTxs,
          warm,
          n);
      line(report, "");
      line(report, "%-34s %9s %9s %9s %5s", "scenario (ms)", "p50", "p90", "max", "n");
      row(report, "fresh body (prebuild off)", freshMs);
      row(report, "prebuild hit, slot path", hitMs);
      row(report, "prebuild compute (off-slot)", prebuildMs);
      row(report, "EB reserve (info, not budgeted)", ebReserveMs);
      if (ebOn) {
        row(report, "EB reserve, prepared hit (info)", ebPreparedReserveMs);
      }
      if (factsOn && coldSplit != null) {
        line(
            report,
            "txFacts=on: first (cold) fresh build %.1f ms, RB lookups %.0f, EB lookups %.0f;"
                + " steady state (warm) p50 %.1f ms, RB lookups %.0f, EB lookups %.0f",
            coldMs,
            coldSplit.getOrDefault("rbLookups", Double.NaN),
            coldSplit.getOrDefault("ebLookups", Double.NaN),
            p50(freshMs),
            p50(freshPhases.stream().map(m -> m.getOrDefault("rbLookups", 0.0)).toList()),
            p50(freshPhases.stream().map(m -> m.getOrDefault("ebLookups", 0.0)).toList()));
      } else {
        line(report, "txFacts=off (BEAN_FORGE_BENCH_TX_FACTS=1 turns the per-tx facts on)");
      }
      line(report, "");
      line(report, "median forge-phases split, fresh body (ms):");
      splitRows(report, freshPhases);
      line(
          report,
          "forge-phases split of the pre-built body (computed off-slot, replayed on the hit)"
              + " (ms):");
      splitRows(report, hitPhases);
      line(report, "");

      double freshP50 = p50(freshMs);
      double hitP50 = p50(hitMs);
      // The hard signal: deterministic work bounds (and, above, the hit assertion). Always fails.
      List<String> fails = new ArrayList<>(workFails.stream().limit(5).toList());
      line(
          report,
          "work bounds: RB lookups <= %d, EB lookups <= %d (%s)",
          rbLookupBound,
          ebLookupBound,
          workFails.isEmpty() ? "ok on every measured iteration" : "EXCEEDED");
      if ("1".equals(conf("_UPDATE_BASELINE"))) {
        writeBaseline(freshP50, hitP50);
        line(report, "baseline UPDATED (fresh %.2f ms, hit %.2f ms)", freshP50, hitP50);
        line(report, fails.isEmpty() ? "RESULT: PASS" : "RESULT: FAIL");
        publish(report);
        if (!fails.isEmpty()) {
          throw new AssertionError("forge work bound exceeded: " + fails);
        }
        return;
      }
      // The milliseconds are advisory (host noise) unless BEAN_FORGE_BENCH_STRICT_MS=1.
      boolean strict = "1".equals(conf("_STRICT_MS"));
      Properties baseline = loadBaseline();
      String host = host();
      line(report, "host key: %s; ms budget %s", host, strict ? "ENFORCED" : "advisory");
      List<String> msOver = new ArrayList<>();
      String freshBase = baselineFor(baseline, "fresh", host, report);
      String hitBase = baselineFor(baseline, "hit", host, report);
      check(report, msOver, "fresh", freshP50, freshBase, factor, freshCap);
      check(report, msOver, "hit", hitP50, hitBase, factor, hitCap);
      if (!msOver.isEmpty()) {
        line(report, "ms budget: over (%s): %s", strict ? "ENFORCED" : "advisory", msOver);
        if (strict) {
          fails.addAll(msOver);
        }
      } else {
        line(report, "ms budget: within");
      }
      line(report, fails.isEmpty() ? "RESULT: PASS" : "RESULT: FAIL");
      publish(report);
      if (!fails.isEmpty()) {
        throw new AssertionError("forge bench failed: " + fails);
      }
    } finally {
      System.clearProperty(com.zw3rk.bean.node.forge.ForgeTxFacts.PROPERTY);
      ForgePhaseTimers.resetForTest();
      LeiosPrototype.resetForTesting();
    }
  }

  /**
   * The EB build of a CERTIFYING RB at the live producer's scale ({@code
   * BEAN_FORGE_BENCH_CERTIFYING=1}; {@code _TXS} defaults to 20,000 here): the same fixture shape
   * as {@link #bench}, the certified closure is the first {@code K} held transactions (decoded
   * afresh, as the announce path decodes the held closure), for each {@code K} in {@code _CLOSURES}
   * (default 700,2000,2600, the darwin-2 range on 2026-11-03). Times {@code
   * certifyingEb().overflowOnto} (what {@code reserveCertifyingAnnouncement} runs before it
   * reserves) and {@link com.zw3rk.bean.node.forge.OptimisticSet#rebaseOnto} alone, next to a
   * fresh plain body on the same mempool, and prints the median phase split. Informational: no
   * budget, nothing is asserted beyond the build returning candidates.
   */
  @Test
  void certifyingEb() throws Exception {
    assumeTrue("1".equals(conf("")), "set BEAN_FORGE_BENCH=1 (make forge-bench)");
    assumeTrue("1".equals(conf("_CERTIFYING")), "set BEAN_FORGE_BENCH_CERTIFYING=1");
    final int txs = (int) conf("_TXS", 20_000);
    final int n = (int) conf("_N", 15);
    final int warm = (int) conf("_WARMUP", 5);
    String closuresConf = conf("_CLOSURES");
    final int[] closures =
        Arrays.stream(
                (closuresConf == null || closuresConf.isBlank() ? "700,2000,2600" : closuresConf)
                    .split(","))
            .mapToInt(c -> Integer.parseInt(c.trim()))
            .toArray();
    final StringBuilder report = new StringBuilder();
    // BEAN_FORGE_BENCH_TX_FACTS=1: per-transaction forge facts on (plan item 1), as in bench().
    final boolean factsOn = "1".equals(conf("_TX_FACTS"));
    System.setProperty(
        com.zw3rk.bean.node.forge.ForgeTxFacts.PROPERTY, Boolean.toString(factsOn));
    // The bench times the whole build; the certifying EB budget must never cut it short.
    System.setProperty(com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget.PROPERTY, "0");
    Path dir = Files.createTempDirectory("bean-forge-bench-certifying");
    List<String> phaseLines = Collections.synchronizedList(new ArrayList<>());
    ForgePhaseTimers.configureForTest(true, null, null);
    ForgePhaseTimers.tapLinesForTest(phaseLines::add);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      byte[] vkey = Ed25519.derivePublicKey(SEED);
      byte[] addr = enterprise(Blake2b.hash224(vkey));
      for (int i = 0; i < txs; i++) {
        store.put(inputTxId(i), 0, txOut(addr, INPUT_COIN), 5);
      }
      for (int r = 0; r < REF_SCRIPT_OUTPUTS; r++) {
        store.put(refTxId(r), 0, refScriptOut(addr, r), 5);
      }
      store.flush(5);
      Map<Transaction.Input, UtxoEntry> base = viewOf(LedgerHandle.base(store));
      Fixture[] fx = new Fixture[txs];
      for (int i = 0; i < txs; i++) {
        boolean chain = i % 10 == 9;
        int ref = !chain && i % 200 == 5 ? (i / 200) % REF_SCRIPT_OUTPUTS : -1;
        fx[i] =
            chain
                ? spendTx(fx[i - 1].txId(), INPUT_COIN - FEE - 2_000_000, -1, vkey, addr)
                : spendTx(inputTxId(i), INPUT_COIN, ref, vkey, addr);
      }
      Mempool mempool = new Mempool(base, PPARAMS, -1, 1L << 28);
      for (Fixture f : fx) {
        if (!(mempool.admit(f.raw()) instanceof Mempool.Accepted)) {
          throw new IllegalStateException("fixture tx refused at " + mempool.size());
        }
      }
      byte[] pool = new byte[28];
      for (int i = 0; i < 28; i++) {
        pool[i] = (byte) (1 + i);
      }
      LeiosParams params = new LeiosParams(1, 4, 40, 90_000, 312_000, 12_000_000, 1, 1, 3, 4);
      LeiosProducerService leios =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
                  LeiosTestStake.operators(List.of(pool)),
                  List.of(pool),
                  params,
                  mempool,
                  new LeiosProducerStore())
              .orElseThrow();
      LeiosPrototype.arm(LeiosPrototype.W42);
      leios.enableDemoWire();
      leios.setDemoWireGeneration(WireGeneration.W42);
      BlockPacker.Limits limits = new BlockPacker.Limits(90_112, 62_000_000L, 20_000_000_000L);
      int major = Era.DIJKSTRA.protocolMajorLow();
      AtomicReference<List<Mempool.Tx>> captured = new AtomicReference<>(List.of());
      ProducerWiring.ForgeBody body = body(mempool, limits, major, leios, captured, 0L, null);
      List<Mempool.Tx> held = mempool.forgeSnapshot();
      line(
          report,
          "certifying EB bench: %d txs held; %d warmup + %d measured; txFacts=%s",
          held.size(),
          warm,
          n,
          factsOn ? "on" : "off");
      line(report, "%-40s %9s %9s %9s %5s", "scenario (ms)", "p50", "p90", "max", "n");
      long slot = SLOT;
      List<Double> plainMs = new ArrayList<>();
      List<Map<String, Double>> plainSplit = new ArrayList<>();
      for (int it = 0; it < warm + n; it++) {
        phaseLines.clear();
        long a0 = System.nanoTime();
        body.supplier().apply(slot++);
        long a1 = System.nanoTime();
        if (it >= warm) {
          plainMs.add((a1 - a0) / 1e6);
          plainSplit.add(lastPhases(phaseLines));
        }
      }
      row(report, "fresh plain body (prebuild miss)", plainMs);
      line(report, "  median split:");
      splitRows(report, plainSplit);
      for (int k : closures) {
        List<Mempool.Tx> closure = new ArrayList<>(k);
        for (int i = 0; i < k && i < txs; i++) {
          closure.add(Mempool.Tx.decode(fx[i].raw()));
        }
        List<Double> buildMs = new ArrayList<>();
        List<Double> rebaseMs = new ArrayList<>();
        List<Map<String, Double>> split = new ArrayList<>();
        int candidates = 0;
        for (int it = 0; it < warm + n; it++) {
          phaseLines.clear();
          long a0 = System.nanoTime();
          List<Mempool.Tx> overflow = body.certifyingEb().overflowOnto(slot++, closure);
          long a1 = System.nanoTime();
          com.zw3rk.bean.node.forge.OptimisticSet.rebaseOnto(held, closure);
          long a2 = System.nanoTime();
          if (overflow.isEmpty()) {
            throw new AssertionError("certifying EB build returned no candidates (K=" + k + ")");
          }
          candidates = overflow.size();
          if (it >= warm) {
            buildMs.add((a1 - a0) / 1e6);
            rebaseMs.add((a2 - a1) / 1e6);
            split.add(lastPhases(phaseLines));
          }
        }
        // The certifying pre-build variant: decode + build off the slot (untimed here, reported as
        // the off-slot cost), then the slot path: take, the closure byte comparison the announce
        // path makes before it reuses the decode, and the replay of the deferred lines.
        final List<byte[]> heldBytes = new ArrayList<>(k);
        for (int i = 0; i < k && i < txs; i++) {
          heldBytes.add(fx[i].raw());
        }
        final byte[] parent = filled(32, 0x5A);
        final LeiosPrototype gen = LeiosPrototype.active();
        CertifyingPrebuild variant =
            new CertifyingPrebuild(
                body.certifyingEb(),
                new CertifyingPrebuild.Source() {
                  @Override
                  public CertifyingPrebuild.Candidate candidate(long s) {
                    return new CertifyingPrebuild.Candidate(parent, null);
                  }

                  @Override
                  public LeiosProducerService.PreparedClosure decode(byte[] parentHash) {
                    List<Mempool.Tx> decoded = new ArrayList<>(heldBytes.size());
                    for (byte[] e : heldBytes) {
                      decoded.add(Mempool.Tx.decode(e));
                    }
                    return new LeiosProducerService.PreparedClosure(
                        parentHash.clone(), List.copyOf(heldBytes), major, gen, decoded);
                  }
                },
                400L,
                Runnable::run);
        List<Double> offSlotMs = new ArrayList<>();
        List<Double> slotPathMs = new ArrayList<>();
        for (int it = 0; it < warm + n; it++) {
          long s0 = slot++;
          Object reservationsBefore = leios.reservationViewToken();
          long p0 = System.nanoTime();
          variant.arm(s0);
          long p1 = System.nanoTime();
          if (leios.reservationViewToken() != reservationsBefore) {
            throw new AssertionError("the certifying pre-build reserved something");
          }
          CertifyingPrebuild.Take take = variant.take(s0, parent);
          if (take.hit() == null) {
            throw new AssertionError("certifying pre-build was not a hit: " + take.status());
          }
          if (!LeiosProducerService.preparedMatches(
              take.hit().closure(), parent, heldBytes, major, gen)) {
            throw new AssertionError("the pre-decoded closure does not match");
          }
          body.certifyingEb().replay(take.hit().built());
          long p2 = System.nanoTime();
          if (it >= warm) {
            offSlotMs.add((p1 - p0) / 1e6);
            slotPathMs.add((p2 - p1) / 1e6);
          }
        }
        row(report, "certifying EB build, closure=" + k, buildMs);
        row(report, "  certifying pre-build, slot path", slotPathMs);
        row(report, "  certifying pre-build (off-slot)", offSlotMs);
        row(report, "  OptimisticSet.rebaseOnto alone", rebaseMs);
        line(report, "  EB candidates after the caps: %d; median split:", candidates);
        splitRows(report, split);
      }
      publish(report);
    } finally {
      System.clearProperty(com.zw3rk.bean.node.forge.ForgeTxFacts.PROPERTY);
      System.clearProperty(com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget.PROPERTY);
      ForgePhaseTimers.resetForTest();
      LeiosPrototype.resetForTesting();
    }
  }

  /** The production body closure, as {@code ProducerWiring} wires it for a Leios producer. */
  private static ProducerWiring.ForgeBody body(
      Mempool mempool,
      BlockPacker.Limits limits,
      int major,
      LeiosProducerService leios,
      AtomicReference<List<Mempool.Tx>> captured,
      long prebuildMs,
      ForgeBodyPrebuild.EbPrebuilder ebPrebuilder) {
    return ProducerWiring.productionForgeBody(
        mempool,
        new AtomicBoolean(),
        () -> limits,
        () -> major,
        null,
        leios::isTransactionReserved,
        captured,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        // Finite EB reference-script cap, as the key-48 parameter gives a live producer: the EB
        // walk
        // runs over the overflow share (Long.MAX_VALUE would skip it). The fixture never hits it.
        slot -> EB_REF_SCRIPT_CAP,
        null,
        () -> "bench-tip",
        leios::reservationViewToken,
        prebuildMs,
        new ForgeBodyPrebuild.Stats(),
        ebPrebuilder);
  }

  // ── budgets ─────────────────────────────────────────────────────────────────────────────────

  private static void check(
      StringBuilder report,
      List<String> fails,
      String name,
      double p50,
      String baseline,
      double factor,
      double cap) {
    StringBuilder why = new StringBuilder();
    if (baseline != null) {
      double b = Double.parseDouble(baseline.trim());
      // The factor, but never tighter than baseline + slack: a sub-millisecond baseline (the
      // pre-build hit) would otherwise fail on scheduler noise alone.
      double limit = Math.max(b * factor, b + conf("_SLACK_MS", 2.0));
      if (p50 > limit) {
        why.append(String.format(Locale.ROOT, " > %.1fx baseline (limit %.2f ms)", factor, limit));
      }
    }
    if (p50 > cap) {
      why.append(String.format(Locale.ROOT, " > absolute cap %.0f ms", cap));
    }
    line(
        report,
        "budget %-5s p50 %8.2f ms  baseline %s  factor %.2f  cap %.0f ms  %s",
        name,
        p50,
        baseline == null ? "n/a" : baseline.trim() + " ms",
        factor,
        cap,
        why.length() == 0 ? "ok" : "EXCEEDED" + why);
    if (why.length() > 0) {
      fails.add(name + " p50 " + String.format(Locale.ROOT, "%.2f", p50) + " ms" + why);
    }
  }

  private static Properties loadBaseline() throws Exception {
    Properties p = new Properties();
    String override = conf("_BASELINE");
    if (override != null && !override.isBlank()) {
      try (var in = Files.newInputStream(Path.of(override))) {
        p.load(in);
      }
      return p;
    }
    try (var in = ForgeBodyBench.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      if (in != null) {
        p.load(in);
      }
    }
    return p;
  }

  /**
   * Record the measured p50s as this host's keys in {@code _BASELINE} (default: the source-tree
   * resource), keeping every other host's keys and the default keys.
   */
  private static void writeBaseline(double fresh, double hit) throws Exception {
    String path = conf("_BASELINE");
    Path out =
        path != null && !path.isBlank()
            ? Path.of(path)
            : Path.of(System.getProperty("user.dir"), "src", "test", "resources", RESOURCE);
    Properties p = new Properties();
    if (Files.exists(out)) {
      try (var in = Files.newInputStream(out)) {
        p.load(in);
      }
    }
    String host = host();
    p.setProperty("fresh.p50.ms." + host, String.format(Locale.ROOT, "%.2f", fresh));
    p.setProperty("hit.p50.ms." + host, String.format(Locale.ROOT, "%.2f", hit));
    p.putIfAbsent("fresh.p50.ms", String.format(Locale.ROOT, "%.2f", fresh));
    p.putIfAbsent("hit.p50.ms", String.format(Locale.ROOT, "%.2f", hit));
    Files.createDirectories(out.getParent());
    StringBuilder sb =
        new StringBuilder(
            "# p50 (ms) of the forge body bench. <scenario>.p50.ms.<host> is that host's own"
                + " baseline; <scenario>.p50.ms is the fallback for hosts without one. A run"
                + " fails when p50 > factor (1.5) x baseline OR p50 > the absolute cap (fresh 150"
                + " ms, hit 50 ms).\n# Record this host: BEAN_FORGE_BENCH_UPDATE_BASELINE=1 make"
                + " forge-bench\n");
    new java.util.TreeSet<>(p.stringPropertyNames())
        .forEach(k -> sb.append(k).append('=').append(p.getProperty(k)).append('\n'));
    Files.writeString(out, sb.toString());
  }

  /**
   * The walk-work check: lookups are counted by {@link ForgePhaseTimers} and do not depend on the
   * speed of the machine or of the UTxO store, so a repeated resolve (the sizeOf+add double walk)
   * fails here even when the milliseconds still fit the budget.
   */
  private static void checkWork(
      List<String> fails, int it, Map<String, Double> split, long rbBound, long ebBound) {
    double rb = split.getOrDefault("rbLookups", -1.0);
    double eb = split.getOrDefault("ebLookups", -1.0);
    if (split.getOrDefault("rbWalkTxs", 0.0) <= 0 || rb < 0) {
      fails.add(
          "iteration "
              + it
              + ": RB walk did not run: the bench no longer exercises it (no rbWalkTxs/rbLookups"
              + " in the forge-phases line)");
    }
    if (split.getOrDefault("ebWalkTxs", 0.0) <= 0 || eb < 0) {
      fails.add(
          "iteration "
              + it
              + ": EB walk did not run: the bench no longer exercises it (no ebWalkTxs/ebLookups"
              + " in the forge-phases line; is the EB reference-script cap finite and the overflow"
              + " non-empty?)");
    }
    if (rb > rbBound) {
      fails.add(
          String.format(
              Locale.ROOT,
              "iteration %d: RB walk made %.0f UTxO lookups, bound %d (each input and reference"
                  + " input of the walked txs may be resolved once)",
              it,
              rb,
              rbBound));
    }
    if (eb > ebBound) {
      fails.add(
          String.format(
              Locale.ROOT,
              "iteration %d: EB walk made %.0f UTxO lookups, bound %d (only txs not resolved from"
                  + " the parent may look anything up)",
              it,
              eb,
              ebBound));
    }
  }

  /** This host's short name (override BEAN_FORGE_BENCH_HOST), safe as a properties key suffix. */
  private static String host() {
    String h = conf("_HOST");
    if (h == null || h.isBlank()) {
      try {
        h = java.net.InetAddress.getLocalHost().getHostName();
      } catch (java.io.IOException e) {
        h = "unknown";
      }
    }
    int dot = h.indexOf('.');
    String shortName = dot > 0 ? h.substring(0, dot) : h;
    return shortName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
  }

  /** {@code <scenario>.p50.ms.<host>}, else the default {@code <scenario>.p50.ms}, else null. */
  private static String baselineFor(
      Properties p, String scenario, String host, StringBuilder report) {
    String own = p.getProperty(scenario + ".p50.ms." + host);
    if (own != null) {
      return own;
    }
    String dflt = p.getProperty(scenario + ".p50.ms");
    if (dflt != null) {
      line(
          report,
          "note: no %s.p50.ms.%s; using the default %s.p50.ms (another host's numbers); record"
              + " yours with BEAN_FORGE_BENCH_UPDATE_BASELINE=1 and"
              + " BEAN_FORGE_BENCH_BASELINE=<file>",
          scenario,
          host,
          scenario);
    }
    return dflt;
  }

  private static void publish(StringBuilder report) throws Exception {
    System.out.print(report);
    String path = conf("_REPORT");
    if (path != null && !path.isBlank()) {
      Path p = Path.of(path);
      Files.createDirectories(p.getParent());
      Files.writeString(p, report.toString());
    }
  }

  // ── reporting ───────────────────────────────────────────────────────────────────────────────

  private static void line(StringBuilder sb, String fmt, Object... args) {
    sb.append(String.format(Locale.ROOT, fmt, args)).append('\n');
  }

  private static double p50(List<Double> v) {
    return pct(v, 0.5);
  }

  private static double pct(List<Double> v, double q) {
    double[] s = v.stream().mapToDouble(Double::doubleValue).sorted().toArray();
    int i = (int) Math.min(s.length - 1, Math.max(0, Math.ceil(s.length * q) - 1));
    return s[i];
  }

  private static void row(StringBuilder sb, String name, List<Double> v) {
    line(sb, "%-34s %9.2f %9.2f %9.2f %5d", name, p50(v), pct(v, 0.9), pct(v, 1.0), v.size());
  }

  /** The numeric key=value fields of the last {@code forge-phases} line the timers emitted. */
  private static Map<String, Double> lastPhases(List<String> lines) {
    Map<String, Double> out = new LinkedHashMap<>();
    synchronized (lines) {
      for (int i = lines.size() - 1; i >= 0; i--) {
        String l = lines.get(i);
        if (!l.contains(ForgePhaseTimers.BODY_TAG + " ")) {
          continue;
        }
        for (String tok : l.split(" ")) {
          int eq = tok.indexOf('=');
          if (eq > 0 && !tok.startsWith("slot=")) {
            try {
              out.put(tok.substring(0, eq), Double.parseDouble(tok.substring(eq + 1)));
            } catch (NumberFormatException ignored) {
              // not a numeric field
            }
          }
        }
        return out;
      }
    }
    return out;
  }

  private static void splitRows(StringBuilder sb, List<Map<String, Double>> runs) {
    Map<String, List<Double>> by = new LinkedHashMap<>();
    for (Map<String, Double> r : runs) {
      r.forEach((k, v) -> by.computeIfAbsent(k, x -> new ArrayList<>()).add(v));
    }
    if (by.isEmpty()) {
      line(sb, "  (no forge-phases line: the body path did not run)");
      return;
    }
    by.forEach(
        (k, v) -> {
          if (p50(v) > 0.0) {
            line(sb, "  %-16s %10.1f", k, p50(v));
          }
        });
  }

  /**
   * Release the reservation so the next iteration can reserve the same txs again (abort is
   * private).
   */
  private static void abortReservation(ForgeLoop.LeiosAnnouncement a) throws Exception {
    var m = ForgeLoop.LeiosAnnouncement.class.getDeclaredMethod("abort");
    m.setAccessible(true);
    m.invoke(a);
  }

  // ── fixture builders (mirrors benchmark/MempoolBenchFixture) ─────────────────────────────────

  /**
   * One spend of {@code (inTx, 0)} holding {@code inCoin}: payment + change outputs, ~236 B with
   * the vkey witness as the flood. {@code ref >= 0} adds that reference-script output as a
   * reference input (body key 18).
   */
  private static Fixture spendTx(byte[] inTx, long inCoin, int ref, byte[] vkey, byte[] addr) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(ref >= 0 ? 4 : 3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inTx)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(inCoin - FEE - 2_000_000)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeUInt(FEE);
    if (ref >= 0) {
      w.writeUInt(18)
          .writeTag(258)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(refTxId(ref))
          .writeUInt(0);
    }
    byte[] body = w.toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
            .toByteArray();
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new Fixture(raw, Blake2b.hash256(body));
  }

  /** An output carrying a native-script reference script of a few hundred bytes. */
  private static byte[] refScriptOut(byte[] address, int variant) {
    int keys = 12 + variant;
    CborWriter script = new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(keys);
    for (int k = 0; k < keys; k++) {
      script.writeArrayHeader(2).writeUInt(0).writeBytes(filled(28, 0x10 + k));
    }
    byte[] inner =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeEncoded(script.toByteArray())
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(INPUT_COIN)
        .writeUInt(3)
        .writeTag(24)
        .writeBytes(inner)
        .toByteArray();
  }

  private static byte[] refTxId(int r) {
    return filled(32, 0xE0 + r);
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static Map<Transaction.Input, UtxoEntry> viewOf(LedgerHandle handle) {
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        return key instanceof Transaction.Input in
            ? handle.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry).orElse(null)
            : null;
      }

      @Override
      public boolean containsKey(Object key) {
        return get(key) != null;
      }

      @Override
      public int size() {
        return Integer.MAX_VALUE >> 1;
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("lookup-only ledger-handle view");
      }
    };
  }

  private static byte[] enterprise(byte[] keyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(keyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] inputTxId(int i) {
    byte[] t = new byte[32];
    long x = i * 0x9E3779B97F4A7C15L + 0x123456789L;
    for (int b = 0; b < 32; b++) {
      x ^= (x >>> 30);
      x *= 0xBF58476D1CE4E5B9L;
      x ^= (x >>> 27);
      t[b] = (byte) x;
    }
    return t;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
