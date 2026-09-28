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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * WS13 — collateral is part of the forge dependency set.
 *
 * <p>Upstream checks existence of {@code spendInputs ∪ collInputs ∪ refInputs} (cardano-ledger
 * {@code a8202cd7f3}, {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:388-390}):
 *
 * <pre>
 * {- allInputs = spendInputs txb ∪ collInputs txb ∪ refInputs txb -}
 * {- (spendInputs txb ∪ collInputs txb ∪ refInputs txb) ⊆ dom utxo -}
 * runTest $ Shelley.validateBadInputsUTxO utxo allInputs
 * </pre>
 *
 * <p>M-FORGEDEP closed spend and reference edges only. A child whose only dependency on a withheld
 * parent is a collateral input was still packed, and every peer rejects that block with {@code
 * BadInputsUTxO}.
 */
final class Regression_ws13_collateral_dependency_withholds_child {

  private static final long SLOT = 1_000L;

  /**
   * (−) A is outside its validity interval at the forging slot, so the forge withholds it. B does
   * not spend or reference A; B's collateral input is A's output. Packing B alone is {@code
   * BadInputsUTxO}.
   */
  @Test
  void anExpiredParentsCollateralChildIsNotPacked() {
    byte[] parent = tx(filled(32, 0x11), SLOT, null);
    byte[] child = collateralChild(filled(32, 0x12), txId(parent));
    Mempool mempool = mempoolWith(List.of(filled(32, 0x11), filled(32, 0x12)), parent, child);

    List<RawTx> body = supplier(mempool).apply(SLOT);

    assertTrue(
        body.isEmpty(),
        "A is expired and B's only dependency is a collateral input of A — packing B is"
            + " BadInputsUTxO (spendInputs ∪ collInputs ∪ refInputs). Packed "
            + body.size());
  }

  /**
   * (−) The packer size-skips A and keeps B. {@code retainForgeable} must drop B: A's output is not
   * on chain and not in the packed body, and B's collateral names it.
   */
  @Test
  void aSizeSkippedParentsCollateralChildIsNotRetained() {
    byte[] parent = tx(filled(32, 0x21), -1, null);
    byte[] child = collateralChild(filled(32, 0x22), txId(parent));
    Mempool mempool = mempoolWith(List.of(filled(32, 0x21), filled(32, 0x22)), parent, child);
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    byte[] parentId = txId(parent);
    List<Mempool.Tx> packed =
        held.stream().filter(tx -> !Arrays.equals(tx.transaction().txId(), parentId)).toList();
    assertEquals(1, packed.size(), "fixture: the size-skip leaves only B");

    List<Mempool.Tx> kept =
        Mempool.retainForgeable(held, packed, null, mempool.forgeValidationState());

    assertTrue(
        kept.isEmpty(),
        "size-skipped A; B's collateral input is A's output, so B must not be signed. Kept "
            + kept.size());
  }

  /** (+) Nothing withheld: A and its collateral child both ride, A first. */
  @Test
  void aCollateralChildRidesWhenItsParentIsPacked() {
    byte[] parent = tx(filled(32, 0x31), -1, null);
    byte[] child = collateralChild(filled(32, 0x32), txId(parent));
    Mempool mempool = mempoolWith(List.of(filled(32, 0x31), filled(32, 0x32)), parent, child);

    List<RawTx> body = supplier(mempool).apply(SLOT);

    assertEquals(2, body.size(), "A is forgeable, so B's collateral resolves inside the body");
  }

  private static LongFunction<List<RawTx>> supplier(Mempool mempool) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        null,
        new AtomicReference<>(),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT));
  }

  private static Mempool mempoolWith(List<byte[]> chainInputs, byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] id : chainInputs) {
      tip.put(new Transaction.Input(id, 0), UtxoEntry.ofCoin(5_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] raw : txs) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(admitted instanceof Mempool.Accepted, "fixture: the mempool admits it: " + admitted);
    }
    assertEquals(txs.length, mempool.size(), "fixture: every candidate is held");
    return mempool;
  }

  private static byte[] txId(byte[] raw) {
    return Mempool.Tx.decode(raw).transaction().txId();
  }

  private static final byte[] ALWAYS =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();

  private static byte[] alwaysAddress() {
    byte[] tagged = new byte[ALWAYS.length + 1];
    System.arraycopy(ALWAYS, 0, tagged, 1, ALWAYS.length);
    byte[] address = new byte[29];
    address[0] = 0x70;
    System.arraycopy(Blake2b.hash224(tagged), 0, address, 1, 28);
    return address;
  }

  /** Spends a chain input. {@code invalidHereafter < 0} omits the bound. */
  private static byte[] tx(byte[] inputId, long invalidHereafter, byte[] collateralTxId) {
    int keys = 3 + (invalidHereafter >= 0 ? 1 : 0) + (collateralTxId != null ? 1 : 0);
    CborWriter body =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(alwaysAddress())
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      body.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (collateralTxId != null) {
      body.writeUInt(13)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(collateralTxId)
          .writeUInt(0);
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** Spends a chain input; collateral is {@code parentTxId#0}. No spend or reference of the parent. */
  private static byte[] collateralChild(byte[] chainInputId, byte[] parentTxId) {
    return tx(chainInputId, -1, parentTxId);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
