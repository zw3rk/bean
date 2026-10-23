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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.HeaderValidator.LeiosHeaderFailure;
import com.zw3rk.bean.consensus.HeaderValidator.LeiosHeaderVerdict;
import com.zw3rk.bean.consensus.HeaderValidator.LeiosPredecessor;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W42-4b. Port of {@code prop_crossingEpochMakesAnnouncementUncertifiable} (ouroboros-consensus
 * {@code 840e789b}, {@code Test/Consensus/Protocol/Praos2.hs}, epoch size 5). Ticking into a new
 * epoch clears the announcement ({@code PolyPraos.hs:584-585}), so a certificate of the previous
 * epoch's announcement is {@code LeiosCertWithoutAnnouncement}. A certificate that stays inside the
 * epoch is accepted. With W42 unarmed the same crossing is still accepted.
 */
final class HeaderValidatorW42EpochCertTest {

  /** Epoch length from the upstream property. */
  private static final long EPOCH = 5;

  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  /** Gap 1, so a one-slot step is old enough and the crossing is not {@code LeiosCertTooYoung}. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 1, 1);

  @AfterEach
  void restore() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @Test
  void aSameEpochCertificateIsAccepted() {
    armW42();
    LeiosHeaderVerdict verdict = check(3, 4);
    assertNull(verdict.failure(), verdict.detail());
  }

  @Test
  void aCertificateCrossingTheEpochIsCertWithoutAnnouncement() {
    armW42();
    LeiosHeaderVerdict verdict = check(4, 5);
    assertEquals(LeiosHeaderFailure.CERT_WITHOUT_ANNOUNCEMENT, verdict.failure(), verdict.detail());
    assertTrue(verdict.detail().contains("epoch 0"), verdict.detail());
    assertTrue(verdict.detail().contains("epoch 1"), verdict.detail());
  }

  /** The W41 header rule, with the epoch map plumbed, still certifies across the boundary. */
  @Test
  void anUnarmedNodeAcceptsTheSameCrossing() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    LeiosHeaderVerdict verdict = check(4, 5);
    assertNull(verdict.failure(), verdict.detail());
  }

  private static void armW42() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
  }

  /** Predecessor announced at {@code announcedSlot}; the header at {@code headerSlot} certifies. */
  private static LeiosHeaderVerdict check(long announcedSlot, long headerSlot) {
    BlockHeader header =
        BlockHeader.decodeDijkstra(
            Regression_lf4_w41_leios_header_checks.dijkstraHeaderBytes(headerSlot, true, null));
    return HeaderValidator.leiosHeaderChecks(
        header, LeiosPredecessor.after(announcedSlot, true), slot -> PARAMS, EPOCH_OF);
  }
}
