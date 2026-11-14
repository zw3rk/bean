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

import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.enterpriseAddress;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.filled;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.parentBody;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.plainBody;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.segregatedBlock;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.subBody;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.subTransaction;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.txOut;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>P30</b>): the phase-2 soak's carried UTxO follows every level of a Dijkstra
 * {@code sub_transactions} hierarchy, in either Dijkstra block-body shape.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: LEDGER runs the sub levels first ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:396-402}), and SUBUTXO applies
 * {@code updateUTxOAndInstantStake} to a sub level's own body when the top transaction is phase-2
 * valid and leaves the UTxO as it is when it is not ({@code Rules/SubUtxo.hs:258-265}): the level's
 * inputs are spent and its outputs are created under the id of its own body ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:620-625}, {@code txouts} at {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-157}). An invalid parent moves only
 * its own collateral. The Leios testnet's {@code d93c6546} is the same ({@code SubUtxo.hs:258-265},
 * {@code Ledger.hs:400-402}); the relays' {@code cardano-ledger-conway-1.22.1.0} has a stub SUBUTXO
 * ({@code SubUtxo.hs:168-170}, {@code pure state}) in an era it does not run, and the owner's
 * ruling for the Dijkstra era is to follow {@code d93c6546}. bean's production fold applies this
 * rule through {@code TxLevelProjection} ({@code consensus.utxo.UtxoBlockDiff#applyLevels}).
 *
 * <p>The defect: the soak decoded a Dijkstra block with the Conway decoder under whatever level
 * projection the process had armed (none in {@code GenesisReplayMain}), so a hierarchy body (key
 * 23) either refused the block or was left undecoded and skipped by the carry: its inputs stayed
 * and its outputs never appeared. A CIP-176 non-segregated body was split as a list of transaction
 * bodies and did not decode at all.
 *
 * <p>Each test seeds the carried UTxO with a plain Dijkstra block that creates outputs {@code
 * (funding, 0..2)}, then folds a block whose one transaction is a hierarchy: the parent spends
 * {@code (funding, 0)}, its one sub level spends {@code (funding, 1)}, and {@code (funding, 2)} is
 * the parent's collateral.
 */
final class Regression_p30_soak_carries_every_dijkstra_level {

  private static final byte[] ADDRESS = enterpriseAddress();
  private static final byte[] SEED_INPUT = filled(32, 0xC3);

  /** {@code {0: [seed#0], 1: [out, out, out], 2: fee}}: creates {@code (funding, 0..2)}. */
  private static final byte[] FUNDING =
      plainBody(
          SEED_INPUT,
          200_000L,
          txOut(ADDRESS, 3_000_000L),
          txOut(ADDRESS, 4_000_000L),
          txOut(ADDRESS, 5_000_000L));

  private static final byte[] FUNDING_ID = Blake2b.hash256(FUNDING);

  private static final byte[] SUB = subBody(FUNDING_ID, 1, txOut(ADDRESS, 4_000_000L));
  private static final byte[] SUB_ID = Blake2b.hash256(SUB);

  private static final byte[] PARENT =
      parentBody(
          FUNDING_ID,
          0,
          txOut(ADDRESS, 2_800_000L),
          200_000L,
          FUNDING_ID,
          2,
          txOut(ADDRESS, 4_500_000L),
          List.of(subTransaction(SUB)));
  private static final byte[] PARENT_ID = Blake2b.hash256(PARENT);

  private static Transaction.Input in(byte[] txId, int index) {
    return new Transaction.Input(txId, index);
  }

  private static Phase2GenesisSoak soakOf(
      BiFunction<List<byte[]>, Set<Integer>, byte[]> shape, boolean hierarchyValid) {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    observe(soak, shape.apply(List.of(FUNDING), Set.of()));
    observe(soak, shape.apply(List.of(PARENT), hierarchyValid ? Set.of() : Set.of(0)));
    return soak;
  }

  private static void observe(Phase2GenesisSoak soak, byte[] block) {
    soak.observeChunk(ImmutableChunk.blockSlices(MemorySegment.ofArray(block)));
  }

  @AfterEach
  void disarm() {
    TxLevelProjection.resetForTesting();
  }

  // ---- fails before the fix --------------------------------------------------------------------

  /**
   * In a process that armed the Dijkstra projection, the block decoded and the hierarchy was left
   * undecoded: the carry skipped it, so neither level spent or created anything.
   */
  @Test
  void aValidHierarchyIsCarriedWhenTheProcessArmedTheProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    assertEveryLevelCarried(soakOf(DijkstraHierarchyBlocks::segregatedBlock, true));
  }

  /** A valid hierarchy in a segregated ranking block spends and creates at both levels. */
  @Test
  void aValidHierarchyInASegregatedBlockIsCarriedAtEveryLevel() {
    assertEveryLevelCarried(soakOf(DijkstraHierarchyBlocks::segregatedBlock, true));
  }

  /** The same hierarchy in a CIP-176 non-segregated block. */
  @Test
  void aValidHierarchyInANonSegregatedBlockIsCarriedAtEveryLevel() {
    assertEveryLevelCarried(soakOf(DijkstraHierarchyBlocks::nonSegregatedBlock, true));
  }

  /** An invalid hierarchy moves only the parent's collateral, at no level its inputs or outputs. */
  @Test
  void anInvalidHierarchyMovesOnlyTheParentsCollateral() {
    for (BiFunction<List<byte[]>, Set<Integer>, byte[]> shape :
        List.<BiFunction<List<byte[]>, Set<Integer>, byte[]>>of(
            DijkstraHierarchyBlocks::segregatedBlock,
            DijkstraHierarchyBlocks::nonSegregatedBlock)) {
      Phase2GenesisSoak soak = soakOf(shape, false);
      assertNull(soak.carried(in(FUNDING_ID, 2)), "the parent's collateral is consumed");
      assertNotNull(soak.carried(in(FUNDING_ID, 0)), "the parent level's input is not spent");
      assertNotNull(soak.carried(in(FUNDING_ID, 1)), "the sub level's input is not spent");
      assertEquals(
          4_500_000L,
          soak.carried(in(PARENT_ID, 1)).coin(),
          "the collateral return, at the parent's id and index #outputs");
      assertNull(soak.carried(in(PARENT_ID, 0)), "the parent's output is not created");
      assertNull(soak.carried(in(SUB_ID, 0)), "the sub level's output is not created");
    }
  }

  // ---- the valid neighbour ---------------------------------------------------------------------

  /** A Dijkstra transaction without sub-transactions is carried as before. */
  @Test
  void aPlainDijkstraTransactionIsCarriedAsBefore() {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    observe(soak, segregatedBlock(List.of(FUNDING), Set.of()));
    assertEquals(3_000_000L, soak.carried(in(FUNDING_ID, 0)).coin());
    assertEquals(4_000_000L, soak.carried(in(FUNDING_ID, 1)).coin());
    assertEquals(5_000_000L, soak.carried(in(FUNDING_ID, 2)).coin());
  }

  /**
   * FR-M2: a single-level body whose key 14 holds a script guard {@code [1, hash]} is claimed by
   * the projection and left undecoded by the Conway decoder (the guard script must be judged, not
   * dropped). The soak still carries it: its input is spent and its output created, as the
   * production fold ({@code UtxoBlockDiff.applyTx}) does. Failed before the claim was carried.
   */
  @Test
  void aScriptGuardedSingleLevelTransactionIsCarried() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    byte[] guarded =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(FUNDING_ID)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(ADDRESS, 2_800_000L))
            .writeUInt(2)
            .writeUInt(200_000L)
            .writeUInt(14)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(filled(28, 0x77))
            .toByteArray();
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    observe(soak, segregatedBlock(List.of(FUNDING), Set.of()));
    observe(soak, segregatedBlock(List.of(guarded), Set.of()));
    assertNull(soak.carried(in(FUNDING_ID, 0)), "the guarded transaction's input is spent");
    assertEquals(
        2_800_000L,
        soak.carried(in(Blake2b.hash256(guarded), 0)).coin(),
        "its output is created");
  }

  private static void assertEveryLevelCarried(Phase2GenesisSoak soak) {
    assertNull(soak.carried(in(FUNDING_ID, 0)), "the parent level's input is spent");
    assertNull(soak.carried(in(FUNDING_ID, 1)), "the sub level's input is spent");
    assertNotNull(soak.carried(in(FUNDING_ID, 2)), "the unused collateral stays");
    assertEquals(
        2_800_000L, soak.carried(in(PARENT_ID, 0)).coin(), "the parent's output, at its id");
    assertEquals(
        4_000_000L,
        soak.carried(in(SUB_ID, 0)).coin(),
        "the sub level's output, at the sub body's own id");
    assertNull(soak.carried(in(PARENT_ID, 1)), "and never at the parent's id");
  }
}
