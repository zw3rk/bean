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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.GenesisAccounting.PreConwayConfig;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.ConwayGenesisParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Offline synthetic ground-truth tests for {@link PreConwayUpdateFold} (task&nbsp;T5.4-G): a
 * hand-built pre-Conway network with a chosen (k, f, updateQuorum) drives the UPEC tally + the
 * cross-era hard-fork translation, and each expected pparams array is <em>hand-computed</em> — no
 * snapshot, no oracle. Covers the genesis-quorum edges (quorum reached / quorum − 1 / tail-window
 * routing), the protocolVersion bump crossing Alonzo→Babbage (the single ÷8 on coins-per-UTxO), the
 * decentralisation-d sink, and the rollback snapshot/restore the projection relies on.
 */
final class PreConwayUpdateFoldTest {

  // A synthetic network: k = 10, f = 1/2 ⇒ stabilityWindow = ceiling(3·10 / (1/2)) = 60, so the
  // UPEC tail-window cutoff is 2·60 = 120 slots before the next epoch boundary. epochLength = 1000
  // (firstSlot(e) = e·1000), so the tail window is comfortably inside each epoch.
  private static final long K = 10;
  private static final Ratio F = Ratio.of(1, 2);
  private static final long QUORUM = 3;
  private static final long EPOCH_LEN = 1000;
  private static final LongUnaryOperator FIRST_SLOT = e -> e * EPOCH_LEN;
  private static final PreConwayConfig CONFIG = new PreConwayConfig(K, F, QUORUM);

  // Preview-realistic hard-fork launch defaults (per-word coins-per-UTxO).
  private static final long COINS_PER_UTXO_WORD = 34482; // ÷8 = 4310 at Alonzo→Babbage

  private static AlonzoGenesisParams alonzo() {
    return new AlonzoGenesisParams(
        COINS_PER_UTXO_WORD,
        HardForkPParams.emptyCostModels(),
        Ratio.of(577, 10_000),
        Ratio.of(721, 10_000_000),
        10_000_000L,
        10_000_000_000L,
        50_000_000L,
        40_000_000_000L,
        5_000L,
        150L,
        3L);
  }

  private static ConwayGenesisParams conway() {
    List<Ratio> pool = List.of(zero(), half(), half(), half(), half());
    List<Ratio> drep =
        List.of(zero(), half(), half(), half(), half(), half(), half(), half(), half(), half());
    return new ConwayGenesisParams(pool, drep, 0L, 365L, 30L, 100_000_000_000L, 500_000_000L, 20L);
  }

  private static Ratio zero() {
    return Ratio.of(0, 1);
  }

  private static Ratio half() {
    return Ratio.of(1, 2);
  }

  /** A synthetic Shelley 18-slot seed array with distinct, trackable slot values. */
  private static byte[] shelleySeed() {
    CborWriter w = new CborWriter(128).writeArrayHeader(18);
    w.writeUInt(44); // 0 minFeeA
    w.writeUInt(155_381); // 1 minFeeB
    w.writeUInt(65_536); // 2 maxBlockBodySize
    w.writeUInt(16_384); // 3 maxTxSize
    w.writeUInt(1_100); // 4 maxBlockHeaderSize
    w.writeUInt(2_000_000); // 5 keyDeposit
    w.writeUInt(500_000_000); // 6 poolDeposit
    w.writeUInt(18); // 7 eMax
    w.writeUInt(150); // 8 nOpt
    rational(w, Ratio.of(3, 10)); // 9 a0
    rational(w, Ratio.of(3, 1000)); // 10 rho
    rational(w, Ratio.of(2, 10)); // 11 tau
    rational(w, Ratio.of(1, 1)); // 12 d (fully federated at Shelley launch)
    w.writeArrayHeader(1).writeUInt(0); // 13 extraEntropy: neutral nonce [0]
    w.writeUInt(2); // 14 protocolVersion.major (Shelley = 2)
    w.writeUInt(0); // 15 protocolVersion.minor
    w.writeUInt(1_000_000); // 16 minUTxOValue
    w.writeUInt(340_000_000); // 17 minPoolCost
    return w.toByteArray();
  }

  private static void rational(CborWriter w, Ratio r) {
    w.writeTag(30).writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  private static PreConwayUpdateFold seed() {
    return PreConwayUpdateFold.seed(shelleySeed(), CONFIG, alonzo(), conway(), FIRST_SLOT);
  }

  // ---- update-proposal builders ----------------------------------------------------------------

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] protoVer(long major, long minor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(major).writeUInt(minor).toByteArray();
  }

  private static byte[] tag30(Ratio r) {
    return new CborWriter()
        .writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(r.numerator())
        .writeInteger(r.denominator())
        .toByteArray();
  }

  /** A {@code protocol_param_update} decoded from {int key → raw value bytes} (sorted-key CBOR). */
  private static ParamsUpdate paramsUpdate(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> e : new TreeMap<>(fields).entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return UpdateProposals.decodeParamsUpdate(w.toByteArray());
  }

  /** An {@code Update}: {@code targetEpoch} + the given genesis keys all proposing {@code pu}. */
  private static Update update(long targetEpoch, ParamsUpdate pu, String... genesisKeys) {
    Map<String, ParamsUpdate> m = new LinkedHashMap<>();
    for (String k : genesisKeys) {
      m.put(k, pu);
    }
    return new Update(m, targetEpoch);
  }

  private static long uintAt(byte[] array, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    for (int i = 0; i < index && i < n; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  private static int slotCount(byte[] array) {
    return (int) new CborReader(MemorySegment.ofArray(array)).readArrayHeader();
  }

  // ---- genesis-quorum edges --------------------------------------------------------------------

  @Test
  void quorumReachedAppliesTheWinnerAtTheBoundary() {
    PreConwayUpdateFold fold = seed();
    // 3 genesis keys (== quorum) propose the SAME minFeeA=99 change in epoch 0, targeting epoch 0,
    // early (slot 10 < tooLate = 1000 − 120 = 880).
    ParamsUpdate pu = paramsUpdate(Map.of(0, uint(99)));
    fold.collect(update(0, pu, "aa", "bb", "cc"), 10, 0);
    PreConwayUpdateFold.BoundaryResult r = fold.atEpochBoundary(0);
    assertTrue(r.winnerApplied(), "3 identical votes clear the quorum of 3");
    assertEquals(99, uintAt(fold.currentArray(), 0), "minFeeA overwritten by the quorum winner");
    assertEquals(155_381, uintAt(fold.currentArray(), 1), "untouched field kept");
  }

  @Test
  void quorumMinusOneDoesNotApply() {
    PreConwayUpdateFold fold = seed();
    // Only 2 of the 3 required genesis keys propose the change → no winner → array unchanged.
    ParamsUpdate pu = paramsUpdate(Map.of(0, uint(99)));
    fold.collect(update(0, pu, "aa", "bb"), 10, 0);
    byte[] before = fold.currentArray();
    PreConwayUpdateFold.BoundaryResult r = fold.atEpochBoundary(0);
    assertFalse(r.winnerApplied(), "2 votes is below the quorum of 3");
    assertArrayEquals(before, fold.currentArray(), "sub-quorum leaves the array byte-identical");
  }

  @Test
  void tailWindowProposalTakesEffectOneEpochLater() {
    PreConwayUpdateFold fold = seed();
    // A proposal in epoch 0 AFTER the tail-window cutoff (slot 950 ≥ tooLate 880) can only take
    // effect next epoch, so it targets epoch 1 and routes into futureProposals.
    ParamsUpdate pu = paramsUpdate(Map.of(0, uint(77)));
    fold.collect(update(1, pu, "aa", "bb", "cc"), 950, 0);
    // Boundary 0→1: the tail-window proposal is only PROMOTED here (was in futureProposals), so no
    // winner yet — the array is unchanged.
    assertFalse(fold.atEpochBoundary(0).winnerApplied(), "tail-window proposal not tallied yet");
    assertEquals(44, uintAt(fold.currentArray(), 0), "still the seed minFeeA after boundary 0→1");
    // Boundary 1→2: now those promoted proposals are the current-epoch set and win.
    assertTrue(fold.atEpochBoundary(1).winnerApplied(), "promoted proposal wins one epoch later");
    assertEquals(77, uintAt(fold.currentArray(), 0), "minFeeA applied at the later boundary");
  }

  // ---- the protocolVersion bump crossing Alonzo→Babbage (the single ÷8) ------------------------

  @Test
  void protocolVersionBumpCrossesAlonzoToBabbageWithTheSingleDivideByEight() {
    PreConwayUpdateFold fold = seed();
    // Walk the seed Shelley array up to Alonzo shape: observe an Alonzo block, then tick the three
    // identity/param hard forks (Shelley→Allegra→Mary→Alonzo), one per boundary.
    fold.observeBlockEra(5); // Alonzo floor major
    fold.atEpochBoundary(0); // Shelley→Allegra
    fold.atEpochBoundary(1); // Allegra→Mary
    fold.atEpochBoundary(2); // Mary→Alonzo (adds the 8 Alonzo fields; coinsPerUTxOWord per-word)
    byte[] alonzoArray = fold.currentArray();
    assertEquals(25, slotCount(alonzoArray), "Alonzo shape has 25 slots");
    assertEquals(COINS_PER_UTXO_WORD, uintAt(alonzoArray, 17), "coinsPerUTxOWord stays per-word");

    // Now the real hard fork: a quorum update in epoch 3 bumps protocolVersion to Babbage [7,0],
    // and
    // an Alonzo block of the next epoch is Babbage — so the boundary applies the update (pv → 7,0
    // in
    // the Alonzo slots) THEN alonzoToBabbage (÷8 on coins-per-UTxO).
    fold.observeBlockEra(7); // Babbage floor major
    ParamsUpdate pu = paramsUpdate(Map.of(14, protoVer(7, 0)));
    fold.collect(update(3, pu, "aa", "bb", "cc"), 3010, 3);
    PreConwayUpdateFold.BoundaryResult r = fold.atEpochBoundary(3);
    assertTrue(r.winnerApplied(), "the pv-bump update cleared quorum");
    assertTrue(r.hardForkApplied(), "the boundary crossed into Babbage");

    byte[] babbage = fold.currentArray();
    // Hand-computed Babbage 23-slot expectations:
    assertEquals(23, slotCount(babbage), "Babbage shape has 23 slots (d + extraEntropy dropped)");
    assertEquals(7, uintAt(babbage, 12), "pv major → Babbage slot 12 = 7 (from the update)");
    assertEquals(0, uintAt(babbage, 13), "pv minor → Babbage slot 13 = 0");
    assertEquals(4_310, uintAt(babbage, 15), "coinsPerUTxOByte = 34482 / 8 (the single ÷8)");
    assertFalse(fold.arrayIsConway(), "still Babbage, not Conway");
  }

  @Test
  void walksAllTheWayToADecodableConwayArray() {
    PreConwayUpdateFold fold = seed();
    // Observe a Conway block and tick the five shape-changing hard forks (one per boundary):
    // Shelley→Allegra→Mary→Alonzo→Babbage→Conway.
    fold.observeBlockEra(9); // Conway floor major
    for (long e = 0; e < 5; e++) {
      fold.atEpochBoundary(e);
    }
    assertTrue(fold.arrayIsConway(), "reached Conway shape");
    byte[] conwayArray = fold.currentArray();
    // Babbage→Conway produces the 30-slot Conway LAUNCH array (indices 0–29); the 31st slot
    // (minFeeRefScriptCostPerByte, idx 30) is a later Conway addition owned by the #71
    // ParameterChange path, not the pre-Conway hard fork — so the fold stops at 30 here.
    assertEquals(30, slotCount(conwayArray), "Babbage→Conway launch array is 30 slots");
    // The raw governance slots carry the Conway launch defaults byte-exactly (idx 24..29).
    assertEquals(100_000_000_000L, uintAt(conwayArray, 27), "govActionDeposit at Conway slot 27");
    assertEquals(500_000_000L, uintAt(conwayArray, 28), "dRepDeposit at slot 28");
    assertEquals(20L, uintAt(conwayArray, 29), "dRepActivity at slot 29");
    // It decodes through the SAME loader path the snapshot uses; the pre-cost-model fields (idx
    // 0..14) are read directly (the later-era fields need the 31st slot — the #71 handoff).
    var pp = SnapshotLoader.protocolParamsFromArray(conwayArray);
    assertEquals(44, pp.minFeeA(), "Shelley scalar survived the whole walk");
    assertEquals(4_310, pp.coinsPerUtxoByte(), "Babbage per-byte value survived to Conway");
    // A no-op boundary after Conway leaves the array byte-identical (the pre-Conway fold is done).
    assertFalse(fold.atEpochBoundary(5).changed(), "no further pre-Conway change past Conway");
    assertArrayEquals(conwayArray, fold.currentArray(), "array frozen once Conway is reached");
  }

  // ---- the decentralisation-d sink -------------------------------------------------------------

  @Test
  void enactedDFeedsTheDecentralisationSchedule() {
    PreConwayUpdateFold fold = seed();
    // Genesis d = 1 at epoch 0.
    assertEquals(Ratio.of(1, 1), fold.asDecentralisationSchedule().decentralisationForEpoch(0));
    // A quorum update in epoch 0 ramps d down to 0.9; it takes effect for epoch 1 onward.
    ParamsUpdate pu = paramsUpdate(Map.of(12, tag30(Ratio.of(9, 10))));
    fold.collect(update(0, pu, "aa", "bb", "cc"), 10, 0);
    fold.atEpochBoundary(0);
    assertEquals(
        Ratio.of(1, 1),
        fold.asDecentralisationSchedule().decentralisationForEpoch(0),
        "epoch 0 still the genesis d");
    assertEquals(
        Ratio.of(9, 10),
        fold.asDecentralisationSchedule().decentralisationForEpoch(1),
        "epoch 1 onward uses the enacted d");
  }

  // ---- rollback snapshot/restore ---------------------------------------------------------------

  @Test
  void snapshotRestoreRevertsAnAppliedBoundary() {
    PreConwayUpdateFold fold = seed();
    // Snapshot the pristine seed, apply a quorum winner, then restore — the change must vanish.
    PreConwayUpdateFold.Snapshot before = fold.snapshot();
    byte[] pristine = fold.currentArray();
    ParamsUpdate pu = paramsUpdate(Map.of(0, uint(123)));
    fold.collect(update(0, pu, "aa", "bb", "cc"), 10, 0);
    fold.atEpochBoundary(0);
    assertEquals(123, uintAt(fold.currentArray(), 0), "winner applied before the rollback");

    fold.restore(before);
    assertArrayEquals(pristine, fold.currentArray(), "restore reverts the applied update");
    assertEquals(
        Ratio.of(1, 1),
        fold.asDecentralisationSchedule().decentralisationForEpoch(1),
        "the decentralisation schedule reverted too");
    // And the reverted tally state re-applies deterministically: re-driving the same boundary
    // yields
    // the same result (the pending proposals were reverted, so nothing wins now).
    assertFalse(fold.atEpochBoundary(0).winnerApplied(), "no pending proposals after the restore");
  }
}
