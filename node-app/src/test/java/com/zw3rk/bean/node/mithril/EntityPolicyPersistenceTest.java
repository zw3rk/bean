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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link EntityPolicy}'s persisted state (plan {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §8 item 7: "The policy state
 * (disabled flags, consecutive counts) is persisted beside the ledger under {@code <db>/mithril}").
 * Previously the {@code disabled}/{@code consecutive500}/{@code cleanShadowMatches} state lived
 * only in process memory (documented as an explicit, open S2 wiring decision in round 2) — a
 * restart silently lifted any auto-disable, and reset every counter, even though the underlying
 * condition (a builder computing the wrong message, or the aggregator returning 500s) might still
 * hold.
 */
final class EntityPolicyPersistenceTest {

  @TempDir Path tmp;

  private Path policyDir() {
    return tmp.resolve("mithril").resolve("policy");
  }

  private BeaconLedger ledger() {
    return new FileBeaconLedger(tmp.resolve("mithril").resolve("ledger"));
  }

  @Test
  void aFreshPolicyDirStartsWithEveryEntityEnabled() {
    EntityPolicy policy = new EntityPolicy(ledger(), policyDir());
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      assertTrue(policy.isEnabled(kind), kind + " must start enabled against a fresh policy dir");
    }
  }

  @Test
  void aManualDisableSurvivesRestartWithItsOriginAndReasonIntact() {
    BeaconLedger ledger = ledger();
    Path dir = policyDir();
    {
      EntityPolicy first = new EntityPolicy(ledger, dir);
      first.disable(SignedEntityKind.CARDANO_DATABASE, "operator: investigating a builder bug");
    }
    // A brand-new instance over the same policy directory -- simulating a node restart.
    EntityPolicy reopened = new EntityPolicy(ledger, dir);
    assertFalse(
        reopened.isEnabled(SignedEntityKind.CARDANO_DATABASE),
        "a MANUAL disable must survive a restart");
    assertEquals(
        EntityPolicy.DisableOrigin.MANUAL,
        reopened.disableOrigin(SignedEntityKind.CARDANO_DATABASE).orElseThrow());
    assertEquals(
        "operator: investigating a builder bug",
        reopened.disabledReason(SignedEntityKind.CARDANO_DATABASE).orElseThrow());
    // And the MANUAL-only-lifted-manually contract (plan §8 item 7) survives the restart too.
    for (int i = 0; i < 10; i++) {
      reopened.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MATCH);
    }
    assertFalse(
        reopened.isEnabled(SignedEntityKind.CARDANO_DATABASE),
        "a reloaded MANUAL disable must still resist N clean shadow matches");
  }

  @Test
  void aManualDisableOriginSurvivesAShadowMismatchAndARestart() {
    // Supervisor review (this round, optional #3): combines the MANUAL-origin-is-sticky fix in
    // EntityPolicyTest with persistence -- a MANUAL disable that later receives a shadow MISMATCH
    // must still read MANUAL (not AUTOMATIC) after a restart through this same policyDir
    // constructor, so a reopened policy still refuses to auto-re-enable it on clean matches.
    BeaconLedger ledger = ledger();
    Path dir = policyDir();
    SignedEntityKind kind = SignedEntityKind.CARDANO_DATABASE;
    {
      EntityPolicy first = new EntityPolicy(ledger, dir);
      first.disable(kind, "operator: investigating a suspected builder bug");
      first.onShadowResult(kind, ShadowComparator.Verdict.MISMATCH);
      assertEquals(
          EntityPolicy.DisableOrigin.MANUAL,
          first.disableOrigin(kind).orElseThrow(),
          "the MISMATCH must not downgrade MANUAL before the restart either");
    }
    EntityPolicy reopened = new EntityPolicy(ledger, dir);
    assertFalse(reopened.isEnabled(kind), "the disable must survive the restart");
    assertEquals(
        EntityPolicy.DisableOrigin.MANUAL,
        reopened.disableOrigin(kind).orElseThrow(),
        "the MANUAL origin, not AUTOMATIC, must survive the restart");
    for (int i = 0; i < 10; i++) {
      reopened.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    }
    assertFalse(
        reopened.isEnabled(kind),
        "a reloaded MANUAL-origin disable must still resist N clean shadow matches");
  }

  @Test
  void theConsecutiveFiveHundredCounterSurvivesRestartSoASplitPairStillDisables() {
    // Plan §8 item 7 "consecutive counts" (not just the disabled flag): one HTTP 500 recorded, then
    // a restart, then a SECOND HTTP 500 on the reopened instance must still disable -- proving the
    // count of 1 was not silently reset to 0 by the restart.
    BeaconLedger ledger = ledger();
    Path dir = policyDir();
    {
      EntityPolicy first = new EntityPolicy(ledger, dir);
      first.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
      assertTrue(policyEnabledFreshRead(first, SignedEntityKind.CARDANO_TRANSACTIONS));
    }
    EntityPolicy reopened = new EntityPolicy(ledger, dir);
    assertTrue(
        reopened.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS),
        "1 of 2 required consecutive 500s must not disable yet, even across a restart");
    reopened.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    assertFalse(
        reopened.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS),
        "the 2nd consecutive 500, on the REOPENED instance, must disable -- the 1st must have"
            + " survived the restart as a live count, not been silently reset to 0");
  }

  private static boolean policyEnabledFreshRead(EntityPolicy policy, SignedEntityKind kind) {
    return policy.isEnabled(kind);
  }

  @Test
  void anAutomaticDisableReenabledByCleanMatchesPersistsTheReenablementToo() {
    BeaconLedger ledger = ledger();
    Path dir = policyDir();
    {
      EntityPolicy first = new EntityPolicy(ledger, Clock.systemUTC(), a -> 30, 1, dir);
      first.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
      assertFalse(first.isEnabled(SignedEntityKind.CARDANO_DATABASE));
      first.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MATCH);
      assertTrue(first.isEnabled(SignedEntityKind.CARDANO_DATABASE), "1 of 1 required match");
    }
    EntityPolicy reopened = new EntityPolicy(ledger, Clock.systemUTC(), a -> 30, 1, dir);
    assertTrue(
        reopened.isEnabled(SignedEntityKind.CARDANO_DATABASE),
        "the auto-re-enablement itself must also survive the restart, not just the disable");
  }

  @Test
  void aTamperedFileThatMarksMsdDisabledIsIgnoredOnLoad() throws Exception {
    // Defence in depth for plan §2 decision 5 / §2.5 "MSD and forging are never affected": even if
    // the persisted file somehow carries a disabled MSD row (a hand edit, a future bug elsewhere, a
    // bit flip), loading it must never let MSD come up disabled -- the in-memory guard in
    // disableInternal only protects the WRITE path; this protects the READ (load) path too.
    BeaconLedger ledger = ledger();
    Path dir = policyDir();
    Files.createDirectories(dir);
    {
      // Prime a real file in the real format via a legitimate disable of a DIFFERENT entity first,
      // so the on-disk format is exactly what this class itself writes...
      EntityPolicy seed = new EntityPolicy(ledger, dir);
      seed.disable(SignedEntityKind.CARDANO_TRANSACTIONS, "unrelated");
    }
    // ...then hand-tamper the MSD row's "disabled" field in the resulting file.
    Path stateFile = dir.resolve("state.log");
    String content = Files.readString(stateFile);
    String tampered =
        content.replace("MithrilStakeDistribution false", "MithrilStakeDistribution true");
    assertTrue(!content.equals(tampered), "test setup: the replace must actually find the MSD row");
    Files.write(stateFile, tampered.getBytes(java.nio.charset.StandardCharsets.UTF_8));

    EntityPolicy reloaded = new EntityPolicy(ledger, dir);
    assertTrue(
        reloaded.isEnabled(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION),
        "a tampered/corrupt persisted row must never bring MSD up disabled");
  }
}
