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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * The era-unknown entry {@link ConwayTx#decodeTransaction(byte[])} serves the Leios EB folds on a
 * Dijkstra tip, so its {@code hard_fork_initiation} bound is the widest era's: major 13. Upstream
 * decodes a Dijkstra transaction with {@code decodeProtVer @era}, bound {@code succ (ProtVerHigh
 * DijkstraEra)} = 13 ({@code BaseTypes.hs:253-263}, {@code Procedures.hs:940/:956}, {@code
 * Era.hs:140-141}, the same at {@code d93c6546}). Applying the Conway bound (12) there dropped a
 * transaction the Dijkstra verdict accepts. A caller that knows the era is Conway keeps 12; major
 * 14 is refused at every entry.
 *
 * <p>Per caller: the sigma fold ({@code LedgerStateTracker}), the UTxO fold ({@code
 * UtxoBlockDiff}), {@code LeiosEbTx}, {@code MempoolPruneBlockSink} and the projections call the
 * era-unknown entry and get 13; {@code decodeTransaction(tx, major)} (mempool) passes the tip's
 * major; {@code decodeConwayTransaction} is Conway by construction (12).
 */
final class EraUnknownHardForkBoundTest {

  private static final String W = "conway:gov_action/invalid-zap-1/00002-2ebb7c16923b8bf0";

  private static byte[] tx(long major) {
    byte[] p = proposal(cat(hex("8301f682"), uint(major), uint(0)), GOOD_ANCHOR);
    return txOf(bodyPair("fork " + major, W, p, p).ok());
  }

  @Test
  void theEraUnknownEntryAcceptsMajorThirteen() {
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(tx(13)));
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(tx(12)));
  }

  @Test
  void majorFourteenIsRefusedAtEveryEntry() {
    byte[] t = tx(14);
    assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeTransaction(t));
    assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeTransaction(t, 12));
    assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeTransaction(t, 11));
    assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeConwayTransaction(t));
  }

  @Test
  void theEntriesThatKnowTheEraKeepItsBound() {
    byte[] t = tx(13);
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(t, 12));
    // T1 (pinned conway-1.22.1.0, Binary/Version.hs:63): major 13 is valid at every decoder version
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(t, 11));
    assertDoesNotThrow(() -> ConwayTx.decodeConwayTransaction(t));
  }
}
