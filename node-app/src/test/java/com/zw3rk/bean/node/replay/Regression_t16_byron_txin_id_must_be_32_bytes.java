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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T16. The from-genesis fold keys its UTxO map by the 32 bytes of a transaction id. A Byron input's
 * id was taken from the block as a byte string of any length, so the fold read past the end of a
 * shorter one ({@code ArrayIndexOutOfBoundsException} out of {@code CoinUtxoMap.k}, in the middle
 * of a batch) and read only the first 32 bytes of a longer one, which is the key of another
 * outpoint.
 *
 * <p>The rule. An input's id is a {@code Hash Tx}, a Blake2b-256 digest, and the node's decoder
 * fails a byte string of any other length ({@code DecoderErrorCustom "AbstractHash" "Bytes not
 * expected length"}): cardano-ledger {@code a8202cd7f3}, {@code
 * eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:153-167} with {@code :260-261} ({@code Hash =
 * AbstractHash Blake2b_256}) and {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:124,
 * :143, :176}; the same lines at {@code cardano-ledger-conway-1.22.1.0}. The block is now refused
 * where the node refuses it, at the decode, and the map refuses a key that is not 32 bytes.
 */
final class Regression_t16_byron_txin_id_must_be_32_bytes {

  /**
   * A CRC-valid Byron address (zero root, no attributes, type 0): the decode refuses a malformed
   * output address by default (cardano.bean.byron.address.enforce).
   */
  private static final byte[] STAND_IN_ADDRESS =
      com.zw3rk.bean.ledger.byron.ByronAddress.encode(
          new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  /**
   * An era-tagged Byron main block {@code [1, [header, [txPayload, ssc, dlg, upd], extra]]} with
   * one transaction {@code [[[0, #6.24([txid, 0])]], [[address, 7]], {}]} and no witness. The
   * header and the other payloads are stand-in items: the fold reads only the transaction payload.
   */
  private static byte[] byronBlockSpending(byte[] spentTxId) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(spentTxId).writeUInt(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(0) // header
        .writeArrayHeader(4)
        .writeArrayHeader(1) // txPayload
        .writeArrayHeader(2)
        .writeArrayHeader(3) // tx
        .writeArrayHeader(1) // inputs
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeCborInCbor(outRef)
        .writeArrayHeader(1) // outputs
        .writeArrayHeader(2)
        .writeEncoded(STAND_IN_ADDRESS)
        .writeUInt(7)
        .writeMapHeader(0) // attributes
        .writeArrayHeader(0) // witnesses
        .writeUInt(0) // ssc
        .writeUInt(0) // dlg
        .writeUInt(0) // upd
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData (HC49)
        .writeMapHeader(0)
        .toByteArray();
  }

  private static MultiEraReplay seededReplay(byte[] seededTxId) {
    MultiEraReplay replay = new MultiEraReplay(2_000_000L, 1 << 10);
    replay.seedOutput(seededTxId, 0, 5_000_000L);
    return replay;
  }

  /** The failure of the report: a short id ended the fold with an index error, not a refusal. */
  @Test
  void aByronInputWithAShortTxIdIsADecodeRefusal() {
    for (int length : new int[] {31, 8, 1, 0}) {
      MultiEraReplay replay = seededReplay(filled(32, 0xB0));
      byte[] block = byronBlockSpending(filled(length, 0xB0));
      assertThrows(
          CborException.class,
          () -> replay.applyBlocks(List.of(block)),
          "a tx id of " + length + " bytes");
      assertEquals(0, replay.byronTxApplied(), "nothing of the block is folded");
      assertEquals(1, replay.utxoSize(), "the seeded output is untouched");
    }
  }

  /**
   * A longer id was read as its first 32 bytes, so it spent the outpoint of that prefix. Shown by
   * the outpoint itself: after the block with the long id, a block that spends the seeded outpoint
   * by its real id must still find it.
   */
  @Test
  void aByronInputWithALongTxIdDoesNotSpendTheOutpointOfItsFirst32Bytes() {
    byte[] seeded = filled(32, 0xB0);
    for (int length : new int[] {33, 64}) {
      MultiEraReplay replay = seededReplay(seeded);
      byte[] longId = Arrays.copyOf(seeded, length);

      CborException refusal = null;
      try {
        replay.applyBlocks(List.of(byronBlockSpending(longId)));
      } catch (CborException refused) {
        refusal = refused;
      }
      replay.applyBlocks(List.of(byronBlockSpending(seeded)));

      String what = "a tx id of " + length + " bytes";
      assertEquals(0, replay.danglingInputs(), what + " spent the outpoint of its first 32 bytes");
      assertNotNull(refusal, what + " is refused");
      assertEquals(1, replay.byronTxApplied(), what + ": only the real spend is folded");
    }
  }

  /** The map itself: a key that is not 32 bytes is refused, by every way in. */
  @Test
  void theMapRefusesAKeyThatIsNot32Bytes() {
    for (int length : new int[] {31, 33, 1, 0}) {
      byte[] key = filled(length, 0x21);
      String what = "a key of " + length + " bytes";

      CoinUtxoMap map = new CoinUtxoMap(8);
      map.put(filled(32, 0x21), 0, 1_000L);
      assertThrows(IllegalArgumentException.class, () -> map.put(key, 0, 2_000L), what);
      assertThrows(IllegalArgumentException.class, () -> map.remove(key, 0), what);
      assertEquals(1, map.size(), what + ": the entry of the 32-byte key is untouched");
      assertEquals(1_000L, map.remove(filled(32, 0x21), 0), what);

      ShardedCoinUtxoMap sharded = new ShardedCoinUtxoMap(64);
      sharded.put(filled(32, 0x21), 0, 1_000L);
      assertThrows(IllegalArgumentException.class, () -> ShardedCoinUtxoMap.shardOf(key), what);
      assertThrows(IllegalArgumentException.class, () -> sharded.put(key, 0, 2_000L), what);
      assertThrows(IllegalArgumentException.class, () -> sharded.remove(key, 0), what);
      assertEquals(1, sharded.size(), what);
      assertEquals(1_000L, sharded.remove(filled(32, 0x21), 0), what);
    }
  }

  /**
   * The valid neighbour: a 32-byte id spends its outpoint, and the transaction's output is kept.
   */
  @Test
  void aByronInputWithA32ByteTxIdSpendsItsOutpoint() {
    byte[] seeded = filled(32, 0xB0);
    MultiEraReplay replay = seededReplay(seeded);

    replay.applyBlocks(List.of(byronBlockSpending(seeded)));

    assertEquals(1, replay.byronTxApplied());
    assertEquals(0, replay.danglingInputs(), "the input resolves");
    assertEquals(1, replay.utxoSize(), "the seeded output is spent and the new one is stored");

    // An id that names no outpoint is still an ordinary, counted miss, not a refusal.
    replay.applyBlocks(List.of(byronBlockSpending(filled(32, 0xC0))));
    assertEquals(1, replay.danglingInputs());
    assertEquals(
        0xB0 & (ShardedCoinUtxoMap.SHARDS - 1),
        ShardedCoinUtxoMap.shardOf(seeded),
        "a 32-byte key routes by its first byte, as before");
  }
}
