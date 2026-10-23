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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CON4-4: {@code BlockHierarchyJudge.validatorFor} built its {@code DijkstraLedgerValidator}
 * without wiring {@code setEpochOfSlot}, so {@code requirePoolRetirementEpoch} was a no-op on the
 * Dijkstra block-hierarchy path and {@code PoolRetirement} certificates with invalid retirement
 * epochs bypassed the bound.
 *
 * <p>Rule: the judge carries the leg's slot → epoch map into every validator it builds, so a
 * retirement at or before the current epoch (or beyond {@code currentEpoch + eMax}) is refused on
 * the hierarchy path exactly as on the plain Conway path.
 */
final class Regression_CON4_4_hierarchy_pool_retirement_epoch_bound {

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5A);

  private static final byte[] POOL_SEED = DijkstraSubTxWire.filled(32, 0xB7);

  private static final long SLOT = 4_242L; // epoch 4 under the test's slot/1000 map

  private static final long CURRENT_EPOCH = 4L;

  private static final long E_MAX = 18L;

  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA8);

  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB8);

  private static final long TWO_ADA = 2_000_000L;

  private static final long PARENT_OUT = 1_800_000L;

  private static final long FEE = 200_000L;

  @BeforeEach
  void armTheDijkstraProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  /** Parameters that only add the retirement horizon to the P8 posture: everything else inert. */
  private static ProtocolParams paramsWithRetirementHorizon() {
    return new ProtocolParams(
        0, // minFeeA
        0, // minFeeB
        0, // keyDeposit
        0, // poolDeposit
        16_384, // maxTxSize
        0, // coinsPerUtxoByte
        Ratio.ZERO, // minFeeRefScriptCostPerByte
        0, // collateralPercentage
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit
        CostModels.EMPTY,
        Ratio.ZERO, // priceMem
        Ratio.ZERO, // priceSteps
        65_536, // maxBlockBodySize
        -1, // maxBlockExUnitsMem: absent
        -1, // maxBlockExUnitsSteps: absent
        0, // drepDeposit
        E_MAX,
        -1); // maxRefScriptSizePerTx: unset
  }

  /** A one-element, 258-tagged {@code certificates} set holding {@code pool_retirement}. */
  private static byte[] poolRetirementCerts(byte[] poolColdKeyHash, long epoch) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(4) // pool_retirement: the pool (cold) key authorizes
        .writeBytes(poolColdKeyHash)
        .writeUInt(epoch)
        .toByteArray();
  }

  private static byte[] poolId() {
    return Blake2b.hash224(Ed25519.derivePublicKey(POOL_SEED));
  }

  /** The hierarchy's parent, additionally retiring a pool at {@code retireEpoch}. */
  private static byte[] parentBodyWithRetirement(long retireEpoch) {
    byte[] sub = DijkstraSubTxWire.subTransactionBody(INPUT_A, 0, address(), TWO_ADA);
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), PARENT_OUT)),
            2, new CborWriter().writeUInt(FEE).toByteArray(),
            4, poolRetirementCerts(poolId(), retireEpoch),
            23,
                DijkstraSubTxWire.subTransactionSet(
                    List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub)))))));
  }

  private static byte[] hierarchyWithRetirement(long retireEpoch) {
    byte[] parent = parentBodyWithRetirement(retireEpoch);
    return DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent)));
  }

  private static ConwayBlockBody rankingBlockBody(byte[]... transactions) {
    return ConwayBlockBody.decodeNonSegregated(
        w35BlockBody(List.of(transactions)), 12, DijkstraTxLevels.INSTANCE);
  }

  /** {@code prototype-2026w35} {@code block_body = [nil, [* transaction], nil, nil]}. */
  private static byte[] w35BlockBody(List<byte[]> transactions) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.size());
    for (byte[] tx : transactions) {
      txs.writeEncoded(tx);
    }
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeNull();
    return w.writeEncoded(txs.toByteArray()).writeNull().writeNull().toByteArray();
  }

  /** Vkey witnesses for the payment key and the retiring pool's cold key. */
  private static byte[] witnesses(byte[] bodyId) {
    CborWriter v = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(2);
    for (byte[] seed : new byte[][] {SEED, POOL_SEED}) {
      v.writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(Ed25519.sign(seed, bodyId));
    }
    return v.toByteArray();
  }

  /** A key-locked enterprise address, so every level needs its own vkey witness. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /** {@code A} and {@code B}, each 2 ada at the key-locked address. */
  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_A, 0), twoAda);
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    return view;
  }

  private static BlockValidator validator() {
    BlockValidator validator =
        new BlockValidator(seededView(), paramsWithRetirementHorizon(), -1, true);
    validator.setEpochOfSlot(slot -> slot / 1_000); // SLOT is in epoch 4
    return validator;
  }

  private static boolean namesPoolRetirement(List<String> divergences) {
    for (String divergence : divergences) {
      if (divergence.contains("pool retirement epoch")) {
        return true;
      }
    }
    return false;
  }

  /**
   * A retirement at the current epoch is outside {@code (currentEpoch, currentEpoch + eMax]}: the
   * hierarchy path refuses it once the judge wires the slot → epoch map.
   */
  @Test
  void aRetirementAtTheCurrentEpochIsAHierarchyDivergence() {
    ConwayBlockBody body = rankingBlockBody(hierarchyWithRetirement(CURRENT_EPOCH));

    List<String> divergences = validator().divergences(SLOT, body);

    assertTrue(
        namesPoolRetirement(divergences),
        "retire epoch " + CURRENT_EPOCH + " must be refused: " + divergences);
  }

  /**
   * Positive control: the same hierarchy retiring one epoch out is inside {@code (4, 22]} and stays
   * clean — the bound binds, and only where upstream draws it.
   */
  @Test
  void aRetirementWithinTheHorizonStaysClean() {
    ConwayBlockBody body = rankingBlockBody(hierarchyWithRetirement(CURRENT_EPOCH + 1));

    List<String> divergences = validator().divergences(SLOT, body);

    assertEquals(List.of(), divergences, "in-horizon retirement is accepted: " + divergences);
  }
}
