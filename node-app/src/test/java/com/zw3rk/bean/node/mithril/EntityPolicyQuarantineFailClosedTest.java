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

import com.zw3rk.bean.node.mithril.EntityPolicy.DisableOrigin;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: a corrupt {@code state.log} must not re-enable a disabled kind. The quarantine cannot know
 * which kinds the operator or a fault had disabled, so it keeps every non-MSD kind disabled until
 * the operator re-enables it ({@code cardano.bean.mithril.<entity>.reenable=true}); MSD cannot be
 * disabled.
 */
final class EntityPolicyQuarantineFailClosedTest {

  @TempDir Path tmp;

  private Path corruptPolicyDir() throws IOException {
    Path dir = tmp.resolve("policy");
    Files.createDirectories(dir);
    Files.write(
        dir.resolve("state.log"),
        (SignedEntityKind.CARDANO_DATABASE.wireTag() + " true MANUAL 0 0 \nnot a row\n")
            .getBytes(StandardCharsets.UTF_8));
    return dir;
  }

  private EntityPolicy open(Path dir) {
    return new EntityPolicy(new FileBeaconLedger(tmp.resolve("ledger")), dir);
  }

  @Test
  void aCorruptFileStartsEveryNonMsdKindDisabledByFault() throws IOException {
    EntityPolicy policy = open(corruptPolicyDir());

    for (SignedEntityKind kind : SignedEntityKind.values()) {
      if (kind == SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION) {
        assertTrue(policy.isEnabled(kind), "MSD cannot be disabled");
      } else {
        assertFalse(policy.isEnabled(kind), kind + " stays off until the operator re-enables it");
        assertEquals(Optional.of(DisableOrigin.MANUAL), policy.disableOrigin(kind));
        assertTrue(policy.disabledReason(kind).orElseThrow().contains("corrupt"), kind.name());
      }
    }
  }

  @Test
  void theConservativeDisableSurvivesTheNextRestartAndCleanMatchesNeverLiftIt() throws IOException {
    Path dir = corruptPolicyDir();
    open(dir);

    EntityPolicy restarted = open(dir);

    SignedEntityKind ctx = SignedEntityKind.CARDANO_TRANSACTIONS;
    assertFalse(restarted.isEnabled(ctx), "persisted: a second boot does not find an empty policy");
    for (int i = 0; i < 10; i++) {
      restarted.onShadowResult(ctx, ShadowComparator.Verdict.MATCH);
    }
    assertFalse(restarted.isEnabled(ctx), "clean shadow matches do not lift a fault disable");
    assertTrue(restarted.reenableAtBoot(ctx).isPresent());
    assertTrue(open(dir).isEnabled(ctx), "the operator's re-enable is persisted");
  }

  private Path policyDirWithRow(String flag) throws IOException {
    Path dir = tmp.resolve("policy-" + flag);
    Files.createDirectories(dir);
    Files.write(
        dir.resolve("state.log"),
        (SignedEntityKind.CARDANO_DATABASE.wireTag() + " " + flag + " NONE 0 0 \n")
            .getBytes(StandardCharsets.UTF_8));
    return dir;
  }

  // AD57 (-/regression): a corrupted disabled flag quarantines fail-closed, not silently enabled.
  @Test
  void ad57CorruptedDisabledFlagFailsClosed() throws IOException {
    EntityPolicy policy = open(policyDirWithRow("trud"));
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    assertTrue(policy.disabledReason(SignedEntityKind.CARDANO_DATABASE).orElseThrow().contains("corrupt"));
  }

  // AD57 (+): the exact tokens are still read.
  @Test
  void ad57ExactFlagTokensAreAccepted() throws IOException {
    EntityPolicy off = open(policyDirWithRow("true"));
    // "true" in this column is the persisted disabled flag; a clean row is not quarantined.
    assertFalse(off.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    EntityPolicy on = open(policyDirWithRow("false"));
    assertTrue(on.isEnabled(SignedEntityKind.CARDANO_DATABASE));
  }
}
