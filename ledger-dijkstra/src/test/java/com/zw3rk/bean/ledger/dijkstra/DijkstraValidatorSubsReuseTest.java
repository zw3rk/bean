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

package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyWithSubTransactions;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.mutableUtxo;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T141: phase 1 reuses the sub-transaction list admission already decoded instead of re-decoding
 * the sub hierarchy. Admission's {@code decode} seeds the shared {@link
 * DijkstraPhase2.WitnessCache} with the list {@code DijkstraTxLevels} decoded; {@link
 * DijkstraLedgerValidator#validate} takes that list and judges the identical hierarchy.
 */
final class DijkstraValidatorSubsReuseTest {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /** A parent with two independent sub-transactions, each spending a distinct original UTxO. */
  private static byte[] hierarchicalTx() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subInA = filled(32, 0xB2);
    byte[] subInB = filled(32, 0xC3);
    byte[] subABody = subTransactionBody(subInA, 0, ADDRESS, 400_000);
    byte[] subA = tx3(subABody, vkeyWitnessSet(vkey(), bodyId(subABody)));
    byte[] subBBody = subTransactionBody(subInB, 0, ADDRESS, 600_000);
    byte[] subB = tx3(subBBody, vkeyWitnessSet(vkey(), bodyId(subBBody)));
    byte[] rawBody =
        bodyWithSubTransactions(parentIn, 0, ADDRESS, 700_000, 300_000, List.of(subA, subB));
    return tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = mutableUtxo();
    utxo.put(
        new Transaction.Input(filled(32, 0xA1), 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(filled(32, 0xB2), 0),
        new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(filled(32, 0xC3), 0),
        new UtxoEntry(600_000, payCred(), MultiAsset.EMPTY));
    return utxo;
  }

  @Test
  void validateReusesTheAdmissionDecodedSubs() {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(hierarchicalTx());
    // The single admission-style decode, seeded into the shared cache: every later pass over
    // this transaction resolves the same list instance instead of decoding again.
    List<SubTransaction> subs = decoded.body().subTransactionsDecoded().orElseThrow();
    DijkstraPhase2.WitnessCache cache = new DijkstraPhase2.WitnessCache();
    cache.seedSubs(decoded.body(), subs);
    List<SubTransaction> cached = cache.subs(decoded.body());
    assertSame(cached, cache.subs(decoded.body()));
    for (int i = 0; i < subs.size(); i++) {
      assertSame(subs.get(i), cached.get(i));
    }
    // The seeded list drives phase 1 to the same verdict as the re-decoding path.
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    DijkstraLedgerValidator redecoding = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> redecoding.validate(decoded));
    DijkstraLedgerValidator reusing = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(
        () -> reusing.validate(decoded, -1L, decoded.valid(), cache.subs(decoded.body())));
  }
}
