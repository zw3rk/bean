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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Crypto-review follow-up to L-POPDST / D-POP: the proof-of-possession verifier must fail at BOOT,
 * not on the first tag-19 certificate. A bad {@code -Dcardano.bean.leios.pop.dst} makes {@code
 * LeiosPopDst.forPrototype} throw {@code IllegalArgumentException}, and a missing BLS backend
 * throws {@code IllegalStateException}; raised inside {@code applyBlockTransaction} neither is a
 * {@code ValidationException}, which is all {@code BlockValidator} catches. So {@link
 * LeiosPopVerifier#installProcessWide()} resolves the tag, round-trips a proof through the backend,
 * and returns the resolved tag for the boot line.
 */
final class Regression_lpopdst_boot_fails_fast {

  private String savedOverride;

  @BeforeEach
  void save() {
    savedOverride = System.getProperty(BlsVote.POP_DST_PROPERTY);
  }

  @AfterEach
  void restore() {
    if (savedOverride == null) {
      System.clearProperty(BlsVote.POP_DST_PROPERTY);
    } else {
      System.setProperty(BlsVote.POP_DST_PROPERTY, savedOverride);
    }
    LeiosPrototype.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  @Test
  void aBadOverrideFailsTheInstallAtBoot() {
    System.setProperty(BlsVote.POP_DST_PROPERTY, "bogus");
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertThrows(IllegalArgumentException.class, LeiosPopVerifier::installProcessWide);
  }

  @Test
  void theInstallReturnsTheGenerationsTagAndLeavesAVerifierInstalled() {
    System.clearProperty(BlsVote.POP_DST_PROPERTY);
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertSame(BlsVote.PopDst.POP_SUITE, LeiosPopVerifier.installProcessWide());
    assertNotNull(LeiosKeyRegistrationRule.installed());
  }

  @Test
  void w35ResolvesTheSigningTag() {
    System.clearProperty(BlsVote.POP_DST_PROPERTY);
    LeiosPrototype.arm(LeiosPrototype.NONE);
    assertSame(BlsVote.PopDst.SIGNING_SUITE, LeiosPopVerifier.installProcessWide());
  }
}
