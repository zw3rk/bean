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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * D-ENV record size. Upstream {@code decodeRecordNamed} peeks for a bool and then checks the array
 * length: 4 when {@code is_valid} is present, 3 when it is not, or the break for an indefinite
 * encoding (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/Tx.hs} and {@code Dijkstra/Tx.hs}).
 *
 * <p>A definite 4-element envelope whose third item is null ({@code 84 body wits F6 F6}) is not
 * that shape. {@code peekTokenType} is not {@code TypeBool}, so the expected length is 3 and
 * {@code matchSize} rejects 4. The folds must all skip those bytes. A Dijkstra hierarchy whose
 * flag is the bool {@code false} fails the entry on every path: no collateral, no governance.
 */
final class Regression_d_env_record_size {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Body with one input (UTxO tombstone) and one InfoAction (governance table). */
  private static byte[] body() {
    return body((byte) 0x11, 1_000_000L);
  }

  private static byte[] body(byte marker, long deposit) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, marker))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("u") // anchor url: Url is text (BaseTypes.hs:679-686)
        .writeBytes(filled(32, 2))
        .toByteArray();
  }

  /** {@code [body, witness_set, null, null]} — definite 4, third item is not a bool. */
  private static byte[] fourWithNullInsteadOfBool(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(txBody)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  /** {@code [body, witness_set, is_valid, null]}. */
  private static byte[] fourWithBool(byte[] txBody, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(txBody)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  /** {@code [body, witness_set, false, null]}. */
  private static byte[] fourWithFalse(byte[] txBody) {
    return fourWithBool(txBody, false);
  }

  /** A body whose only effect on an invalid tx is collateral (keys 13 and 16). */
  private static byte[] collateralBody() {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x44))
        .writeUInt(0)
        .writeUInt(16)
        .writeEncoded(txOut())
        .toByteArray();
  }

  private static byte[] txOut() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0xA1))
        .writeUInt(500_000L)
        .toByteArray();
  }

  private static byte[] praosHeader(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0xC0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(0)
        .writeBytes(filled(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** Empty Conway ranking block, so the only bytes under test are the EB closure. */
  private static byte[] emptyConwayBlock(long slot) {
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeArrayHeader(5)
        .writeEncoded(praosHeader(slot))
        .writeEncoded(emptyArray)
        .writeEncoded(emptyArray)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .toByteArray();
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0xFF)));
  }

  /** Every body is a one-level hierarchy, so the Dijkstra entry path is the one under test. */
  private static TxLevelProjection hierarchy() {
    return new TxLevelProjection() {
      @Override
      public boolean isHierarchy(byte[] rawBody) {
        return true;
      }

      @Override
      public List<TxLevel> levelsOf(byte[] rawBody) {
        return List.of(
            new TxLevel(
                ConwayTx.txId(rawBody),
                rawBody,
                ConwayTx.decodeBody(rawBody),
                ConwayTx.rawOutputs(rawBody),
                true));
      }
    };
  }

  /**
   * (−) {@code 84 body wits F6 F6} is not a transaction the ledger accepts. Governance must not
   * table it, the UTxO hierarchy must not spend its input, and σ must count a drop instead of
   * folding the hierarchy. Today the three folds disagree: governance and the UTxO hierarchy
   * apply it, and σ's non-hierarchy {@code ConwayTx.decodeTransaction} rejects it.
   */
  @Test
  void aDefiniteEnvelopeWhoseThirdItemIsNotABoolIsSkippedByEveryFold() {
    byte[] txBody = body();
    byte[] bad = fourWithNullInsteadOfBool(txBody);
    byte[] block = emptyConwayBlock(40L);
    TxLevelProjection levels = hierarchy();

    GovernanceTracker gov = new GovernanceTracker();
    gov.applyCertifiedBlock(point(40L), block, List.of(bad));

    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.setTxLevelProjection(levels);
    sigma.applyBlock(point(40L), block, List.of(bad));

    ConwayBlockBody empty = ConwayShapedBody.of(BlockView.decode(block));
    Map<UtxoKey, UtxoLookup> utxo = UtxoBlockDiff.of(empty, List.of(bad), levels);

    assertAll(
        () ->
            assertEquals(
                0,
                gov.govState().tabledCount(),
                "governance folded 84 body wits F6 F6 (tabled "
                    + gov.govState().tabledCount()
                    + "); σ's Conway path and a non-hierarchy UTxO fold reject the same bytes"),
        () ->
            assertTrue(
                sigma.sigmaFoldCensus().total() >= 1,
                "σ folded the hierarchy (census "
                    + sigma.sigmaFoldCensus().total()
                    + ") instead of skipping the envelope the ledger rejects"),
        () ->
            assertTrue(
                utxo.isEmpty(),
                "UTxO hierarchy folded 84 body wits F6 F6 into " + utxo.keySet()));
  }

  /**
   * (−) A Dijkstra hierarchy with {@code is_valid=false} fails the entry. σ must not fall through
   * to collateral. The census is the evidence: a collateral fold succeeds and leaves it at zero.
   */
  @Test
  void aDijkstraHierarchyWithIsValidFalseIsNotFoldedAsCollateral() {
    byte[] bad = fourWithFalse(collateralBody());
    byte[] block = emptyConwayBlock(41L);
    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.setTxLevelProjection(hierarchy());
    sigma.applyBlock(point(41L), block, List.of(bad));

    GovernanceTracker gov = new GovernanceTracker();
    gov.applyCertifiedBlock(point(41L), block, List.of(bad));

    assertAll(
        () ->
            assertTrue(
                sigma.sigmaFoldCensus().total() >= 1,
                "σ applied collateral for a Dijkstra is_valid=false entry (census "
                    + sigma.sigmaFoldCensus().total()
                    + ")"),
        () ->
            assertEquals(
                0,
                gov.govState().tabledCount(),
                "governance collected a Dijkstra is_valid=false entry"));
  }

  /** (+) A well-formed 4-element {@code true} envelope still folds on all three paths. */
  @Test
  void aWellFormedTrueEnvelopeStillFolds() {
    byte[] txBody = body();
    byte[] good =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(txBody)
            .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
            .writeBool(true)
            .writeNull()
            .toByteArray();
    byte[] block = emptyConwayBlock(42L);
    TxLevelProjection levels = hierarchy();

    GovernanceTracker gov = new GovernanceTracker();
    gov.applyCertifiedBlock(point(42L), block, List.of(good));

    ConwayBlockBody empty = ConwayShapedBody.of(BlockView.decode(block));
    Map<UtxoKey, UtxoLookup> utxo = UtxoBlockDiff.of(empty, List.of(good), levels);

    assertEquals(1, gov.govState().tabledCount(), "a real is_valid=true envelope still tables");
    assertEquals(1, utxo.size(), "and the UTxO hierarchy still spends its input");
    assertTrue(utxo.containsValue(UtxoLookup.TOMBSTONE));
  }

  /**
   * A certified closure with one Dijkstra {@code is_valid=false} entry and one good entry. The
   * false entry raises the same failure the UTxO fold skips per transaction. The composite must
   * still apply the block: the good entry is folded by UTxO, σ and governance, the bad entry by
   * none, and a later block still applies (follow is not wedged).
   */
  @Test
  void aCertifiedClosureSkipsOnlyTheBadEntryAndDoesNotWedgeFollow() {
    byte[] goodBody = body((byte) 0x11, 1_000_000L);
    byte[] badBody = body((byte) 0x22, 2_000_000L);
    byte[] good = fourWithBool(goodBody, true);
    byte[] bad = fourWithFalse(badBody);
    byte[] block = emptyConwayBlock(50L);
    byte[] next = emptyConwayBlock(51L);
    TxLevelProjection levels = hierarchy();

    UtxoFold utxo = new UtxoFold(levels);
    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.setTxLevelProjection(levels);
    GovernanceTracker gov = new GovernanceTracker();
    BlockSink sink = new CompositeBlockSink(List.of(utxo, sigma, gov));

    sink.applyCertifiedBlock(point(50L), block, List.of(bad, good));

    assertAll(
        () ->
            assertEquals(
                50L,
                sigma.appliedPoint().orElseThrow().slot(),
                "the certified block must commit; a rethrow wedges follow"),
        () ->
            assertEquals(
                1,
                gov.govState().tabledCount(),
                "governance must table the good entry and not the false one"),
        () ->
            assertTrue(
                gov.govState().proposal(new Governance.GovActionId(ConwayTx.txId(goodBody), 0))
                    .isPresent(),
                "the good proposal is folded"),
        () ->
            assertFalse(
                gov.govState().proposal(new Governance.GovActionId(ConwayTx.txId(badBody), 0))
                    .isPresent(),
                "the is_valid=false proposal must not be collected"),
        () ->
            assertTrue(
                utxo.diff.containsKey(new UtxoKey(filled(32, 0x11), 0)),
                "UTxO folds the good entry's spend"),
        () ->
            assertFalse(
                utxo.diff.containsKey(new UtxoKey(filled(32, 0x22), 0)),
                "UTxO must skip the false entry"),
        () ->
            assertTrue(
                sigma.sigmaFoldCensus().total() >= 1,
                "σ counts the false entry instead of aborting the block"));

    sink.applyCertifiedBlock(point(51L), next, List.of());
    assertEquals(
        51L,
        sigma.appliedPoint().orElseThrow().slot(),
        "the next block still applies — follow was not wedged on the bad entry");
  }

  /** The UTxO fold the live sink runs: {@link UtxoBlockDiff#of}, one diff per applied block. */
  private static final class UtxoFold implements BlockSink {
    private final TxLevelProjection levels;
    private Map<UtxoKey, UtxoLookup> diff = Map.of();
    private LedgerPoint at;

    UtxoFold(TxLevelProjection levels) {
      this.levels = levels;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applyBlock(point, rawBlock, List.of());
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      BlockView view = BlockView.decode(rawBlock);
      if (!view.isParsed()) {
        return;
      }
      diff = UtxoBlockDiff.of(ConwayShapedBody.of(view), endorserBlockTxBodies, levels);
      at = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      at = point;
      diff = Map.of();
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.ofNullable(at);
    }
  }
}
