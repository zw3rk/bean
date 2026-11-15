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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * X45: the producer's forge body supplier must judge a held {@code current_treasury_value} against
 * the treasury of the forging slot's epoch. The rule is {@code validateTreasuryValue} on the valid
 * arm of LEDGER against {@code chainAccountState ^. casTreasuryL} (cardano-ledger {@code
 * a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:377-380, 458-470};
 * cardano-ledger-conway-1.22.1.0 {@code :391-394, 472-484}), the account state of the ledger ticked
 * to the block's slot ({@code Shelley/API/Validation.hs:213-223}); the forge ticks to its slot
 * before it takes the mempool snapshot (ouroboros-consensus {@code 0ce94ef21}, {@code
 * NodeKernel.hs:674-701}). The supplier asked the mempool for a forge state with no slot, so the
 * first block of an epoch, forged on a tip in the previous one, carried a declaration of the
 * previous epoch's treasury.
 *
 * <p>Fixture: a declaration of the state's treasury and a plain transfer, both held in epoch
 * {@value #STATE_EPOCH}; the treasury view answers as {@code LedgerStateTracker.treasuryInEpoch}
 * does (empty for an epoch the state has not folded into). No rules source: the parameters and the
 * major do not change at this boundary, so nothing else re-judges the held set.
 */
final class Regression_x45_forge_crossing_block_leaves_out_the_old_treasury {

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long BOUNDARY = (STATE_EPOCH + 1) * EPOCH_LENGTH;
  private static final long TREASURY = 1_000L;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);

  /** (−) The first block of the next epoch carries only the plain transfer; both stay held. */
  @Test
  void theCrossingBlockLeavesTheOldTreasuryDeclarationOut() {
    byte[] declares = tx(filled(32, 0x01), TREASURY);
    byte[] plain = tx(filled(32, 0x02), -1L);
    Mempool mempool = held(declares, plain);

    List<RawTx> body = supplier(mempool).apply(BOUNDARY);

    assertEquals(1, body.size(), "only the plain transfer is valid in the next epoch");
    assertArrayEquals(Mempool.Tx.decode(plain).rawBody(), body.get(0).body());
    assertEquals(2, mempool.size(), "a forge-time decision: the mempool still holds both");
  }

  /** (+) A slot in the state's own epoch packs the declaration, as before. */
  @Test
  void aSlotInTheStatesEpochPacksTheDeclaration() {
    Mempool mempool = held(tx(filled(32, 0x03), TREASURY), tx(filled(32, 0x04), -1L));

    assertEquals(2, supplier(mempool).apply(BOUNDARY - 1).size());
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static LongFunction<List<RawTx>> supplier(Mempool mempool) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> 10,
        null,
        null,
        new AtomicReference<>(List.of()),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        null,
        null);
  }

  private static Mempool held(byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : txs) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setTreasury(
        epoch ->
            epoch >= 0 && epoch != STATE_EPOCH ? OptionalLong.empty() : OptionalLong.of(TREASURY));
    for (byte[] raw : txs) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(admitted instanceof Mempool.Accepted, "fixture: admitted: " + admitted);
    }
    return mempool;
  }

  /** One input, one 5000-lovelace output, no fee; declaring {@code treasury} when it is >= 0. */
  private static byte[] tx(byte[] inputId, long treasury) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(treasury >= 0 ? 4 : 3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    if (treasury >= 0) {
      body.writeUInt(21).writeUInt(treasury);
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
