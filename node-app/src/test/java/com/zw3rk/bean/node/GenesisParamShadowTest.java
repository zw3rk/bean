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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B1 at the boundary, on the live files, with the consumers built as the boot builds them. T4 (per
 * boundary), T7 (containment), T8 (a chain it does not apply to).
 */
final class GenesisParamShadowTest {

  @TempDir Path dir;

  @AfterEach
  void clean() {
    System.clearProperty(GenesisParamShadow.PROPERTY);
    System.clearProperty(com.zw3rk.bean.ledger.conway.Enact.RATIFY_ENACT_PROPERTY);
    GenesisParamShadow.resetForTesting();
  }

  private static String text(String resource) throws Exception {
    try (InputStream in = GenesisParamShadowTest.class.getResourceAsStream(resource)) {
      return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
  }

  private record Rig(
      GenesisParamShadow shadow,
      LeiosParamsSchedule leios,
      RefScriptCapSchedule caps,
      ShelleyGenesis shelley) {}

  private Rig rig(Supplier<byte[]> holder, Supplier<byte[]> n2cLive) throws Exception {
    for (String f : List.of("shelley", "alonzo", "conway", "dijkstra")) {
      Files.writeString(
          dir.resolve(f + "-genesis.json"), text("/genesis/live-d68984be/" + f + "-genesis.json"));
    }
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(text("/genesis/live-d68984be/shelley-genesis.json"));
    DijkstraGenesis dijkstra =
        DijkstraGenesis.parse(text("/genesis/live-d68984be/dijkstra-genesis.json"));
    long sizeRb = shelley.pparamScalars().get("maxBlockBodySize");
    LeiosParamsSchedule leios =
        LeiosBootWiring.leiosScheduleFor(
            LeiosPrototype.W42, Optional.of(dijkstra), shelley.slotLengthMillis(), sizeRb);
    RefScriptCapSchedule caps = RefScriptCapSchedule.of(dijkstra);
    ProtocolParams base = caps.applyGenesis(shelley.protocolParams());
    GenesisParamShadow shadow =
        GenesisParamShadow.create(
            dir.resolve("shelley-genesis.json"),
            shelley,
            new GenesisParamShadow.Sources(
                holder,
                base,
                caps,
                leios,
                () -> 12,
                ConwayProtocolParams.pparams(),
                LeiosPrototype.W42,
                shelley.slotLengthMillis(),
                sizeRb,
                n2cLive));
    assertNotNull(shadow);
    return new Rig(shadow, leios, caps, shelley);
  }

  private Rig rig(Supplier<byte[]> holder) throws Exception {
    return rig(holder, null);
  }

  private static byte[] update(long... keyValue) {
    CborWriter w = new CborWriter().writeMapHeader(keyValue.length / 2);
    for (int i = 0; i < keyValue.length; i += 2) {
      w.writeUInt(keyValue[i]).writeUInt(keyValue[i + 1]);
    }
    return w.toByteArray();
  }

  private static boolean has(Rig r, String line) {
    return r.shadow().prometheus().lines().anyMatch(l -> l.equals(line));
  }

  /** The epoch-24 shape: keys 45 and 46. Schedules and B1 follow it alike: no disagreement. */
  @Test
  void aFollowedEnactmentLeavesLeiosAndCapsAgreeing() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    List<byte[]> u = List.of(update(45, 308_000, 46, 2_000_000, 34, 777));
    r.leios().enact(24, u);
    r.caps().enact(24, u);
    r.shadow().onEnacted(24, u);
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 0"));
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"ref_script_caps\"} 0"));
    assertTrue(has(r, "bean_genesis_params_stale_keys_total 0"));
  }

  /**
   * AD16: the N2C consumer is compared at every boundary, not only at boot. N2C holds a fixed
   * array; after an enactment B1 serves another value for the key, which is a new fact at that
   * epoch: it is logged for the n2c consumer at epoch 24 (before: never, past boot).
   */
  @Test
  void ad16TheN2cConsumerIsComparedAtEveryBoundary() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    List<String> lines = new java.util.ArrayList<>();
    r.shadow().tapForTesting(lines::add);
    r.shadow().onEnacted(24, List.of(update(34, 777)));
    assertTrue(
        lines.stream().anyMatch(l -> l.contains("DISAGREE consumer=n2c") && l.contains("epoch=24")),
        "AD16: the n2c consumer was compared at the epoch-24 boundary: " + lines);
  }

  /** AD16 (+, regression): with no enactment the N2C consumer keeps agreeing at the boundary. */
  @Test
  void ad16WithoutAnEnactmentTheN2cConsumerKeepsItsBootCount() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    long atBoot = n2cDisagreeing(r);
    r.shadow().onEnacted(24, List.of());
    assertEquals(atBoot, n2cDisagreeing(r));
  }

  private static long n2cDisagreeing(Rig r) {
    return r.shadow()
        .prometheus()
        .lines()
        .filter(l -> l.startsWith("bean_genesis_params_disagreeing_keys{consumer=\"n2c\"}"))
        .mapToLong(l -> Long.parseLong(l.substring(l.lastIndexOf(' ') + 1).trim()))
        .findFirst()
        .orElse(0L);
  }

  /** A schedule that missed the enactment is reported, once. */
  @Test
  void aScheduleThatMissedAnEnactmentIsReportedOnce() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    List<byte[]> u = List.of(update(45, 308_000, 46, 2_000_000));
    r.shadow().onEnacted(24, u); // the schedule never saw it
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 1"));
    r.shadow().onEnacted(24, u); // a re-crossing: the same (consumer, key, epoch)
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 1"));
    r.shadow().onEnacted(25, List.of()); // the next epoch: a new triple
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 2"));
  }

  /**
   * B1-F 1: the same (epoch, consumer, key) re-crossed on another fork with a different value pair
   * is a new fact: counted and logged. The same pair again stays deduplicated.
   */
  @Test
  void aRecrossingThatChangesTheValuePairIsCountedAndLogged() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    List<String> lines = new java.util.ArrayList<>();
    r.shadow().tapForTesting(lines::add);
    r.shadow().onEnacted(24, List.of(update(45, 308_000))); // the schedule never saw it
    r.shadow().onRollback(23);
    r.shadow().onEnacted(24, List.of(update(45, 400_000))); // another fork, another value
    long leiosLines = lines.stream().filter(l -> l.contains("DISAGREE consumer=leios key=40")).count();
    assertEquals(2, leiosLines, lines.toString());
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 2"));
    r.shadow().onRollback(23);
    r.shadow().onEnacted(24, List.of(update(45, 400_000))); // same pair again: deduplicated
    assertTrue(has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 2"));
  }

  /** B1-F 2: one INFO line per live boundary with the disagreeing counts. */
  @Test
  void eachLiveBoundaryLogsOneLineWithTheDisagreeingCounts() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    List<String> lines = new java.util.ArrayList<>();
    r.shadow().tapForTesting(lines::add);
    r.shadow().onEnacted(23, List.of()); // during the re-fold: no per-boundary line
    assertEquals(0, lines.stream().filter(l -> l.contains("boundary epoch=")).count());
    r.shadow().endRefold();
    r.shadow().onEnacted(24, List.of(update(45, 308_000))); // the schedule missed it
    List<String> boundary = lines.stream().filter(l -> l.contains("boundary epoch=24")).toList();
    assertEquals(1, boundary.size(), lines.toString());
    assertTrue(boundary.get(0).contains("leios=1"), boundary.get(0));
  }

  /**
   * B1-F 6: the shadow sees the boundary even when the schedules' sink in front of it throws (the
   * R48-PARAM-1 rethrow), and the failure still propagates.
   */
  @Test
  void theShadowRunsEvenWhenTheSinkInFrontOfItRethrows() throws Exception {
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    var sink =
        LedgerStage.withShadow(
            (epoch, updates) -> {
              throw new IllegalStateException("schedule failed");
            },
            r.shadow());
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class, () -> sink.accept(24L, List.of(update(45, 308_000))));
    assertTrue(
        has(r, "bean_genesis_params_disagreements_total{consumer=\"leios\"} 1"),
        "the shadow compared the boundary the failed sink left behind");
  }

  @Test
  void aDeferredKeyIsStaleAndARollbackClearsIt() throws Exception {
    // Staleness is the ratify.enact=OFF (WS76 F2) accounting; pin the escape hatch.
    System.setProperty(com.zw3rk.bean.ledger.conway.Enact.RATIFY_ENACT_PROPERTY, "false");
    Rig r = rig(() -> ConwayProtocolParams.pparams());
    r.shadow().onEnacted(31, List.of(update(17, 4_000, 8, 200)));
    assertTrue(has(r, "bean_genesis_params_stale_keys_total 2"));
    assertTrue(has(r, "bean_genesis_params_stale_keys 2"));
    assertEquals(2, r.shadow().state().staleSince(40).size());
    r.shadow().onRollback(30);
    assertTrue(has(r, "bean_genesis_params_stale_keys 0"));
    assertTrue(has(r, "bean_genesis_params_stale_keys_total 2"), "distinct pairs seen, kept");
  }

  /**
   * The QuantumDingo epoch-10 shape through the shadow: ratify.enact ON (default), N2C reading
   * the live served array, and a {@code maxTxExUnits} enactment entering epoch 10. The n2c
   * consumer disagrees on nothing and no key is stale — no false WS76 F2 deferral.
   */
  @Test
  void aLiveN2cSourceAgreesAcrossAMaxTxExUnitsEnactmentWithRatifyEnactOn() throws Exception {
    System.clearProperty(com.zw3rk.bean.ledger.conway.Enact.RATIFY_ENACT_PROPERTY);
    java.util.concurrent.atomic.AtomicReference<GenesisParamShadow> ref =
        new java.util.concurrent.atomic.AtomicReference<>();
    Rig r =
        rig(
            () -> ConwayProtocolParams.pparams(),
            () ->
                ref.get() == null
                    ? ConwayProtocolParams.pparams()
                    : ref.get().state().servedArrayFor(Long.MAX_VALUE));
    ref.set(r.shadow());
    byte[] exUnits =
        new CborWriter().writeArrayHeader(2).writeUInt(16_500_000).writeUInt(10_000_000_000L).toByteArray();
    byte[] upd =
        new CborWriter().writeMapHeader(1).writeUInt(20).writeEncoded(exUnits).toByteArray();
    List<String> lines = new java.util.ArrayList<>();
    r.shadow().tapForTesting(lines::add);
    r.shadow().onEnacted(10, List.of(upd));
    r.shadow().endRefold();
    r.shadow().onEnacted(10, List.of(upd));
    assertEquals(0, n2cDisagreeing(r), "the live N2C array is B1's served array: " + lines);
    assertTrue(has(r, "bean_genesis_params_stale_keys_total 0"), "nothing deferred with the flag on");
    assertTrue(
        lines.stream().noneMatch(l -> l.contains("DISAGREE consumer=n2c")), lines.toString());
  }

  /** RATIFY's holder applies the deferred key; B1's enacted view does too: they agree again. */
  @Test
  void ratifyIsComparedAgainstTheEnactedViewOneBoundaryLate() throws Exception {
    byte[][] holder = {ConwayProtocolParams.pparams()};
    Rig r = rig(() -> holder[0]);
    int before = disagreeingRatify(r);
    // RATIFY enacts nOpt 150 on its holder at the boundary into 31...
    holder[0] =
        com.zw3rk.bean.ledger.conway.Enact.applyParameterChange(holder[0], update(8, 150));
    List<byte[]> u = List.of(update(8, 150));
    r.shadow().onEnacted(31, u); // ...and B1 records it. The holder is compared at 32.
    r.shadow().onEnacted(32, List.of());
    assertEquals(before - 1, disagreeingRatify(r), "nOpt now agrees: 26 left of 27");
  }

  private static int disagreeingRatify(Rig r) {
    return r.shadow()
        .prometheus()
        .lines()
        .filter(l -> l.startsWith("bean_genesis_params_disagreeing_keys{consumer=\"ratify\"}"))
        .map(l -> Integer.parseInt(l.substring(l.lastIndexOf(' ') + 1)))
        .findFirst()
        .orElseThrow();
  }

  /** T7: a consumer that throws costs the shadow one counted failure and nothing else. */
  @Test
  void aFailingConsumerIsCountedAndNeverThrown() throws Exception {
    boolean[] fail = {false};
    Rig r =
        rig(
            () -> {
              if (fail[0]) {
                throw new IllegalStateException("holder gone");
              }
              return ConwayProtocolParams.pparams();
            });
    fail[0] = true;
    r.shadow().onEnacted(5, List.of());
    r.shadow().onEnacted(6, List.of());
    assertTrue(has(r, "bean_genesis_params_fold_failed_total 2"));
    r.shadow().onRollback(3);
    r.shadow()
        .onVersion(7, new com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion(13, 0));
  }

  @Test
  void switchedOffThereIsNoShadow() throws Exception {
    System.setProperty(GenesisParamShadow.PROPERTY, "false");
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(text("/genesis/live-d68984be/shelley-genesis.json"));
    assertNull(GenesisParamShadow.create(dir.resolve("shelley-genesis.json"), shelley, null));
  }

  /** T8: preview is not a chain B1 applies to (protocol major is not 12): not built, no throw. */
  @Test
  void aChainThatIsNotBornInTheLastEraBuildsNothing() throws Exception {
    ShelleyGenesis preview = ShelleyGenesis.parse(text("/genesis/preview-shelley-genesis.json"));
    GenesisParamShadow shadow =
        GenesisParamShadow.create(dir.resolve("shelley-genesis.json"), preview, null);
    assertFalse(shadow.built());
    assertTrue(shadow.prometheus().contains("bean_genesis_params_built 0"));
    shadow.onEnacted(3, List.of());
    shadow.onVersion(3, new com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion(11, 0));
  }

  /** Rationals are compared by value, bytes only when the value is not a rational. */
  @Test
  void aRationalIsCompareByValue() {
    byte[] a = new CborWriter().writeArrayHeader(1).writeEncoded(ratio(1, 5)).toByteArray();
    byte[] b = new CborWriter().writeArrayHeader(1).writeEncoded(ratio(2, 10)).toByteArray();
    assertTrue(ParamCbor.sameValue(a, b));
    assertFalse(
        ParamCbor.sameValue(a, new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray()));
  }

  private static byte[] ratio(long n, long d) {
    return new CborWriter()
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(n)
        .writeUInt(d)
        .toByteArray();
  }

  /**
   * A consumer without a source was not compared: it says so, and has no zero to be read as one.
   */
  @Test
  void aSkippedConsumerIsNeverReportedAsAgreeing() throws Exception {
    Rig r = rig(null);
    String m = r.shadow().prometheus();
    assertTrue(has(r, "bean_genesis_params_compared{consumer=\"ratify\"} 0"), m);
    assertTrue(has(r, "bean_genesis_params_compared{consumer=\"leios\"} 1"), m);
    assertFalse(m.contains("bean_genesis_params_disagreeing_keys{consumer=\"ratify\"}"), m);
    assertTrue(has(r, "bean_genesis_params_disagreeing_keys{consumer=\"leios\"} 0"), m);
    var lines = new java.util.ArrayList<String>();
    r.shadow().tapForTesting(lines::add);
    try {
      r.shadow()
          .report(
              new ParamScheduleAuthority.Decision(
                  ParamScheduleAuthority.Source.COLD_START, true, ""));
    } finally {
      r.shadow().tapForTesting(null);
    }
    String line =
        lines.stream().filter(l -> l.contains("GENESIS-PARAMS:")).findFirst().orElseThrow();
    assertTrue(line.contains("ratify=skipped(no RATIFY seed"), line);
    assertFalse(line.contains("ratify=0"), line);
    assertTrue(line.contains("leios=0"), line);
  }

  /**
   * Three epochs, one standing disagreement (RATIFY lacks the Leios keys): one DISAGREE line, a
   * single "re-fold:" summary for the two repeats, nothing after the re-fold, "now agrees" once
   * when it clears; the counter still counts every (consumer, key, epoch).
   */
  @Test
  void aStandingDisagreementIsLoggedOnceSummarisedOnceAndClearedOnce() throws Exception {
    byte[][] holder = {ConwayProtocolParams.pparams()};
    Rig r = rig(() -> holder[0]);
    var lines = new java.util.ArrayList<String>();
    r.shadow().tapForTesting(lines::add);
    try {
      r.shadow().onEnacted(1, List.of());
      r.shadow().onEnacted(2, List.of());
      r.shadow().onEnacted(3, List.of());
      r.shadow().endRefold();
      r.shadow().onEnacted(4, List.of()); // live: a repeat is not logged
      assertTrue(
          lines.stream()
              .anyMatch(
                  l ->
                      l.contains("re-fold: ratify key 8 (nOpt) differed at 3 further epoch(s)")
                          && l.contains("(first 1, last 3)")),
          lines.toString());
      assertEquals(
          1, lines.stream().filter(l -> l.contains("re-fold: ratify key 8 ")).count(), "one line");
      assertEquals(
          0, lines.stream().filter(l -> l.contains("DISAGREE consumer=ratify key=8 ")).count());
      assertTrue(
          has(r, "bean_genesis_params_disagreements_total{consumer=\"ratify\"} 160"),
          r.shadow().prometheus());
      holder[0] =
          com.zw3rk.bean.ledger.conway.Enact.applyParameterChange(holder[0], update(8, 150));
      r.shadow().onEnacted(5, List.of());
      r.shadow().onEnacted(6, List.of());
      assertEquals(
          1,
          lines.stream().filter(l -> l.contains("key 8 (nOpt) epoch=5: now agrees")).count(),
          lines.toString());
    } finally {
      r.shadow().tapForTesting(null);
    }
  }
}
