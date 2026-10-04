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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.ALREADY_SIGNED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.CARDANO_TRANSACTIONS_DISABLED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.ENTITY_NOT_ADVERTISED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.ERROR;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.NO_OPEN_MESSAGE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SHADOW_ONLY;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.node.mithril.MithrilMetrics.ResponseBucket;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End to end through the real {@link MithrilEntityRuntime}, real {@link FileBeaconLedger} and
 * {@link EntityPolicy}, real signing crypto and a scripted fake aggregator: the 201/202/410/400/500
 * paths, auto-disable and re-enable, manual disable, SHADOW, restart with the persisted ledger, one
 * POST per run in enum order, the CSD guard, allowed types per epoch, and per-kind isolation.
 */
final class MithrilEntityRuntimeEndToEndTest {

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;
  private static final MithrilEntityFlags CTX_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);
  private static final MithrilEntityFlags CTX_SHADOW =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SHADOW);

  @TempDir Path dir;

  @Test
  void created201IsRecordedAndNeverResent() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);

    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size());
    assertTrue(h.aggregator.posts.get(0).contains("14022599"), "the CTx beacon is on the wire");
    assertEquals(1, h.metrics.responseCount(CTX, ResponseBucket.ACCEPTED_201));

    assertEquals(ALREADY_SIGNED, p.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size(), "a handled beacon is never posted twice");
  }

  @Test
  void queued202IsTerminalForTheBeaconAndHoldsADifferentOneUntilTheWindowPasses()
      throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    var ctx = h.ctx(14_022_599);
    h.aggregator.postStatuses.add(202);
    var p = h.runtime(CTX_SIGN);

    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(1, h.metrics.responseCount(CTX, ResponseBucket.QUEUED_202));

    ctx.beacon = () -> java.util.Optional.of(new Beacon.CardanoTransactions(700, 14_022_629));
    assertEquals(NO_OPEN_MESSAGE, p.runtime().run(true), "M7: the queued beacon is still buffered");
    assertEquals(1, h.aggregator.posts.size());
    assertEquals(1L, p.runtime().counters().get("m7_held_CardanoTransactions"));

    h.nanos[0] += java.time.Duration.ofMinutes(11).toNanos();
    assertEquals(SIGNED, p.runtime().run(true), "past the open window the next beacon goes out");
    assertEquals(2, h.aggregator.posts.size());
    assertEquals(1L, p.runtime().counters().get("m7_window_expired_CardanoTransactions"));
  }

  @Test
  void aQueuedBeaconThatSealsReleasesTheNextOne() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    var ctx = h.ctx(14_022_599);
    h.aggregator.postStatuses.add(202);
    var p = h.runtime(CTX_SIGN);
    assertEquals(SIGNED, p.runtime().run(true));

    ctx.beacon = () -> java.util.Optional.of(new Beacon.CardanoTransactions(700, 14_022_629));
    h.aggregator
        .artifacts
        .computeIfAbsent(CTX, k -> new java.util.ArrayList<>())
        .add(
            new SignerAggregatorClient.ArtifactEntry(
                new Beacon.CardanoTransactions(700, 14_022_599), "sealed"));
    h.nanos[0] += java.time.Duration.ofMinutes(1).toNanos();
    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(2, h.aggregator.posts.size());
  }

  @Test
  void gone410IsAnAlreadyCertifiedTerminalNotAFailure() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.postStatuses.add(410);
    var p = h.runtime(CTX_SIGN);

    assertEquals(ALREADY_SIGNED, p.runtime().run(true));
    assertEquals(1, h.metrics.responseCount(CTX, ResponseBucket.ALREADY_CERTIFIED_410));
    assertEquals(ALREADY_SIGNED, p.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size(), "410 is terminal: no identical retry");
    assertTrue(p.policy().isEnabled(CTX));
  }

  @Test
  void badRequest400IsTerminal() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.postStatuses.add(400);
    var p = h.runtime(CTX_SIGN);

    assertEquals(ALREADY_SIGNED, p.runtime().run(true));
    assertEquals(ALREADY_SIGNED, p.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size());
    assertEquals(1, h.metrics.responseCount(CTX, ResponseBucket.BAD_REQUEST_400));
    assertTrue(p.policy().isEnabled(CTX));
  }

  @Test
  void twoConsecutive500sAutoDisableTheKindAndNothingMoreIsPosted() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.postStatuses.addAll(List.of(500, 500, 500));
    var p = h.runtime(CTX_SIGN);

    assertEquals(ERROR, p.runtime().run(true));
    assertEquals(
        NO_OPEN_MESSAGE, p.runtime().run(true), "inside the 5 s backoff nothing is posted");
    h.policyClock.advanceSeconds(10);
    assertEquals(ERROR, p.runtime().run(true));
    assertFalse(p.policy().isEnabled(CTX), "the second consecutive 500 disables the kind");
    h.policyClock.advanceSeconds(60);
    assertEquals(CARDANO_TRANSACTIONS_DISABLED, p.runtime().run(true));
    assertEquals(2, h.aggregator.posts.size());
    assertEquals(2, h.metrics.responseCount(CTX, ResponseBucket.SERVER_ERROR_5XX));
  }

  @Test
  void anAutomaticDisableLiftsAfterThreeCleanShadowMatches() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.postStatuses.addAll(List.of(500, 500));
    var p = h.runtime(CTX_SIGN);
    p.runtime().run(true);
    h.policyClock.advanceSeconds(10);
    p.runtime().run(true);
    assertFalse(p.policy().isEnabled(CTX));

    for (int i = 0; i < 3; i++) {
      h.sealedCtx(14_022_000 + 30L * i, "cert" + i);
      h.nanos[0] += MithrilEntityRuntime.ARTIFACT_POLL_NANOS;
      assertEquals(CARDANO_TRANSACTIONS_DISABLED, p.runtime().run(true));
      assertEquals(i == 2, p.policy().isEnabled(CTX), "enabled exactly at the third match");
    }
    assertEquals(
        3, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MATCH), "three clean matches");
    assertEquals(2, h.aggregator.posts.size(), "shadowing posts nothing");
  }

  @Test
  void aManualDisableStaysDisabledThroughCleanMatches() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(CTX_SIGN);
    p.policy().disable(CTX, "operator");

    for (int i = 0; i < 4; i++) {
      h.sealedCtx(14_022_000 + 30L * i, "cert" + i);
      h.nanos[0] += MithrilEntityRuntime.ARTIFACT_POLL_NANOS;
      assertEquals(CARDANO_TRANSACTIONS_DISABLED, p.runtime().run(true));
    }
    assertFalse(p.policy().isEnabled(CTX), "only a manual enable lifts a manual disable");
    assertEquals(0, h.aggregator.posts.size());
  }

  @Test
  void shadowModeComparesAndNeverPosts() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.sealedCtx(14_022_000, "certA");
    var p = h.runtime(CTX_SHADOW);

    assertEquals(SHADOW_ONLY, p.runtime().run(true));
    assertEquals(1, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MATCH));
    h.nanos[0] += MithrilEntityRuntime.ARTIFACT_POLL_NANOS;
    p.runtime().run(true);
    assertEquals(0, h.aggregator.posts.size(), "SHADOW never submits a signature");
    assertEquals(1, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MATCH), "each sealed once");
  }

  @Test
  void aShadowMismatchDisablesTheKind() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    var ctx = h.ctx(14_022_599);
    ctx.partsFor = b -> EntityRuntimeHarness.ctxParts(1); // bean computes a different message
    h.sealedCtx(14_022_000, "certA");
    var p = h.runtime(CTX_SHADOW);

    p.runtime().run(true);
    assertEquals(1, h.metrics.shadowCount(CTX, ShadowComparator.Verdict.MISMATCH));
    assertFalse(p.policy().isEnabled(CTX));
  }

  @Test
  void aRestartWithThePersistedLedgerNeverPostsTheSameBeaconAgain() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    assertEquals(SIGNED, h.runtime(CTX_SIGN).runtime().run(true));
    assertEquals(1, h.aggregator.posts.size());

    // A new process: new ledger, policy and runtime over the same directory.
    var restarted = h.runtime(CTX_SIGN);
    assertEquals(ALREADY_SIGNED, restarted.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size(), "no duplicate POST after a restart");
  }

  @Test
  void aRestartedPolicyKeepsAnAutoDisable() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.postStatuses.addAll(List.of(500, 500));
    var p = h.runtime(CTX_SIGN);
    p.runtime().run(true);
    h.policyClock.advanceSeconds(10);
    p.runtime().run(true);

    var restarted = h.runtime(CTX_SIGN);
    assertFalse(restarted.policy().isEnabled(CTX));
    assertEquals(CARDANO_TRANSACTIONS_DISABLED, restarted.runtime().run(true));
  }

  @Test
  void atMostOneSignatureIsPostedPerRunInEnumOrder() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.csd();
    h.ctx(14_022_599);
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.OFF, Mode.SIGN));

    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size());
    assertTrue(h.aggregator.posts.get(0).contains("CardanoStakeDistribution"), "CSD precedes CTx");
    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(2, h.aggregator.posts.size());
    assertTrue(h.aggregator.posts.get(1).contains("CardanoTransactions"));
  }

  @Test
  void everyNewEntityOffTouchesNothing() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.OFF));

    assertEquals(NO_OPEN_MESSAGE, p.runtime().run(true));
    assertEquals(0, h.aggregator.calls, "no aggregator call, no post");
  }

  @Test
  void csdWaitsForTheBoundaryGuardThenSigns() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.csd();
    h.csdGuardOpen = false;
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.OFF, Mode.OFF));

    assertEquals(CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE, p.runtime().run(true));
    assertEquals(0, h.aggregator.posts.size());
    assertEquals(
        0,
        p.ledger().attempts(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, "x"),
        "no attempt burned");
    h.csdGuardOpen = true;
    assertEquals(SIGNED, p.runtime().run(true));
  }

  @Test
  void allowedTypesComeFromTheProtocolConfigurationAndUnknownFailsClosed() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.allowed = List.of("MithrilStakeDistribution");
    var p = h.runtime(CTX_SIGN);
    assertEquals(ENTITY_NOT_ADVERTISED, p.runtime().run(true));
    assertEquals(0, h.aggregator.posts.size());

    EntityRuntimeHarness unknown = new EntityRuntimeHarness(dir.resolve("u"));
    unknown.ctx(14_022_599);
    unknown.aggregator.configurationKnown = false;
    assertEquals(CARDANO_TRANSACTIONS_UNAVAILABLE, unknown.runtime(CTX_SIGN).runtime().run(true));
    assertEquals(0, unknown.aggregator.posts.size());
  }

  @Test
  void aKindThatThrowsNeverBlocksTheNextKind() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.csd().throwFromBeacon = new IllegalStateException("boom");
    h.ctx(14_022_599);
    var p = h.runtime(new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.OFF, Mode.SIGN));

    assertEquals(SIGNED, p.runtime().run(true), "CTx still signs after CSD threw");
    assertEquals(1L, p.runtime().counters().get("kind_errors_CardanoStakeDistribution"));
  }
}
