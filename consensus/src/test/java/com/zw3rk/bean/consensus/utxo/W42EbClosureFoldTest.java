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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Under W42 an Endorser-Block closure entry is a 4-element {@code block_transaction}. {@code
 * is_valid = false} takes the same collateral diff as a ranking-block transaction. A 3-element
 * mempool entry, a bare body, and the legacy flag-before-aux order are refused. Below W42 the
 * 3-element entry is still applied and {@code is_valid = false} is still skipped.
 */
final class W42EbClosureFoldTest {

  private static final TxLevelProjection LEVELS = TxLevelProjection.CONWAY;
  private static final byte[] WITS = DijkstraSubTxWire.emptyWitnessSet();
  private static final byte[] REGULAR_IN = DijkstraSubTxWire.filled(32, 0x11);
  private static final byte[] COLL_IN = DijkstraSubTxWire.filled(32, 0x22);
  private static final byte[] OUTPUT =
      DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x31, 0x41), 900_000);
  private static final byte[] RETURN =
      DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x32, 0x42), 50_000);

  @Test
  void invalidClosureMatchesTheRankingBlockCollateral() {
    byte[] body = collateralBody();
    byte[] blockTx = TxEnvelope.blockInclusion(body, WITS, null, false);
    Map<UtxoKey, UtxoLookup> ranking = UtxoBlockDiff.of(decodeRanking(blockTx), List.of(), LEVELS);
    Map<UtxoKey, UtxoLookup> closure =
        UtxoBlockDiff.of(
            new ConwayBlockBody(List.of()), List.of(blockTx), LEVELS, LeiosPrototype.W42);

    assertSameDiff(ranking, closure);
    byte[] txId = ConwayTx.txId(body);
    assertSame(UtxoLookup.TOMBSTONE, closure.get(key(COLL_IN, 0)));
    assertPresent(RETURN, closure.get(key(txId, 1)));
    assertNull(closure.get(key(REGULAR_IN, 0)));
    assertNull(closure.get(key(txId, 0)));
    assertFalse(closure.containsKey(key(txId, 2)));
  }

  @Test
  void validClosureSpendsTheRegularInputs() {
    byte[] body = collateralBody();
    byte[] blockTx = TxEnvelope.blockInclusion(body, WITS, null, true);
    Map<UtxoKey, UtxoLookup> ranking = UtxoBlockDiff.of(decodeRanking(blockTx), List.of(), LEVELS);
    Map<UtxoKey, UtxoLookup> closure =
        UtxoBlockDiff.of(
            new ConwayBlockBody(List.of()), List.of(blockTx), LEVELS, LeiosPrototype.W42);

    assertSameDiff(ranking, closure);
    byte[] txId = ConwayTx.txId(body);
    assertSame(UtxoLookup.TOMBSTONE, closure.get(key(REGULAR_IN, 0)));
    assertPresent(OUTPUT, closure.get(key(txId, 0)));
    assertNull(closure.get(key(COLL_IN, 0)));
    assertNull(closure.get(key(txId, 1)));
  }

  @Test
  void aThreeElementEntryIsRefusedUnderW42AndAppliedBelowIt() {
    byte[] three = TxEnvelope.dijkstra(collateralBody(), WITS, null);
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decodeBlockTransaction(three, LEVELS));
    assertTrue(refused.getMessage().contains("must have 4"));
    assertThrows(
        IllegalStateException.class,
        () ->
            UtxoBlockDiff.of(
                new ConwayBlockBody(List.of()), List.of(three), LEVELS, LeiosPrototype.W42));

    Map<UtxoKey, UtxoLookup> belowW42 =
        UtxoBlockDiff.of(
            new ConwayBlockBody(List.of()), List.of(three), LEVELS, LeiosPrototype.NONE);
    assertSame(UtxoLookup.TOMBSTONE, belowW42.get(key(REGULAR_IN, 0)));
    assertPresent(OUTPUT, belowW42.get(key(ConwayTx.txId(collateralBody()), 0)));
  }

  @Test
  void aFalseBlockTransactionIsSkippedBelowW42() {
    byte[] blockTx = TxEnvelope.blockInclusion(collateralBody(), WITS, null, false);
    Map<UtxoKey, UtxoLookup> skipped =
        UtxoBlockDiff.of(
            new ConwayBlockBody(List.of()), List.of(blockTx), LEVELS, LeiosPrototype.NONE);
    assertTrue(skipped.isEmpty());
  }

  @Test
  void aBareMapAndTheLegacyOrderAreRefused() {
    byte[] body = collateralBody();
    IllegalStateException bare =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decodeBlockTransaction(body, LEVELS));
    assertTrue(bare.getMessage().contains("4-element array"));

    byte[] legacy = TxEnvelope.conway(body, WITS, true, null);
    IllegalStateException order =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decodeBlockTransaction(legacy, LEVELS));
    assertTrue(order.getMessage().contains("auxiliary_data"));
  }

  @Test
  void anIndefiniteBlockTransactionKeepsTheFlag() {
    byte[] body = collateralBody();
    byte[] indefinite = indefiniteBlockTransaction(body, false);
    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decodeBlockTransaction(indefinite, LEVELS);
    assertFalse(bt.valid());
    assertArrayEquals(body, bt.bodyBytes());
  }

  private static byte[] collateralBody() {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(REGULAR_IN, 0),
            1, DijkstraSubTxWire.outputs(OUTPUT),
            2, new CborWriter().writeUInt(0).toByteArray(),
            4,
                DijkstraSubTxWire.stakeRegistrationCerts(
                    DijkstraSubTxWire.filled(28, 0x55), 2_000_000),
            13, DijkstraSubTxWire.inputSet(COLL_IN, 0),
            16, RETURN));
  }

  /** A w36 {@code block_body}: {@code [[block_transaction], nil, nil]}. */
  private static ConwayBlockBody decodeRanking(byte[] blockTransaction) {
    byte[] body =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeEncoded(blockTransaction)
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(body, 12);
  }

  /** {@code 9f body wits f6 flag ff}, built by concatenation rather than {@link TxEnvelope}. */
  private static byte[] indefiniteBlockTransaction(byte[] body, boolean valid) {
    byte[] flag = new CborWriter().writeBool(valid).toByteArray();
    byte[] out = new byte[1 + body.length + WITS.length + 1 + flag.length + 1];
    int i = 0;
    out[i++] = (byte) 0x9f;
    System.arraycopy(body, 0, out, i, body.length);
    i += body.length;
    System.arraycopy(WITS, 0, out, i, WITS.length);
    i += WITS.length;
    out[i++] = (byte) 0xf6;
    System.arraycopy(flag, 0, out, i, flag.length);
    i += flag.length;
    out[i] = (byte) 0xff;
    return out;
  }

  private static UtxoKey key(byte[] txId, long ix) {
    return new UtxoKey(txId, ix);
  }

  private static void assertPresent(byte[] expected, UtxoLookup actual) {
    assertInstanceOf(UtxoLookup.Present.class, actual);
    assertArrayEquals(expected, ((UtxoLookup.Present) actual).value());
  }

  private static void assertSameDiff(
      Map<UtxoKey, UtxoLookup> ranking, Map<UtxoKey, UtxoLookup> closure) {
    assertEquals(ranking.keySet(), closure.keySet());
    for (UtxoKey k : ranking.keySet()) {
      UtxoLookup left = ranking.get(k);
      UtxoLookup right = closure.get(k);
      if (left == UtxoLookup.TOMBSTONE) {
        assertSame(UtxoLookup.TOMBSTONE, right);
      } else {
        assertPresent(((UtxoLookup.Present) left).value(), right);
      }
    }
  }
}
