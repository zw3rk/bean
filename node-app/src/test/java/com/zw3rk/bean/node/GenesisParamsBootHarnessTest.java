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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B1 at the real boot, on the LIVE magic-164 genesis files (iohk-nix d68984be): {@link
 * FullNodeMain#run}, a cold from-genesis {@code --leios} boot unwound at the follow seam, log
 * streams captured. T4 (the disagreement table), T6 (the shadow changes nothing), T7 (it cannot
 * stop a boot), T8 (a chain it does not apply to).
 *
 * <p>Runs in the boot-harness JVM (the class name ends in {@code BootHarnessTest}).
 */
final class GenesisParamsBootHarnessTest {

  private static final class Wired extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  @TempDir Path dir;

  @AfterEach
  void restore() {
    System.clearProperty(GenesisParamShadow.PROPERTY);
    System.clearProperty(MempoolParamShadow.PROPERTY);
    MempoolParamShadow.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    Era.enableDijkstra(true);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  private record Booted(String out, String err, Mempool mempool, String metrics, BootProbe probe) {
    String all() {
      return out + "\n" + err;
    }
  }

  /** T4: the disagreement table of the design note, read off the real boot. */
  @Test
  void t4TheBootReportsTheDocumentedDisagreements() throws Exception {
    Booted b = boot(live(dir.resolve("a")), dir.resolve("a"));
    String line = lineWith(b.all(), "GENESIS-PARAMS: built=1");
    assertTrue(line.contains("width=54"), line);
    assertTrue(line.contains("authoritative=true"), line);
    // OWNER 2026-11-02: the mempool runs on B1 (it disagreed in 14 keys while it ran on the
    // shelley-genesis scalars).
    assertTrue(
        line.contains(
            "ratify=4+23absent mempool=0 n2c=9+23absent leios=0 ref_script_caps=0"
                + " mempool_major=0"),
        line);
    assertTrue(b.all().contains("GENESIS-PARAMS assumes every hard fork happens at epoch 0"));
    String all = b.all();
    assertTrue(all.contains("consumer=ratify key=8 (nOpt) epoch=0: b1=150 consumer=500"), all);
    assertFalse(all.contains("consumer=mempool"), all);
    assertTrue(
        all.contains("consumer=n2c key=12 (key 12) epoch=0")
            || all.contains("consumer=n2c key=14"));
    assertFalse(all.contains("consumer=n2c key=11 "), "[2,10] and [1,5] are the same tau");
    assertFalse(all.contains("consumer=leios"), "the schedules read the file B1 reads");
    assertFalse(all.contains("consumer=ref_script_caps"));
    String m = b.metrics();
    assertTrue(m.contains("bean_genesis_params_built 1"), m);
    assertTrue(m.contains("bean_genesis_params_width 54"), m);
    assertTrue(m.contains("bean_genesis_params_disagreements_total{consumer=\"mempool\"} 0"), m);
    assertTrue(m.contains("bean_genesis_params_compared{consumer=\"mempool\"} 1"), m);
    assertTrue(m.contains("bean_genesis_params_disagreements_total{consumer=\"ratify\"} 27"), m);
    assertTrue(m.contains("bean_genesis_params_stale_keys_total 0"), m);
  }

  /** T6: with the shadow off the node is the same node: same log, same mempool parameters. */
  @Test
  void t6TheShadowChangesNothing() throws Exception {
    Booted on = boot(live(dir.resolve("on")), dir.resolve("on"));
    System.setProperty(GenesisParamShadow.PROPERTY, "false");
    GenesisParamShadow.resetForTesting(); // the section of the first boot would linger in this JVM
    Booted off = boot(live(dir.resolve("off")), dir.resolve("off"));
    assertTrue(on.all().contains("GENESIS-PARAMS: built=1"));
    assertFalse(off.all().contains("GENESIS-PARAMS"), "switched off: no shadow line at all");
    assertFalse(off.metrics().contains("bean_genesis_params"), "switched off: no shadow metric");
    assertSameLines(visible(off.all(), dir.resolve("off")), visible(on.all(), dir.resolve("on")));
    assertEquals(off.mempool().protocolMajor(), on.mempool().protocolMajor());
    assertEquals(mempoolParams(off.mempool()), mempoolParams(on.mempool()), "mempool pparams");
    assertEquals(
        withoutShadow(off.metrics()), withoutShadow(on.metrics()), "every other metric line");
  }

  /**
   * B4: the real from-genesis boot arms the mempool's parameter shadow once the refold has fed B1,
   * and says so; the mempool's own parameters are the same with and without it.
   */
  @Test
  void t9TheMempoolParamShadowArmsOnAFromGenesisBoot() throws Exception {
    Booted on = boot(live(dir.resolve("m-on")), dir.resolve("m-on"));
    String line = lineWith(on.all(), "MEMPOOL-PARAM-SHADOW armed:");
    assertTrue(line.contains("view=enacted") && line.contains("sample=1"), line);
    assertTrue(on.metrics().contains("bean_mempool_param_shadow_enabled 1"), on.metrics());
    assertTrue(
        on.metrics().contains("# HELP bean_mempool_param_shadow_would_reject_total Distinct txs"));
    assertTrue(paramShadow(on.mempool()) != null, "attached to the mempool");

    System.setProperty(MempoolParamShadow.PROPERTY, "false");
    MempoolParamShadow.resetForTesting();
    Booted off = boot(live(dir.resolve("m-off")), dir.resolve("m-off"));
    assertTrue(off.all().contains("MEMPOOL-PARAM-SHADOW not armed: switched off"), off.all());
    assertFalse(off.metrics().contains("bean_mempool_param_shadow"), "no metric when off");
    assertTrue(off.all().contains("GENESIS-PARAMS: built=1"), "B1 itself is unaffected");
    assertEquals(null, paramShadow(off.mempool()), "nothing attached when off");
    assertEquals(mempoolParams(off.mempool()), mempoolParams(on.mempool()), "mempool pparams");
    assertSameLines(
        visible(off.all(), dir.resolve("m-off")), visible(on.all(), dir.resolve("m-on")));
  }

  /**
   * B4: a from-genesis boot WITHOUT a Leios schedule (so no B1 and an early return in the
   * parameter-schedule report) still says that the mempool shadow is not armed, and why.
   */
  @Test
  void t10ABootWithoutSchedulesSaysTheMempoolShadowIsNotArmed() throws Exception {
    Booted b = boot(live(dir.resolve("n")), dir.resolve("n"), false);
    assertTrue(b.all().contains("MEMPOOL-PARAM-SHADOW not armed:"), b.all());
    assertFalse(b.metrics().contains("bean_mempool_param_shadow"), "no metric when not armed");
  }

  /** T7: a genesis file B1 cannot read builds no B1, and the boot goes on. */
  @Test
  void t7AnUnreadableFileBuildsNothingAndStopsNothing() throws Exception {
    Path a = live(dir.resolve("a"));
    Files.delete(a.resolveSibling("alonzo-genesis.json"));
    Booted missing = boot(a, dir.resolve("a"));
    assertTrue(
        lineWith(missing.all(), "GENESIS-PARAMS not built").contains("alonzo-genesis.json"),
        missing.all());
    assertTrue(missing.metrics().contains("bean_genesis_params_built 0"));

    Path c = live(dir.resolve("c"));
    Files.writeString(c.resolveSibling("alonzo-genesis.json"), "{ not json");
    Booted corrupt = boot(c, dir.resolve("c"));
    assertTrue(corrupt.all().contains("GENESIS-PARAMS not built"), corrupt.all());

    Path d = live(dir.resolve("d"));
    Files.writeString(
        d.resolveSibling("conway-genesis.json"),
        Files.readString(d.resolveSibling("conway-genesis.json"))
            .replace("\"minFeeRefScriptCostPerByte\"", "\"renamedByTest\""));
    Booted extras = boot(d, dir.resolve("d"));
    assertTrue(
        lineWith(extras.all(), "GENESIS-PARAMS not built").contains("minFeeRefScriptCostPerByte"),
        extras.all());
  }

  /**
   * OWNER 2026-11-02: the real from-genesis boot hands the mempool the network's parameters (B1's
   * enacted view) and says so with the source and the hash; the frozen-at-genesis warning is gone.
   */
  @Test
  void t11TheBootRunsTheMempoolOnTheNetworkParameters() throws Exception {
    Booted b = boot(live(dir.resolve("p")), dir.resolve("p"));
    String line = lineWith(b.all(), "PPARAMS-SOURCE from-genesis mempool:");
    assertTrue(line.contains("source=network") && line.contains("epoch=0"), line);
    assertTrue(line.matches(".*hash=[0-9a-f]{64} .*"), line);
    assertTrue(line.contains("coinsPerUTxOByte 4310"), line);
    assertFalse(b.all().contains("frozen at GENESIS"), b.all());
    assertFalse(b.all().contains("source=genesis-scalars"), b.all());
    com.zw3rk.bean.ledger.conway.ProtocolParams network =
        com.zw3rk.bean.ledger.conway.SnapshotLoader.protocolParamsFromArray(
            B4Rig.b1State().enactedArrayFor(0));
    assertEquals(network, mempoolParams(b.mempool()), "admission runs on the network's set");
    assertEquals(network, b.mempool().publishedProtocolParams(), "and the forge view with it");
    // OWNER 2026-11-02, "align to tip+1": no wall clock; an empty chain is Origin, judged at 0.
    assertFalse(b.mempool().wallClockWired());
    assertEquals(0L, b.mempool().currentSlot(), "Origin judges at minimumPossibleSlotNo");
  }

  /**
   * Review Low (5): the production wiring, pinned at the real boot. The enacted-updates sink the
   * boot installed on its RATIFY monitor reaches the mempool through the follower, and the rollback
   * sink it installed undoes the change (LedgerStage's {@code withFollowerRollback}). The metric
   * section is registered.
   */
  @Test
  void t13TheBootWiresTheFollowerIntoTheMonitorsEnactAndRollbackSinks() throws Exception {
    Booted b = boot(live(dir.resolve("w")), dir.resolve("w"));
    RatifyMonitor monitor = b.probe().fromGenesisRatifyMonitor();
    FromGenesisParamFollower follower = b.probe().paramFollower();
    assertTrue(monitor != null && follower != null, "the from-genesis pair reaches the seam");
    assertEquals(16_384L, b.mempool().publishedProtocolParams().maxTxSize());
    byte[] lower =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(1)
            .writeUInt(3)
            .writeUInt(8_192)
            .toByteArray();
    monitor.enactedParameterUpdatesSinkForTesting().accept(2L, List.of(lower));
    assertEquals(
        8_192L, b.mempool().publishedProtocolParams().maxTxSize(), "the installed enact sink");
    assertEquals(2L, follower.currentEpoch());
    monitor.rolledBackToEpochSinkForTesting().accept(1L);
    assertEquals(
        16_384L, b.mempool().publishedProtocolParams().maxTxSize(), "the installed rollback sink");
    assertTrue(b.metrics().contains("bean_fromgenesis_pparams_changes_total 1"), b.metrics());
  }

  /** The explicit override keeps the frozen scalars, and the boot says why. */
  @Test
  void t12TheOverrideKeepsTheShelleyScalarsAndSaysSo() throws Exception {
    System.setProperty(FromGenesisParamFollower.PROPERTY, FromGenesisParamFollower.GENESIS_SCALARS);
    try {
      Booted b = boot(live(dir.resolve("o")), dir.resolve("o"));
      String line = lineWith(b.all(), "PPARAMS-SOURCE from-genesis mempool:");
      assertTrue(line.contains("source=genesis-scalars") && line.contains("overridden"), line);
      assertEquals(
          B4Rig.shelley().protocolParams().maxTxSize(),
          b.mempool().publishedProtocolParams().maxTxSize());
      assertEquals(0L, b.mempool().publishedProtocolParams().coinsPerUtxoByte(), "the old posture");
    } finally {
      System.clearProperty(FromGenesisParamFollower.PROPERTY);
    }
  }

  // ----- helpers

  private static String lineWith(String text, String needle) {
    return text.lines()
        .filter(l -> l.contains(needle))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line with '" + needle + "' in:\n" + text));
  }

  /**
   * The two logs hold the same lines, the same number of times. Not their order: a timer thread
   * (for example the {@code HistoryRetention} "eb-txs: uncertified-EB collection waits" line) lands
   * wherever the scheduler puts it, and the property is "the shadow adds and removes no line".
   */
  private static void assertSameLines(List<String> off, List<String> on) {
    assertEquals(
        off.stream().sorted().collect(Collectors.toList()),
        on.stream().sorted().collect(Collectors.toList()),
        "log lines (as a multiset)");
  }

  /** The log without what legitimately differs between two boots or belongs to the shadow. */
  private static List<String> visible(String text, Path boot) {
    return text.lines()
        .filter(l -> !l.contains("GENESIS-PARAMS") && !l.contains("genesis-params"))
        .filter(l -> !l.contains("MEMPOOL-PARAM-SHADOW") && !l.contains("mempool-param-shadow"))
        .filter(l -> !l.contains("PHASE2-ORACLE")) // armed with the B4 shadow, off by default
        .filter(l -> !l.contains("mem: rss="))
        // the 30 s status loop prints these when a boot happens to live long enough
        .filter(l -> !l.contains("committee pending="))
        // The same 30 s status loop prints the leios-cert line in that iteration, next to the
        // committee line above: present only when a boot lives past 30 s. Time-driven.
        .filter(l -> !l.contains("🌿 leios-cert:"))
        // The consumer summary logs once per 30 s, and logs after its sleep before it re-reads
        // `running`, so a stopped boot's logger still prints one line up to 30 s later, into
        // whichever capture is open then. Time-driven, not the shadow.
        .filter(l -> !l.contains("👥 [consumers]"))
        // The σ-drift monitor's heartbeat: first printed one 10 s sleep after the boot started it,
        // so only by a boot that lives that long; and the monitor prints after its sleep before it
        // re-reads `running`, so a stopped boot's monitor still prints once, up to 10 s after the
        // unwind, into whichever capture is open then. (The unwind now clears `running`, see
        // BootUnwindStopsItsLoopsBootHarnessTest; before, it never stopped.) Time-driven.
        .filter(l -> !l.contains("[σ-watch] "))
        // The same monitor's clean σ-fold census line (the DIVERGENCE alarm is kept): time-driven.
        .filter(l -> !l.contains("[σ-fold] clean"))
        .map(l -> l.replace(boot.toString(), "<D>"))
        // the PPARAMS-SOURCE line carries the rebuild's wall-clock time
        .map(l -> l.replaceAll("took=[0-9.]+ ms", "took=<t> ms"))
        .collect(Collectors.toList());
  }

  private static String withoutShadow(String metrics) {
    return metrics
        .lines()
        .filter(l -> !l.contains("bean_genesis_params"))
        .filter(l -> !l.contains("bean_mempool_param_shadow"))
        .filter(l -> !l.contains("bean_phase2_differential"))
        // the follower's rebuild timers are wall-clock durations: they differ between two boots
        .filter(l -> !l.startsWith("bean_fromgenesis_pparams_") || !l.contains("rebuild_nanos"))
        // The forge gate counts one verdict per slot tick into a process-wide counter
        // (ProducerWiring.GATE_VERDICTS), so the second boot's render still holds the first
        // boot's ticks, and the tick count follows each boot's duration: compare the samples, not
        // their counts.
        .map(
            l ->
                l.startsWith("bean_forge_gate_verdicts_total{")
                    ? l.replaceAll(" \\d+$", " <n>")
                    : l)
        .collect(Collectors.joining("\n"));
  }

  private static Object paramShadow(Mempool m) throws Exception {
    java.lang.reflect.Field f = Mempool.class.getDeclaredField("paramShadow");
    f.setAccessible(true);
    return f.get(m);
  }

  private static Object mempoolParams(Mempool m) throws Exception {
    java.lang.reflect.Field f = Mempool.class.getDeclaredField("pparams");
    f.setAccessible(true);
    return f.get(m);
  }

  // ----- fixtures

  private Path live(Path where) throws Exception {
    Files.createDirectories(where);
    for (String f : List.of("shelley", "alonzo", "conway", "dijkstra")) {
      try (InputStream in =
          GenesisParamsBootHarnessTest.class.getResourceAsStream(
              "/genesis/live-d68984be/" + f + "-genesis.json")) {
        Files.write(where.resolve(f + "-genesis.json"), in.readAllBytes());
      }
    }
    return where.resolve("shelley-genesis.json");
  }

  private Booted boot(Path shelley, Path root) {
    return boot(shelley, root, true);
  }

  private static String[] args(Path shelley, Path root, boolean leios) {
    List<String> a =
        new ArrayList<>(
            List.of(
                "--network",
                "leios",
                "--db-dir",
                root.resolve("db").toString(),
                "--socket",
                root.resolve("node.socket").toString(),
                "--shelley-genesis",
                shelley.toString(),
                "--peers",
                "127.0.0.1:3001"));
    if (leios) {
      a.add("--leios");
    }
    return a.toArray(new String[0]);
  }

  private Booted boot(Path shelley, Path root, boolean leios) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    Mempool[] mempool = new Mempool[1];
    BootProbe[] probe = new BootProbe[1];
    List<String> stages = new ArrayList<>();
    Throwable thrown;
    try {
      System.setOut(new PrintStream(out, true));
      System.setErr(new PrintStream(err, true));
      thrown =
          assertThrows(
              Throwable.class,
              () ->
                  FullNodeMain.run(
                      args(shelley, root, leios),
                      new BootHooks() {
                        @Override
                        public void onStage(String stage) {
                          stages.add(stage);
                        }

                        @Override
                        public void onWired(BootProbe wired) {
                          mempool[0] = wired.mempool();
                          probe[0] = wired;
                          throw new Wired();
                        }
                      }));
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    assertTrue(
        thrown instanceof Wired,
        "boot did not reach the follow seam: " + thrown + "; stages " + stages + "\n" + out + err);
    return new Booted(
        out.toString(), err.toString(), mempool[0], MetricsSections.shared().render(), probe[0]);
  }
}
