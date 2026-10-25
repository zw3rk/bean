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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PARAM-RESTORE phase 1, at the real boot: {@link FullNodeMain#run} on a magic-164 style
 * {@code --leios} node, unwound at the follow seam, with the log streams captured. A cold start
 * with a conway genesis beside the shelley one arms the RATIFY monitor and reports an
 * authoritative schedule (INFO, gauge 1). Without the conway genesis there is no monitor, so the
 * schedule is a genesis fallback: ERROR and gauge 0, and the node keeps running; a producer with
 * {@code -Dcardano.bean.param.refuseGenesisFallback=true} refuses to start instead.
 *
 * <p>Runs in the boot-harness JVM (the class name ends in {@code BootHarnessTest}).
 */
final class ParamRestoreBootHarnessTest {

  /** Thrown from the hook at the follow seam, to unwind a boot that wired everything. */
  private static final class Wired extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  @TempDir Path dir;

  @AfterEach
  void restore() {
    System.clearProperty(ParamScheduleAuthority.REFUSE_PROPERTY);
    // A --leios boot of the w41 genesis arms the header codec for the whole JVM.
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    Era.enableDijkstra(true);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /** (+) Cold start, conway genesis present: monitor armed, schedule authoritative. */
  @Test
  void aColdStartWithAConwayGenesisReportsAnAuthoritativeSchedule() throws Exception {
    Path genesis = genesis(true);
    Captured c = boot(args(genesis, false), Wired.class);

    String line = lineWith(c.out(), "PARAM-RESTORE leios");
    assertTrue(line.contains("source=cold-start"), line);
    assertTrue(line.contains("authoritative=true"), line);
    assertTrue(line.contains("genesis: LeiosParams["), line);
    String metrics = MetricsSections.shared().render();
    assertTrue(
        metrics.contains(
            "bean_param_schedule_authoritative{schedule=\"leios\",source=\"cold-start\"} 1"),
        metrics);
  }

  /** (-) No conway genesis: no monitor, genesis fallback, ERROR, gauge 0, the boot goes on. */
  @Test
  void withoutAConwayGenesisTheScheduleIsAGenesisFallbackAndTheBootGoesOn() throws Exception {
    Path genesis = genesis(false);
    Captured c = boot(args(genesis, false), Wired.class);

    String line = lineWith(c.err(), "PARAM-RESTORE leios");
    assertTrue(line.contains("authoritative=false"), line);
    assertTrue(line.contains("source=genesis-fallback"), line);
    assertTrue(line.contains("no RATIFY monitor"), line);
    assertTrue(
        MetricsSections.shared()
            .render()
            .contains(
                "bean_param_schedule_authoritative{schedule=\"leios\",source=\"genesis-fallback\"}"
                    + " 0"),
        MetricsSections.shared().render());
  }

  /** (-) The same fallback with the refusal property on and a producer: the boot is refused. */
  @Test
  void aProducerOnAGenesisFallbackIsRefusedWhenThePropertyIsOn() throws Exception {
    Path genesis = genesis(false);
    System.setProperty(ParamScheduleAuthority.REFUSE_PROPERTY, "true");
    Captured c = boot(args(genesis, true), ParamScheduleAuthority.Refused.class);
    assertTrue(c.err().contains("PARAM-RESTORE leios"), c.err());
  }

  /** (+) A non-producer on the same fallback is not refused even with the property on. */
  @Test
  void aNonProducerOnAGenesisFallbackIsNotRefusedWhenThePropertyIsOn() throws Exception {
    Path genesis = genesis(false);
    System.setProperty(ParamScheduleAuthority.REFUSE_PROPERTY, "true");
    boot(args(genesis, false), Wired.class);
  }

  // ----- fixtures --------------------------------------------------------------------------

  private record Captured(String out, String err) {}

  private Captured boot(String[] args, Class<? extends Throwable> expected) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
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
                      args,
                      new BootHooks() {
                        @Override
                        public void onStage(String stage) {
                          stages.add(stage);
                        }

                        @Override
                        public void onWired(BootProbe probe) {
                          throw new Wired();
                        }
                      }));
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    assertTrue(
        expected.isInstance(thrown),
        "expected " + expected.getSimpleName() + " but got " + thrown + "; stages " + stages
            + "\nstdout:\n" + out + "\nstderr:\n" + err);
    return new Captured(out.toString(), err.toString());
  }

  private String[] args(Path genesis, boolean producer) {
    List<String> a =
        new ArrayList<>(
            List.of(
                "--network",
                "leios",
                "--db-dir",
                dir.resolve("db").toString(),
                "--socket",
                dir.resolve("node.socket").toString(),
                "--shelley-genesis",
                genesis.toString(),
                "--peers",
                "127.0.0.1:3001",
                "--leios"));
    if (producer) {
      a.add("--producer");
    }
    return a.toArray(String[]::new);
  }

  private Path genesis(boolean withConway) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        ParamRestoreBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    W36LeiosSibling.writeBeside(genesis);
    if (withConway) {
      Files.writeString(
          genesis.resolveSibling("conway-genesis.json"),
          """
          {
            "poolVotingThresholds": {
              "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
              "hardForkInitiation": 0, "ppSecurityGroup": 0
            },
            "dRepVotingThresholds": {
              "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
              "updateToConstitution": 0, "hardForkInitiation": 0, "ppNetworkGroup": 0,
              "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 1,
              "treasuryWithdrawal": 0
            },
            "committeeMinSize": 1,
            "committeeMaxTermLength": 1000,
            "govActionLifetime": 100,
            "govActionDeposit": 100000000000,
            "dRepDeposit": 2000000,
            "dRepActivity": 100,
            "committee": {
              "members": { "keyHash-%s": 1000 },
              "threshold": { "numerator": 1, "denominator": 1 }
            }
          }
          """
              .formatted("c0".repeat(28)));
    }
    return genesis;
  }

  private static String lineWith(String text, String needle) {
    return text.lines()
        .filter(l -> l.contains(needle))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line with '" + needle + "' in:\n" + text));
  }
}
