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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P36 — the from-genesis replay folded a valid, non-hierarchy transaction's inputs, outputs and fee
 * but never its treasury donation (body key 22), so the donated lovelace was in neither stake nor
 * treasury. Rule: a phase-2-valid transaction adds {@code treasuryDonationTxBodyL} to {@code
 * utxosDonation} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:216-223} at
 * a8202cd7f3; {@code Rules/Utxos.hs:285} in conway-1.22.1.0), which the epoch boundary moves into
 * the treasury. The live tracker already accrues it on this branch.
 */
final class Regression_p36_staking_replay_accrues_conway_donation {

  private static final byte[] INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] ADDRESS = DijkstraSubTxWire.baseAddress(0x11, 0x71);
  private static final long FEE = 200_000L;
  private static final long DONATION = 750_000L;

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] block(boolean withDonation) {
    Map<Integer, byte[]> fields = new java.util.TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)));
    fields.put(2, uint(FEE));
    if (withDonation) {
      fields.put(22, uint(DONATION));
    }
    return DijkstraSubTxWire.dijkstraRankingBlock(100L, List.of(DijkstraSubTxWire.body(fields)));
  }

  private static LedgerState replay(boolean withDonation) {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(0, 0, 0));
    ls.seedUtxo(new Transaction.Input(INPUT, 0), ADDRESS, 3_000_000);
    MultiEraStakingReplay.applyBlock(
        ls,
        block(withDonation),
        MultiEraStakingReplay.CommitteeAuthSink.IGNORE,
        TxLevelProjection.CONWAY);
    assertTrue(ls.sigmaFoldCensus().clean(), ls.sigmaFoldCensus().statusLine());
    return ls;
  }

  /** Red before the fix: the donation never reached the pending pot. */
  @Test
  void aConwayTransactionsTreasuryDonationAccruesToThePendingPot() {
    LedgerState ls = replay(true);
    assertEquals(DONATION, ls.pendingTreasuryDonation());
    assertEquals(FEE, ls.pots().orElseThrow().fees(), "the fee is unchanged by the donation");
  }

  /** The neighbour: no key 22, nothing accrues. */
  @Test
  void aTransactionWithoutADonationAccruesNone() {
    LedgerState ls = replay(false);
    assertEquals(0L, ls.pendingTreasuryDonation());
    assertEquals(FEE, ls.pots().orElseThrow().fees());
  }
}
