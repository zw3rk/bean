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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.FixtureTxLevels;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>The UTxO half of the Dijkstra {@code sub_transactions} fold</b> — {@link UtxoBlockDiff}
 * applies every level of a hierarchy, and files each level's outputs under <b>that level's own</b>
 * TxId.
 *
 * <p>Both states are pinned in this file, deliberately:
 *
 * <ul>
 *   <li><b>RED</b> — under {@link TxLevelProjection#CONWAY} (which is what the fold ran with before
 *       this increment, and what it still runs with on a node that never arms a projection) the
 *       whole transaction is skipped: the strict Conway decoder refuses body key 23, {@code
 *       ConwayBlockBody} contains that refusal, and {@code applyTx} drops the entry. The sub
 *       level's input stays unspent and its output never appears.
 *   <li><b>GREEN</b> — under a projection that reports the levels, every level's spends tombstone
 *       and every level's creates appear, each at its own id.
 * </ul>
 *
 * <p><b>The ids are computed here.</b> Reading an expected id back from the projection under test
 * would make the assertion tautological — a fold and a projection that agreed on the WRONG id would
 * both pass, which is precisely the silent divergence {@code
 * lode/plan/dijkstra-sub-transaction-fold.md} §1.2 exists to prevent. Every id below is {@code
 * Blake2b.hash256} of the fixture's own bytes.
 *
 * <p><b>Teeth:</b> file a sub level's outputs under the parent id and {@link
 * #theSubLevelsOutputIsNotFiledUnderTheParentId()} fails; drop the level loop and the RED case's
 * assertions start passing for the GREEN case.
 */
final class UtxoBlockDiffSubTransactionFoldTest {

  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();
  private static final byte[] PARENT_INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_A_INPUT = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] SUB_B_INPUT = DijkstraSubTxWire.filled(32, 0xC3);
  private static final byte[] COLLATERAL_INPUT = DijkstraSubTxWire.filled(32, 0xD4);

  // ---------------------------------------------------------------------------------------------
  // RED — the behaviour before this increment, kept as a pin
  // ---------------------------------------------------------------------------------------------

  @Test
  void withoutALevelProjectionTheWholeHierarchyIsSkipped() {
    Fixture f = oneSubLevel();

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(f.body(), TxLevelProjection.CONWAY);

    assertTrue(
        diff.isEmpty(),
        "the Conway decoder refuses body key 23, so the contained transaction is dropped whole —"
            + " neither level's spends nor its creates reach the UTxO");
  }

  // ---------------------------------------------------------------------------------------------
  // GREEN — every level, each under its own id
  // ---------------------------------------------------------------------------------------------

  @Test
  void everyLevelSpendsItsInputsAndCreatesItsOutputs() {
    Fixture f = oneSubLevel();

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(f.body(), f.levels());

    assertEquals(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(PARENT_INPUT, 0)),
        "the parent level's input is spent");
    assertEquals(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(SUB_A_INPUT, 0)),
        "the SUB level's input is spent — this is the spend the old fold never applied");
    assertInstanceOf(
        UtxoLookup.Present.class,
        diff.get(new UtxoKey(f.parentTxId(), 0)),
        "the parent level's output is created under the parent id");
    assertInstanceOf(
        UtxoLookup.Present.class,
        diff.get(new UtxoKey(f.subTxIds().get(0), 0)),
        "the SUB level's output is created under the SUB body's own id");
    assertEquals(4, diff.size(), "two spends and two creates, and nothing else");
  }

  @Test
  void theSubLevelsOutputIsNotFiledUnderTheParentId() {
    Fixture f = oneSubLevel();

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(f.body(), f.levels());

    // The parent has exactly one output, at index 0. A fold that wrongly attributed the sub level's
    // output to the PARENT id would file it at (parentTxId, 1) — internally consistent, and wrong.
    assertFalse(
        diff.containsKey(new UtxoKey(f.parentTxId(), 1)),
        "a sub level's output must NEVER be keyed under the parent's id (State/UTxO.hs:158)");
    assertFalse(
        java.util.Arrays.equals(f.parentTxId(), f.subTxIds().get(0)),
        "the fixture must distinguish the two ids, or the assertion above is vacuous");
  }

  @Test
  void theSubLevelsOutputBytesAreServedVerbatim() {
    Fixture f = oneSubLevel();

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(f.body(), f.levels());

    UtxoLookup.Present created =
        assertInstanceOf(
            UtxoLookup.Present.class, diff.get(new UtxoKey(f.subTxIds().get(0), 0)));
    assertArrayEquals(
        DijkstraSubTxWire.txOut(ADDRESS, 1_000_000),
        created.value(),
        "the served entry must be the block's own TxOut bytes, never a re-encoding");
  }

  @Test
  void twoSubLevelsBothFoldAndEachKeepsItsOwnId() {
    Fixture f = twoSubLevels();

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(f.body(), f.levels());

    assertEquals(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(SUB_A_INPUT, 0)));
    assertEquals(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(SUB_B_INPUT, 0)));
    assertInstanceOf(UtxoLookup.Present.class, diff.get(new UtxoKey(f.subTxIds().get(0), 0)));
    assertInstanceOf(UtxoLookup.Present.class, diff.get(new UtxoKey(f.subTxIds().get(1), 0)));
    assertEquals(6, diff.size(), "three spends and three creates");
  }

  // ---------------------------------------------------------------------------------------------
  // is_valid = false — no UTxO effect at ANY level; only the parent's collateral moves
  // ---------------------------------------------------------------------------------------------

  @Test
  void anInvalidHierarchyMovesOnlyTheParentsCollateral() {
    Fixture f = oneSubLevelWithParentCollateral();

    ConwayBlockBody body =
        ConwayBlockBody.decode(
            com.zw3rk.bean.consensus.SegwitBlock.decode(
                    DijkstraSubTxWire.dijkstraRankingBlock(
                        7L, DijkstraSubTxWire.ISSUER_VKEY, List.of(f.parentBody()), List.of(0)))
                .segments(),
            false,
            DIJKSTRA_DECODER_VERSION,
            f.levels());
    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(body, f.levels());

    assertFalse(body.transactions().get(0).valid(), "the fixture must really be phase-2-invalid");
    assertEquals(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(COLLATERAL_INPUT, 0)),
        "the parent's collateral is consumed");
    assertFalse(
        diff.containsKey(new UtxoKey(SUB_A_INPUT, 0)),
        "the SUB level's spend must NOT apply — the parent's is_valid reaches every level"
            + " (Rules/Ledger.hs:384 → SubLedger.hs:291 → SubUtxo.hs:265-278)");
    assertFalse(
        diff.containsKey(new UtxoKey(f.subTxIds().get(0), 0)),
        "the SUB level's output must NOT be created on an invalid hierarchy");
    assertFalse(
        diff.containsKey(new UtxoKey(PARENT_INPUT, 0)),
        "the parent's regular input must NOT be spent on an invalid hierarchy");
    assertInstanceOf(
        UtxoLookup.Present.class,
        diff.get(new UtxoKey(f.parentTxId(), 1)),
        "the collateral return lands at index |outputs| = 1 (the Babbage rule), at the PARENT id");
    assertEquals(2, diff.size(), "the collateral spend and the collateral return, nothing else");
  }

  // ---------------------------------------------------------------------------------------------
  // a projection that refuses the hierarchy
  // ---------------------------------------------------------------------------------------------

  @Test
  void aRefusedHierarchyFoldsNothingAndDoesNotPropagate() {
    Fixture f = oneSubLevel();
    TxLevelProjection refusing =
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return f.levels().isHierarchy(rawBody);
          }

          @Override
          public List<TxLevel> levelsOf(byte[] rawBody) {
            throw new IllegalStateException("withdrawal on a Dijkstra sub-transaction (#204)");
          }
        };

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(f.body(), refusing);

    assertTrue(
        diff.isEmpty(),
        "a refused hierarchy is skipped whole — never half-applied, and never propagated out of"
            + " the fold (the σ census counts the same transaction and quarantines forging)");
  }

  // ---------------------------------------------------------------------------------------------
  // the Endorser-Block route — where the magic-164 payload actually arrived first
  // ---------------------------------------------------------------------------------------------

  @Test
  void anEndorserBlockClosureEntryCarryingAHierarchyFoldsEveryLevel() {
    Fixture f = oneSubLevel();
    byte[] standalone = DijkstraSubTxWire.tx3(f.parentBody(), DijkstraSubTxWire.emptyWitnessSet());

    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(emptyBlockBody(), List.of(standalone), f.levels());

    assertEquals(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(SUB_A_INPUT, 0)));
    assertInstanceOf(UtxoLookup.Present.class, diff.get(new UtxoKey(f.subTxIds().get(0), 0)));
    assertFalse(diff.containsKey(new UtxoKey(f.parentTxId(), 1)), "never under the parent id");
  }

  @Test
  void aBareBodyEndorserEntryCarryingAHierarchyFoldsEveryLevel() {
    Fixture f = oneSubLevel();

    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(emptyBlockBody(), List.of(f.parentBody()), f.levels());

    assertEquals(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(SUB_A_INPUT, 0)));
    assertInstanceOf(UtxoLookup.Present.class, diff.get(new UtxoKey(f.subTxIds().get(0), 0)));
  }

  // ---------------------------------------------------------------------------------------------
  // non-Dijkstra behaviour is untouched
  // ---------------------------------------------------------------------------------------------

  @Test
  void aBlockWithNoHierarchyFoldsIdenticallyWithAndWithoutAProjection() {
    byte[] plain = DijkstraSubTxWire.conwayShapedBody(PARENT_INPUT, 0, ADDRESS, 2_000_000, 200_000);
    ConwayBlockBody body = blockBodyOf(TxLevelProjection.CONWAY, plain);
    Fixture f = oneSubLevel(); // a projection that knows about a DIFFERENT body

    assertEquals(
        UtxoBlockDiff.of(body, TxLevelProjection.CONWAY).keySet(),
        UtxoBlockDiff.of(body, f.levels()).keySet(),
        "a body with no key 23 must take exactly the path it always took");
    assertInstanceOf(
        UtxoLookup.Present.class,
        UtxoBlockDiff.of(body, f.levels()).get(new UtxoKey(Blake2b.hash256(plain), 0)));
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------------------------

  /** A declared hierarchy plus the block that carries it and the ids this test computed itself. */
  private record Fixture(
      byte[] parentBody, List<byte[]> subBodies, FixtureTxLevels levels, ConwayBlockBody body) {

    byte[] parentTxId() {
      return Blake2b.hash256(parentBody);
    }

    List<byte[]> subTxIds() {
      return subBodies.stream().map(Blake2b::hash256).toList();
    }
  }

  private static Fixture oneSubLevel() {
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    return fixture(
        Map.of(
            0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)),
            2, uint(200_000)),
        List.of(subA));
  }

  private static Fixture twoSubLevels() {
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    byte[] subB = DijkstraSubTxWire.subTransactionBody(SUB_B_INPUT, 0, ADDRESS, 1_500_000);
    return fixture(
        Map.of(
            0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)),
            2, uint(200_000)),
        List.of(subA, subB));
  }

  /** As {@link #oneSubLevel()} but the parent also carries collateral (keys 13 and 16). */
  private static Fixture oneSubLevelWithParentCollateral() {
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    return fixture(
        Map.of(
            0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)),
            2, uint(200_000),
            13, DijkstraSubTxWire.inputSet(COLLATERAL_INPUT, 0),
            16, DijkstraSubTxWire.txOut(ADDRESS, 500_000)),
        List.of(subA));
  }

  /**
   * Build the parent body from {@code conwayKeys} twice — once with key 23 (the real body, whose
   * hash is the parent id) and once without (the twin the strict Conway decoder can read) — and
   * wrap the real one in a Dijkstra ranking block.
   */
  private static Fixture fixture(Map<Integer, byte[]> conwayKeys, List<byte[]> subBodies) {
    java.util.Map<Integer, byte[]> withSubs = new java.util.TreeMap<>(conwayKeys);
    withSubs.put(
        23,
        DijkstraSubTxWire.subTransactionSet(
            subBodies.stream().map(DijkstraSubTxWire::subTransaction).toList()));
    byte[] parentBody = DijkstraSubTxWire.body(withSubs);
    byte[] twin = DijkstraSubTxWire.body(conwayKeys);
    FixtureTxLevels levels =
        new FixtureTxLevels(new FixtureTxLevels.Hierarchy(parentBody, twin, subBodies));
    return new Fixture(parentBody, subBodies, levels, blockBodyOf(levels, parentBody));
  }

  /** The decoder version of a Dijkstra block ({@code eraProtVerLow @DijkstraEra}). */
  private static final int DIJKSTRA_DECODER_VERSION = 12;

  /**
   * The body of a Dijkstra ranking block, decoded as the Dijkstra block it is: {@code levels} is
   * the era judge of a transaction the Conway decoder refuses (a block one of whose transactions no
   * era decoder reads is refused, {@code ConwayBlockBody#pair}).
   */
  private static ConwayBlockBody blockBodyOf(TxLevelProjection levels, byte[]... txBodies) {
    return ConwayBlockBody.decode(
        com.zw3rk.bean.consensus.SegwitBlock.decode(
                DijkstraSubTxWire.dijkstraRankingBlock(7L, List.of(txBodies)))
            .segments(),
        false,
        DIJKSTRA_DECODER_VERSION,
        levels);
  }

  private static ConwayBlockBody emptyBlockBody() {
    return blockBodyOf(TxLevelProjection.CONWAY);
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }
}
