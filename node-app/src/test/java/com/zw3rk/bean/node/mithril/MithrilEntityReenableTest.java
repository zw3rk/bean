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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: the one-shot boot property {@code cardano.bean.mithril.<entity>.reenable=true} clears that
 * entity's persisted disable at wiring (any origin), and nothing else does: a restart without it
 * keeps the disable (plan section 11 S2e item 1).
 */
final class MithrilEntityReenableTest {

  @TempDir Path dir;

  private static final SignedEntityKind CSD = SignedEntityKind.CARDANO_STAKE_DISTRIBUTION;
  private static final SignedEntityKind CDB = SignedEntityKind.CARDANO_DATABASE;
  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;
  private static final SignedEntityKind MSD = SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;

  private Path mithril() {
    return dir.resolve("mithril");
  }

  /** CDB manual, CSD automatic (shadow mismatch), CTX manual: all persisted by one policy. */
  private void persistThreeDisables() {
    EntityPolicy p =
        new EntityPolicy(
            new FileBeaconLedger(mithril().resolve("ledger")), mithril().resolve("policy"));
    p.disable(CDB, "operator said so");
    p.onShadowResult(CSD, ShadowComparator.Verdict.MISMATCH);
    p.disable(CTX, "Throwable in entity code: java.lang.IllegalStateException");
  }

  /** Boots the wiring (CSD shadow makes it build) with {@code props} and returns the policy. */
  private EntityPolicy bootAndReopen(Map<String, String> props) {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    MithrilEntityFlags flags = new MithrilEntityFlags(Mode.SIGN, Mode.SHADOW, Mode.OFF, Mode.OFF);
    Optional<MithrilEntityRuntime> built =
        MithrilEntityWiring.build(
            new MithrilEntityWiring.Inputs(
                flags,
                h.aggregator,
                new EntityRuntimeHarness.FixedObserver(),
                h.custody,
                h.context(),
                new LotteryParamsSource(new SeedPartsProvider(h.aggregator)),
                e -> true,
                null,
                null,
                null,
                ImmutableChunkInfo.forNetwork("mainnet"),
                764_824_073L,
                mithril(),
                true,
                null),
            props::get);
    assertTrue(built.isPresent());
    built.get().close();
    return new EntityPolicy(
        new FileBeaconLedger(mithril().resolve("ledger")), mithril().resolve("policy"));
  }

  @Test
  void theBootLogsAWarningNamingThePropertyThePreviousOriginAndTheReason() {
    persistThreeDisables();
    PrintStream oldOut = System.out;
    PrintStream oldErr = System.err;
    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
    System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
    try {
      bootAndReopen(Map.of("cardano.bean.mithril.cdb.reenable", "true"));
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }

    // BeanLoggerFinder writes WARNING and ERROR to stderr and INFO to stdout
    String err = errBuf.toString(StandardCharsets.UTF_8);
    String line =
        err.lines()
            .filter(l -> l.contains("cardano.bean.mithril.cdb.reenable=true"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no WARNING line; stderr: " + err));
    assertTrue(line.contains("MANUAL"), line);
    assertTrue(line.contains("operator said so"), line);
    assertTrue(line.contains("cleared"), line);
    assertFalse(
        outBuf.toString(StandardCharsets.UTF_8).contains("reenable=true"), "not logged at INFO");
  }

  @Test
  void aPersistedDisableSurvivesARestartWithoutTheProperty() {
    persistThreeDisables();

    EntityPolicy after = bootAndReopen(Map.of());

    assertFalse(after.isEnabled(CDB), "manual disable is sticky");
    assertFalse(after.isEnabled(CSD), "automatic disable is sticky");
    assertFalse(after.isEnabled(CTX), "fault disable is sticky");
  }

  @Test
  void theOneShotPropertyClearsThatEntitiesDisableOnlyAndPersistsIt() {
    persistThreeDisables();

    EntityPolicy after =
        bootAndReopen(
            Map.of(
                "cardano.bean.mithril.cdb.reenable", "true",
                "cardano.bean.mithril.csd.reenable", " TRUE "));

    assertTrue(after.isEnabled(CDB), "manual disable cleared");
    assertTrue(after.isEnabled(CSD), "automatic disable cleared");
    assertFalse(after.isEnabled(CTX), "an unrelated entity is untouched");
  }

  @Test
  void anyOtherValueDoesNotReenable() {
    persistThreeDisables();

    EntityPolicy after =
        bootAndReopen(
            Map.of(
                "cardano.bean.mithril.cdb.reenable", "yes",
                "cardano.bean.mithril.csd.reenable", "false"));

    assertFalse(after.isEnabled(CDB));
    assertFalse(after.isEnabled(CSD));
  }

  @Test
  void theReturnedTextNamesThePreviousOriginAndReason() {
    EntityPolicy p =
        new EntityPolicy(new FileBeaconLedger(mithril().resolve("l")), mithril().resolve("p"));
    p.disable(CDB, "operator said so");

    String text = p.reenableAtBoot(CDB).orElseThrow();

    assertTrue(text.contains("MANUAL"), text);
    assertTrue(text.contains("operator said so"), text);
    assertTrue(p.isEnabled(CDB));
    assertEquals(Optional.empty(), p.reenableAtBoot(CDB), "nothing left to clear");
    assertEquals(Optional.empty(), p.reenableAtBoot(CTX), "an enabled entity is a no-op");
  }

  @Test
  void msdIsNeverReenabledByTheProperty() {
    assertFalse(
        MithrilEntityFlags.reenableRequested(
            k -> "true", SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION));
    assertTrue(MithrilEntityFlags.reenableRequested(k -> "true", CDB));
    assertEquals("cardano.bean.mithril.ctx.reenable", MithrilEntityFlags.reenablePropertyName(CTX));
    assertEquals(
        Optional.empty(),
        new EntityPolicy(new FileBeaconLedger(mithril().resolve("l2"))).reenableAtBoot(MSD));
  }
}
