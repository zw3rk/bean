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
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression (J4: FORGE-INTERVAL, FORGE-DEP, SEAM-PRET) — forge-time slot-interval filtering,
 * withheld-ancestor dependency closure, and pre-sign {@code PoolRetire} epoch-bound re-validation
 * must inspect every level in {@link Mempool.Tx#levels()}, not only the top-level {@link
 * Mempool.Tx#transaction()}.
 */
final class Regression_j4_w41_held_tx_levels_mempool_forge {

  private static final long FORGE_SLOT = 500L;

  @Test
  void retainValidAtForgeSlotDropsHierarchyWhenSubLevelIntervalExcludesSlot() {
    Transaction subExpiringAt500 =
        txWithInterval(
            filled(32, 0x01),
            new Transaction.ValidityInterval(OptionalLong.of(100L), OptionalLong.of(FORGE_SLOT)));
    Transaction topUnbounded =
        txWithInterval(
            filled(32, 0x02),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()));
    Mempool.Tx hierarchy = hierarchyTx(subExpiringAt500, topUnbounded);

    List<Mempool.Tx> atSlot499 =
        ProducerWiring.retainValidAtForgeSlot(
            List.of(hierarchy), FORGE_SLOT - 1, ForgeTelemetrySink.DIRECT);
    assertEquals(1, atSlot499.size(), "slot 499 is inside [100, 500), so hierarchy is kept");

    List<Mempool.Tx> atSlot500 =
        ProducerWiring.retainValidAtForgeSlot(
            List.of(hierarchy), FORGE_SLOT, ForgeTelemetrySink.DIRECT);
    assertTrue(
        atSlot500.isEmpty(),
        "slot 500 reaches sub-level invalid_hereafter=500; hierarchy must be dropped before"
            + " packing");

    List<Mempool.Tx> atSlot99 =
        ProducerWiring.retainValidAtForgeSlot(List.of(hierarchy), 99L, ForgeTelemetrySink.DIRECT);
    assertTrue(
        atSlot99.isEmpty(),
        "slot 99 precedes sub-level invalid_before=100; hierarchy must be dropped before packing");
  }

  /** AD24: SlotNo bounds are unsigned; an invalid_hereafter in [2^63, 2^64-1] is far in the future. */
  @Test
  void ad24RetainValidAtForgeSlotComparesBoundsUnsigned() {
    Transaction.ValidityInterval huge =
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(-1L)); // 2^64-1
    Mempool.Tx farFuture = singleLevelTx(txWithInterval(filled(32, 0x31), huge));
    // (+) valid per upstream: retained
    assertEquals(
        1,
        ProducerWiring.retainValidAtForgeSlot(
                List.of(farFuture), FORGE_SLOT, ForgeTelemetrySink.DIRECT)
            .size());
    // (-) a bound at or below the slot still drops
    Mempool.Tx expired =
        singleLevelTx(
            txWithInterval(
                filled(32, 0x32),
                new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(FORGE_SLOT))));
    assertTrue(
        ProducerWiring.retainValidAtForgeSlot(
                List.of(expired), FORGE_SLOT, ForgeTelemetrySink.DIRECT)
            .isEmpty());
    // invalid_before in [2^63, 2^64-1] is in the future: dropped (unsigned), not retained
    Mempool.Tx notYet =
        singleLevelTx(
            txWithInterval(
                filled(32, 0x33),
                new Transaction.ValidityInterval(OptionalLong.of(-1L), OptionalLong.empty())));
    assertTrue(
        ProducerWiring.retainValidAtForgeSlot(
                List.of(notYet), FORGE_SLOT, ForgeTelemetrySink.DIRECT)
            .isEmpty());
  }

  @Test
  void withholdDescendantsOfWithheldTracksSubLevelOutputsAndLevelInputsAndCollateral() {
    byte[] subId = filled(32, 0x10);
    byte[] topId = filled(32, 0x11);
    Transaction subTx = simpleTx(subId, List.of(new Transaction.Input(filled(32, 0x01), 0)));
    Transaction topTx = simpleTx(topId, List.of(new Transaction.Input(subId, 0)));
    Mempool.Tx withheldParent = hierarchyTx(subTx, topTx);

    // Child 1 spends sub-level output subId#0 at top level.
    Mempool.Tx childSpendSub =
        singleLevelTx(simpleTx(filled(32, 0x21), List.of(new Transaction.Input(subId, 0))));

    // Child 2 references subId#0 inside its own sub-level and produces child2SubId#0.
    byte[] child2SubId = filled(32, 0x22);
    Transaction child2Sub =
        txWithRefAndCollateral(
            child2SubId,
            List.of(new Transaction.Input(filled(32, 0x02), 0)),
            List.of(new Transaction.Input(subId, 0)),
            null);
    Transaction child2Top =
        simpleTx(filled(32, 0x23), List.of(new Transaction.Input(child2SubId, 0)));
    Mempool.Tx childRefSubInSubLevel = hierarchyTx(child2Sub, child2Top);

    // Child 3 pledges subId#0 as collateral inside a level.
    Transaction child3Sub =
        txWithRefAndCollateral(
            filled(32, 0x24),
            List.of(new Transaction.Input(filled(32, 0x03), 0)),
            List.of(),
            new Transaction.Collateral(List.of(new Transaction.Input(subId, 0)), null, 0L));
    Transaction child3Top =
        simpleTx(filled(32, 0x25), List.of(new Transaction.Input(filled(32, 0x24), 0)));
    Mempool.Tx childCollateralSub = hierarchyTx(child3Sub, child3Top);

    // Grandchild spends child2SubId#0 (produced by child 2's sub-level).
    Mempool.Tx grandchildOfChild2Sub =
        singleLevelTx(simpleTx(filled(32, 0x26), List.of(new Transaction.Input(child2SubId, 0))));

    // Unrelated tx spends chain input 0x09#0.
    Mempool.Tx unrelated =
        singleLevelTx(
            simpleTx(filled(32, 0x27), List.of(new Transaction.Input(filled(32, 0x09), 0))));

    List<Mempool.Tx> held =
        List.of(
            withheldParent,
            childSpendSub,
            childRefSubInSubLevel,
            childCollateralSub,
            grandchildOfChild2Sub,
            unrelated);
    List<Mempool.Tx> candidatesAfterParentWithheld =
        List.of(
            childSpendSub,
            childRefSubInSubLevel,
            childCollateralSub,
            grandchildOfChild2Sub,
            unrelated);

    List<Mempool.Tx> keptByWithhold =
        ProducerWiring.withholdDescendantsOfWithheld(
            held, candidatesAfterParentWithheld, FORGE_SLOT, ForgeTelemetrySink.DIRECT);
    assertEquals(
        List.of(unrelated),
        keptByWithhold,
        "every descendant of a withheld parent's sub-level (via spend, reference, collateral, or"
            + " transitive sub-level) must be withheld");

    List<Mempool.Tx> keptByRetainForgeable =
        Mempool.retainForgeable(held, candidatesAfterParentWithheld, null, null);
    assertEquals(
        List.of(unrelated),
        keptByRetainForgeable,
        "ForgeRetention.retainForgeable must also drop packed txs whose sub-level or collateral"
            + " depends on an omitted mempool producer");
  }

  @Test
  void retainForgeableEnforcesPoolRetirementEpochBoundAcrossLevelsAtForgeEpoch() {
    byte[] poolId = filled(28, 0x55);
    Transaction subWithRetireEpoch10 =
        txWithCerts(
            filled(32, 0x31),
            List.of(new Transaction.Input(filled(32, 0x01), 0)),
            new Certificates(0, 0, false, 0L, 0L, List.of(new Cert.PoolRetire(poolId, 10L))));
    // The parent spends a chain input of its own: a level never resolves against an earlier
    // level's output (cardano-ledger a8202cd7f3 Dijkstra/Rules/Utxo.hs:388-389), and E26 now
    // checks that, so a chained fixture would be dropped for the wrong reason.
    Transaction topPlain =
        simpleTx(filled(32, 0x32), List.of(new Transaction.Input(filled(32, 0x02), 0)));
    Mempool.Tx hierarchyRetireAt10 = hierarchyTx(subWithRetireEpoch10, topPlain);

    Map<Transaction.Input, UtxoEntry> baseUtxo = new HashMap<>();
    baseUtxo.put(new Transaction.Input(filled(32, 0x01), 0), UtxoEntry.ofCoin(5_000_000L));
    baseUtxo.put(new Transaction.Input(filled(32, 0x02), 0), UtxoEntry.ofCoin(5_000_000L));
    ProtocolParams pparams =
        new ProtocolParams(
            0L,
            0L,
            0L,
            0L,
            0L,
            0L,
            Ratio.ZERO,
            0L,
            0L,
            0L,
            0L,
            0L,
            0L,
            CostModels.EMPTY,
            Ratio.ZERO,
            Ratio.ZERO,
            0L,
            0L,
            0L,
            0L,
            18L);

    Mempool.ForgeValidationState stateEpoch9 =
        new Mempool.ForgeValidationState(
            baseUtxo, pparams, null, false, null, false, -1, null, null, 12, null, null, null, null,
            9L);
    List<Mempool.Tx> keptInEpoch9 =
        Mempool.retainForgeable(
            List.of(hierarchyRetireAt10), List.of(hierarchyRetireAt10), null, stateEpoch9);
    assertEquals(
        1, keptInEpoch9.size(), "retiring at epoch 10 is within (9, 27] when forging in epoch 9");

    Mempool.ForgeValidationState stateEpoch10 =
        new Mempool.ForgeValidationState(
            baseUtxo, pparams, null, false, null, false, -1, null, null, 12, null, null, null, null,
            10L);
    List<Mempool.Tx> keptInEpoch10 =
        Mempool.retainForgeable(
            List.of(hierarchyRetireAt10), List.of(hierarchyRetireAt10), null, stateEpoch10);
    assertTrue(
        keptInEpoch10.isEmpty(),
        "retiring at epoch 10 is outside (10, 28] when the forge slot crosses into epoch 10"
            + " (StakePoolRetirementWrongEpochPOOL)");
  }

  private static Mempool.Tx singleLevelTx(Transaction tx) {
    byte[] rawBody = minimalRawBody(tx.txId());
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new Mempool.Tx(
        tx,
        new WitnessSet(List.of()),
        rawBody,
        rawWits,
        null,
        standalone,
        true,
        standalone.length,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        List.of(new TxLevelProjection.TxLevel(tx.txId(), rawBody, tx, List.of(), true)));
  }

  private static Mempool.Tx hierarchyTx(Transaction sub, Transaction top) {
    byte[] subRaw = minimalRawBody(sub.txId());
    byte[] topRaw = minimalRawBody(top.txId());
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(topRaw)
            .writeEncoded(rawWits)
            .writeNull()
            .toByteArray();
    List<TxLevelProjection.TxLevel> levels =
        List.of(
            new TxLevelProjection.TxLevel(sub.txId(), subRaw, sub, List.of(), false),
            new TxLevelProjection.TxLevel(top.txId(), topRaw, top, List.of(), true));
    return new Mempool.Tx(
        top,
        new WitnessSet(List.of()),
        topRaw,
        rawWits,
        null,
        standalone,
        true,
        standalone.length,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        levels);
  }

  private static byte[] minimalRawBody(byte[] seed) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeBytes(seed).toByteArray();
  }

  private static Transaction txWithInterval(
      byte[] txId, Transaction.ValidityInterval validityInterval) {
    return buildTx(
        txId,
        List.of(new Transaction.Input(filled(32, 0x01), 0)),
        List.of(),
        Certificates.NONE,
        Transaction.Collateral.NONE,
        validityInterval);
  }

  private static Transaction simpleTx(byte[] txId, List<Transaction.Input> inputs) {
    return buildTx(
        txId,
        inputs,
        List.of(),
        Certificates.NONE,
        Transaction.Collateral.NONE,
        Transaction.ValidityInterval.ALWAYS);
  }

  private static Transaction txWithRefAndCollateral(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Input> referenceInputs,
      Transaction.Collateral collateral) {
    return buildTx(
        txId,
        inputs,
        referenceInputs,
        Certificates.NONE,
        collateral == null ? Transaction.Collateral.NONE : collateral,
        Transaction.ValidityInterval.ALWAYS);
  }

  private static Transaction txWithCerts(
      byte[] txId, List<Transaction.Input> inputs, Certificates certs) {
    return buildTx(
        txId,
        inputs,
        List.of(),
        certs,
        Transaction.Collateral.NONE,
        Transaction.ValidityInterval.ALWAYS);
  }

  private static Transaction buildTx(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Input> referenceInputs,
      Certificates certs,
      Transaction.Collateral collateral,
      Transaction.ValidityInterval validityInterval) {
    return new Transaction(
        txId,
        inputs,
        List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(5_000_000L))),
        0L,
        0L,
        0L,
        certs,
        collateral,
        List.of(),
        validityInterval,
        MultiAsset.EMPTY,
        referenceInputs,
        -1,
        -1L,
        List.of(),
        List.of());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
