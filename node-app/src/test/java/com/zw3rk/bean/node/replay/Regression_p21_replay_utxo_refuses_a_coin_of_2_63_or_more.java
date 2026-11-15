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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P21. The from-genesis replay's UTxO map ({@link CoinUtxoMap}) marks an empty slot by the coin
 * {@code Long.MIN_VALUE}, which is the bit pattern of the unsigned amount 2^63. An output of
 * exactly that amount was stored as an empty slot: the map counted it, and then neither {@code
 * remove} nor {@code forEach} found it, so the outpoint was gone and a later transaction spending
 * it was folded as if it spent nothing.
 *
 * <p>The rule. A coin is a {@code Word64} on the wire (cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-109}), so 2^63 decodes. The transaction
 * that makes such an output is refused by the UTXO rule: {@code consumed == produced} or {@code
 * ValueNotConservedUTxO} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:513-526}; {@code :511-523} at {@code
 * cardano-ledger-conway-1.22.1.0}), and nothing a transaction consumes reaches 2^63 lovelace (the
 * supply is 45e15). A Byron output above 45e15 does not even decode ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:107-112, :184-187}). The map now
 * refuses an amount of 2^63 or more, so the fold of a block that carries one fails before anything
 * of the batch is stored.
 */
final class Regression_p21_replay_utxo_refuses_a_coin_of_2_63_or_more {

  /**
   * A CRC-valid Byron address (zero root, no attributes, type 0): the decode refuses a malformed
   * output address by default (cardano.bean.byron.address.enforce).
   */
  private static final byte[] STAND_IN_ADDRESS =
      com.zw3rk.bean.ledger.byron.ByronAddress.encode(
          new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);

  /** The unsigned 64-bit amount 2^63, as {@code CborReader.readUInt} returns it. */
  private static final long TWO_POW_63 = Long.MIN_VALUE;

  private static final long KEY_DEPOSIT = 2_000_000L;

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  /** An enterprise key address of the test network: {@code 0x60} and a 28-byte key hash. */
  private static byte[] address() {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = 0x60;
    return address;
  }

  /**
   * A Conway {@code transaction_body {0: [[txid, index]], 1: [* {0: address, 1: coin}], 2: fee}}.
   */
  private static byte[] body(byte[] spentTxId, long spentIndex, long fee, long... outputCoins) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spentTxId)
            .writeUInt(spentIndex)
            .writeUInt(1)
            .writeArrayHeader(outputCoins.length);
    for (long coin : outputCoins) {
      w.writeMapHeader(2).writeUInt(0).writeBytes(address()).writeUInt(1).writeUInt(coin);
    }
    return w.writeUInt(2).writeUInt(fee).toByteArray();
  }

  /**
   * An era-tagged Conway block {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}
   * over {@code bodies}, each with an empty witness set.
   */
  private static byte[] conwayBlock(long blockNo, byte[]... bodies) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.blockArm())
            .writeArrayHeader(5)
            .writeEncoded(
                SyntheticConwayChain.header(
                    blockNo, 10 * blockNo, filled(32, 0x0F), 0x30, filled(32, 0x33), 0))
            .writeArrayHeader(bodies.length);
    for (byte[] body : bodies) {
      w.writeEncoded(body);
    }
    w.writeArrayHeader(bodies.length);
    for (int i = 0; i < bodies.length; i++) {
      w.writeMapHeader(0);
    }
    return w.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  /** A Byron {@code tx = [[txin], [txout], attributes]} spending {@code (spentTxId, 0)}. */
  private static byte[] byronTx(byte[] spentTxId, long outputCoin) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(spentTxId).writeUInt(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeArrayHeader(1) // inputs
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeCborInCbor(outRef)
        .writeArrayHeader(1) // outputs
        .writeArrayHeader(2)
        .writeEncoded(STAND_IN_ADDRESS)
        .writeUInt(outputCoin)
        .writeMapHeader(0) // attributes
        .toByteArray();
  }

  /**
   * An era-tagged Byron main block {@code [1, [header, [txPayload, ssc, dlg, upd], extra]]} with
   * the one transaction and no witness. The header and the other payloads are stand-in items: the
   * fold reads only the transaction payload.
   */
  private static byte[] byronBlock(byte[] tx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(0) // header
        .writeArrayHeader(4)
        .writeArrayHeader(1) // txPayload
        .writeArrayHeader(2)
        .writeEncoded(tx)
        .writeArrayHeader(0) // witnesses
        .writeUInt(0) // ssc
        .writeUInt(0) // dlg
        .writeUInt(0) // upd
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData (HC49)
        .writeMapHeader(0)
        .toByteArray();
  }

  private static MultiEraReplay replay(boolean serialFold) {
    MultiEraReplay replay = new MultiEraReplay(KEY_DEPOSIT, 1 << 10);
    replay.forceSerialFold(serialFold);
    return replay;
  }

  @Test
  void theMapRefusesACoinOfTwoToThe63() {
    CoinUtxoMap map = new CoinUtxoMap(8);
    assertThrows(IllegalArgumentException.class, () -> map.put(filled(32, 0x01), 0, TWO_POW_63));
    assertEquals(0, map.size(), "a refused coin is not counted as an entry");
    assertEquals(
        CoinUtxoMap.NOT_FOUND, map.remove(filled(32, 0x01), 0), "and it left nothing behind");

    // Every amount from 2^63 up reads negative; the largest is 2^64-1.
    assertThrows(IllegalArgumentException.class, () -> map.put(filled(32, 0x01), 0, -1L));

    ShardedCoinUtxoMap sharded = new ShardedCoinUtxoMap(64);
    assertThrows(
        IllegalArgumentException.class, () -> sharded.put(filled(32, 0x01), 0, TWO_POW_63));
    assertEquals(0, sharded.size());
  }

  @Test
  void aBlockWithAnOutputOfTwoToThe63IsRefusedByBothFolds() {
    for (boolean serialFold : new boolean[] {false, true}) {
      MultiEraReplay replay = replay(serialFold);
      replay.seedOutput(filled(32, 0xA0), 0, 5_000_000L);
      byte[] block = conwayBlock(1, body(filled(32, 0xA0), 0, 2_000_000L, TWO_POW_63));
      assertThrows(
          IllegalArgumentException.class,
          () -> replay.applyBlocks(List.of(block)),
          "serialFold=" + serialFold);
    }
  }

  /**
   * The failure of the report, end to end: a block makes an output of 2^63 and the next block
   * spends it. The outpoint was dropped by the map, so the spend was counted as an input that
   * resolves to nothing while its own outputs were stored. The block that makes the output is now
   * refused, so no such spend is ever folded.
   */
  @Test
  void aSpendOfAnOutputOfTwoToThe63IsNeverFoldedAsASpendOfNothing() {
    for (boolean serialFold : new boolean[] {false, true}) {
      MultiEraReplay replay = replay(serialFold);
      replay.seedOutput(filled(32, 0xA0), 0, 5_000_000L);
      byte[] making = body(filled(32, 0xA0), 0, 2_000_000L, TWO_POW_63);
      byte[] spending = body(Blake2b.hash256(making), 0, 1_000_000L, 1_000_000L);

      IllegalArgumentException refusal = null;
      try {
        replay.applyBlocks(List.of(conwayBlock(1, making)));
        replay.applyBlocks(List.of(conwayBlock(2, spending)));
      } catch (IllegalArgumentException refused) {
        refusal = refused;
      }

      String fold = "serialFold=" + serialFold;
      assertEquals(
          0,
          replay.danglingInputs(),
          fold + ": the output of 2^63 was dropped and its spend folded as a spend of nothing");
      assertNotNull(refusal, fold + ": the block that makes the output is refused");
    }
  }

  @Test
  void aByronBlockWithAnOutputOfTwoToThe63IsRefused() {
    MultiEraReplay replay = replay(true);
    replay.seedOutput(filled(32, 0xB0), 0, 5_000_000L);
    byte[] block = byronBlock(byronTx(filled(32, 0xB0), TWO_POW_63));
    assertThrows(IllegalArgumentException.class, () -> replay.applyBlocks(List.of(block)));
  }

  /**
   * The valid neighbour at the map: the largest amount below 2^63, and zero, are ordinary coins.
   */
  @Test
  void theLargestCoinBelowTwoToThe63AndAZeroCoinAreStoredAndFound() {
    CoinUtxoMap map = new CoinUtxoMap(8);
    map.put(filled(32, 0x01), 0, Long.MAX_VALUE);
    map.put(filled(32, 0x01), 1, 0L);
    assertEquals(2, map.size());
    List<Long> seen = new ArrayList<>();
    map.forEach((txId, index, coin) -> seen.add(coin));
    seen.sort(null);
    assertEquals(List.of(0L, Long.MAX_VALUE), seen, "forEach visits both");
    assertEquals(Long.MAX_VALUE, map.remove(filled(32, 0x01), 0));
    assertEquals(0L, map.remove(filled(32, 0x01), 1));
    assertEquals(0, map.size());
  }

  /**
   * The valid neighbour at the fold: a block makes an output and the next block spends it. Both
   * transactions resolve and conserve, in the serial and in the shard-parallel fold.
   */
  @Test
  void anOrdinaryOutputIsStoredSpentAndConserved() {
    for (boolean serialFold : new boolean[] {false, true}) {
      MultiEraReplay replay = replay(serialFold);
      replay.seedOutput(filled(32, 0xA0), 0, 5_000_000L);
      byte[] first = body(filled(32, 0xA0), 0, 2_000_000L, 3_000_000L);
      byte[] second = body(Blake2b.hash256(first), 0, 1_000_000L, 1_500_000L, 500_000L);

      replay.applyBlocks(List.of(conwayBlock(1, first)));
      replay.applyBlocks(List.of(conwayBlock(2, second)));

      String fold = "serialFold=" + serialFold;
      assertEquals(2, replay.txApplied(), fold);
      assertEquals(0, replay.danglingInputs(), fold + ": the second block finds the output");
      assertEquals(2, replay.conservationChecked(), fold);
      assertEquals(0, replay.conservationViolations(), fold);
      assertEquals(0, replay.witnessViolations(), fold);
      assertEquals(2, replay.utxoSize(), fold + ": the two outputs of the second transaction");
    }
  }

  /**
   * The valid neighbour for Byron: an ordinary Byron output is stored and the next block spends it.
   */
  @Test
  void anOrdinaryByronOutputIsStoredAndSpent() {
    MultiEraReplay replay = replay(true);
    replay.seedOutput(filled(32, 0xB0), 0, 5_000_000L);
    byte[] first = byronTx(filled(32, 0xB0), 4_000_000L);
    byte[] second = byronTx(Blake2b.hash256(first), 3_000_000L);

    replay.applyBlocks(List.of(byronBlock(first), byronBlock(second)));

    assertEquals(2, replay.byronTxApplied());
    assertEquals(0, replay.danglingInputs());
    assertEquals(1, replay.utxoSize());
  }
}
