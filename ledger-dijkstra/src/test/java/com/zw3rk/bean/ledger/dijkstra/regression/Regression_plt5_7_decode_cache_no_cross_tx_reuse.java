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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * PLT5-7: {@code DijkstraTxAdmission.claims(Mempool.Tx)} must not let one transaction inherit
 * another's decoded form from the thread-local decode cache.
 *
 * <p>On a cache miss the old code preserved {@code cached.decoded()} whenever only the generation
 * matched — so after decoding tx A, {@code claims(txB)} stored tx A's decoded form under tx B's
 * identity, and the subsequent {@code decodeFromTx(txB)} returned A's bytes for B (the identity
 * re-check there passes, because the poisoned entry was just stored under B's own objects). A
 * crafted second transaction could then be judged, priced, and withdrawn-against as the first one.
 * The fix additionally requires {@code rawBody}/{@code rawWitnessSet} identity before reusing a
 * cached decoded form.
 */
final class Regression_plt5_7_decode_cache_no_cross_tx_reuse {

  private static final LeiosPrototype GEN = LeiosPrototype.W42;

  private DijkstraTxAdmission admission;

  @BeforeEach
  void arm() {
    LeiosPrototype.arm(GEN);
    admission = DijkstraTxAdmission.of(GEN);
    admission.clearDecodeCache();
  }

  @AfterEach
  void disarm() {
    admission.clearDecodeCache();
    LeiosPrototype.resetForTesting();
  }

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    byte[] in = inputTxId.clone();
    byte[] addr = address.clone();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(in)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * A witness set whose only novelty is a guarding redeemer ({@code {5: {[6, 0] => [data,
   * [mem, steps]]}}): Conway keys alone, claimed from W41, judged from W42.
   */
  private static byte[] guardingWitnessSet() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2) // [tag, index]
        .writeUInt(6) // guarding
        .writeUInt(0)
        .writeArrayHeader(2) // [data, ex_units]
        .writeUInt(0) // data (plutus_data placeholder)
        .writeArrayHeader(2) // ex_units [mem, steps]
        .writeUInt(1000)
        .writeUInt(2000)
        .toByteArray();
  }

  /** Wrap a body + witness set + nil aux into the 3-element Dijkstra transaction. */
  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWitnessSet) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWitnessSet)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The private decode path every guard/pricing decision funnels through. */
  private static DijkstraTx.DecodedTransaction decodeFromTx(
      DijkstraTxAdmission admission, Mempool.Tx tx) throws Exception {
    Method m =
        DijkstraTxAdmission.class.getDeclaredMethod(
            "decodeFromTx", Mempool.Tx.class, LeiosPrototype.class);
    m.setAccessible(true);
    return (DijkstraTx.DecodedTransaction) m.invoke(admission, tx, GEN);
  }

  /** A {@code Mempool.Tx} over the given bytes with fresh object identities. */
  private static Mempool.Tx txOver(
      Transaction transaction,
      byte[] rawBody,
      byte[] rawWitnessSet,
      byte[] standalone,
      Mempool.Tx template) {
    return new Mempool.Tx(
        transaction,
        null,
        rawBody,
        rawWitnessSet,
        null,
        standalone,
        true,
        standalone.length,
        template.withdrawalRule(),
        template.levels());
  }

  @Test
  void differentTxDoesNotReusePriorDecoded() throws Exception {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] bodyA = conwayShapedBody(filled(32, 0xAB), 7, address, 1_000_000L, 170_000L);
    byte[] bodyB = conwayShapedBody(filled(32, 0xAB), 7, address, 1_000_000L, 170_001L);
    byte[] wits = guardingWitnessSet();

    // (-) adversarial: decode A (poisons the thread-local cache with A's decoded form), then
    // present a DIFFERENT transaction B over different bytes. Pre-fix, the decode below
    // returned A's bytes for B.
    Mempool.Tx txA =
        admission
            .decode(standaloneTx(bodyA, wits), TxEnvelope.DIJKSTRA_DECODER_VERSION)
            .orElseThrow(() -> new AssertionError("fixture tx A must decode"));
    Transaction transactionB =
        DijkstraLedgerValidator.conwayProjection(
            DijkstraTx.decodeTransaction(standaloneTx(bodyB, wits), GEN));
    Mempool.Tx txB = txOver(transactionB, bodyB, wits, standaloneTx(bodyB, wits), txA);

    assertTrue(admission.claims(txB), "the B-shaped transaction is claimed");
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(admission, txB);
    assertArrayEquals(
        txB.rawBody(), decoded.rawBody(), "claims() must not leak another tx's decoded form");
  }

  @Test
  void sameTxStillReusesCachedDecoded() throws Exception {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] bodyA = conwayShapedBody(filled(32, 0xAB), 7, address, 1_000_000L, 170_000L);
    byte[] wits = guardingWitnessSet();

    // (+) control: the same transaction keeps its cached decoded form (no over-rejection).
    Mempool.Tx txA =
        admission
            .decode(standaloneTx(bodyA, wits), TxEnvelope.DIJKSTRA_DECODER_VERSION)
            .orElseThrow(() -> new AssertionError("fixture tx A must decode"));
    DijkstraTx.DecodedTransaction first = decodeFromTx(admission, txA);
    assertTrue(admission.claims(txA), "the same transaction is still claimed");
    assertSame(first, decodeFromTx(admission, txA), "the same tx reuses its cached decode");
  }
}
