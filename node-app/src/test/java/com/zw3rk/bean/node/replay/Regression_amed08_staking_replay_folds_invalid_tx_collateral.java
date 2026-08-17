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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * A-MED-08 (2026-08-17 pre-publication catalogue) — {@link MultiEraStakingReplay} skipped
 * phase-2-invalid transactions <b>entirely</b>, dropping their collateral consumption and
 * collateral-return production from the from-genesis stake fold. That is the #159 class the live
 * {@code LedgerState} path already fixes ({@code applyInvalidTransactionCollateral}), so the
 * boot-replayed mark/set/go snapshots diverged from live-follow on any chain containing a
 * phase-2-failed transaction — and an under-counted σ false-rejects marginal leadership blocks
 * (#158/#159).
 *
 * <p>A failed-script transaction still mutates the UTxO: its collateral inputs are consumed and
 * (Babbage rule) a collateral-return output is produced at index = the number of regular outputs. Its
 * regular inputs/outputs, certificates and stated fee are NOT applied.
 *
 * <p>Driven over the real Babbage fixture whose transaction index 0 <b>is</b> declared phase-2
 * invalid (the same block {@code UtxoProjectionTest} uses for the UTxO half).
 */
final class Regression_amed08_staking_replay_folds_invalid_tx_collateral {

  /** The collateral input the fixture's invalid transaction forfeits. */
  private static final Transaction.Input COLLATERAL =
      new Transaction.Input(
          HexFormat.of()
              .parseHex("3af629a5cd75f76d0cc21172e1193b85f199ca78e837c3965d77d7d6bc90206b"),
          0);

  private static final long COLLATERAL_COIN = 5_000_000L;

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        Regression_amed08_staking_replay_folds_invalid_tx_collateral.class.getResourceAsStream(
            "/block/preview-babbage-block-invalid.cbor")) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/preview-babbage-block-invalid.cbor");
      }
      return in.readAllBytes();
    }
  }

  /** A base address (payment ‖ staking) whose staking credential is {@code stakeByte} repeated. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Credential stakeCredential(int stakeByte) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) stakeByte);
    return Credential.keyHash(h);
  }

  /** The fixture's phase-2-invalid transaction, decoded with the Babbage (pre-Conway) domain. */
  private static Transaction invalidTx(SegwitBlock block) {
    Set<Integer> invalid = ConwayTx.decodeInvalidTransactions(block.segments().get(3));
    assertEquals(Set.of(0), invalid, "precondition: transaction 0 is declared phase-2 invalid");
    return ConwayTx.decodeBody(
        ConwayTx.rawItems(block.segments().get(0)).get(0), /* preConway= */ true);
  }

  // ------------------------------------------------------------- the defect (RED before the fix)

  @Test
  void theInvalidTransactionsCollateralIsConsumedFromSigma() throws IOException {
    byte[] raw = fixture();
    LedgerState ls = new LedgerState();
    // Seed the forfeited collateral input as a STAKE-BEARING output, so its loss is visible in σ.
    ls.seedUtxo(COLLATERAL, baseAddress(0x55), COLLATERAL_COIN);
    assertEquals(
        COLLATERAL_COIN,
        ls.utxoStakeOf(stakeCredential(0x55)),
        "precondition: the collateral input contributes σ before the block");

    MultiEraStakingReplay.applyBlock(ls, raw);

    assertEquals(
        0L,
        ls.utxoStakeOf(stakeCredential(0x55)),
        "a phase-2-invalid transaction's collateral MUST leave σ — skipping the transaction left it"
            + " counted, so the boot fold's σ diverged from live-follow (#159)");
    assertEquals(
        0L,
        ls.sigmaFoldCensus().dropped() + ls.sigmaFoldCensus().partial(),
        "the collateral fold is clean — no σ-fold drop recorded");
  }

  @Test
  void theCollateralReturnOutputIsProducedIntoSigmaAtTheOutputCountIndex() throws IOException {
    byte[] raw = fixture();
    SegwitBlock block = SegwitBlock.decode(raw);
    Transaction tx = invalidTx(block);

    LedgerState ls = new LedgerState();
    ls.seedUtxo(COLLATERAL, baseAddress(0x55), COLLATERAL_COIN);
    MultiEraStakingReplay.applyBlock(ls, raw);

    // The Babbage rule puts the collateral return at (txId, #regular-outputs) — the index the UTxO
    // sink assigns it — so a later spend of the return resolves the same entry.
    Transaction.Input returnRef = new Transaction.Input(tx.txId(), tx.outputs().size());
    if (tx.collateral().returnOutput() != null) {
      assertTrue(
          ls.incrementalStakeIndex().containsKey(returnRef),
          "the collateral-return output must be produced into the incremental stake at index "
              + tx.outputs().size());
    }
    // The REGULAR output of an invalid transaction must never be produced.
    assertTrue(
        !ls.incrementalStakeIndex().containsKey(new Transaction.Input(tx.txId(), 0))
            || tx.collateral().returnOutput() == null && tx.outputs().isEmpty(),
        "a phase-2-invalid transaction produces no regular output");
  }

  @Test
  void theForfeitedCollateralAccruesToTheFeesPot() throws IOException {
    byte[] raw = fixture();
    SegwitBlock block = SegwitBlock.decode(raw);
    long declared = invalidTx(block).collateral().total();

    LedgerState ls = new LedgerState();
    ls.seedUtxo(COLLATERAL, baseAddress(0x55), COLLATERAL_COIN);
    // The pots must be seeded for anything to accrue (a bootstrap seeds them from the snapshot).
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    long feesBefore = ls.pots().orElseThrow().fees();

    MultiEraStakingReplay.applyBlock(ls, raw);

    // cardano-ledger's UTXOS IsValid=False arm adds collAdaBalance to utxosFees, which the next
    // boundary folds into the reward pot; with no UTxO view in the boot replay the declared
    // total_collateral (body key 17) is the designed substitute (never an over-accrual).
    assertTrue(declared > 0, "the fixture's invalid transaction declares total_collateral");
    assertEquals(
        feesBefore + declared + validTxFees(block),
        ls.pots().orElseThrow().fees(),
        "the forfeited collateral accrues to the fees pot (declared total_collateral = "
            + declared
            + ") — dropping it under-funds the reward pot, so every pool is under-paid");
  }

  /** The stated fees of the block's VALID transactions — accrued by the ordinary fold. */
  private static long validTxFees(SegwitBlock block) {
    Set<Integer> invalid = ConwayTx.decodeInvalidTransactions(block.segments().get(3));
    java.util.List<byte[]> bodies = ConwayTx.rawItems(block.segments().get(0));
    long fees = 0;
    for (int i = 0; i < bodies.size(); i++) {
      if (!invalid.contains(i)) {
        fees += ConwayTx.decodeBody(bodies.get(i), /* preConway= */ true).fee();
      }
    }
    return fees;
  }

  // ------------------------------------------------------- the valid-transaction path is unchanged

  @Test
  void aBlockWithNoInvalidTransactionsFoldsExactlyAsBefore() throws IOException {
    // The Conway fixture declares no invalid transactions, so the new branch is never taken and the
    // producer tally + valid-transaction fold are byte-identical to before.
    try (InputStream in =
        Regression_amed08_staking_replay_folds_invalid_tx_collateral.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      byte[] raw = in.readAllBytes();
      LedgerState ls = new LedgerState();
      MultiEraStakingReplay.applyBlock(ls, raw);
      assertEquals(
          0L,
          ls.sigmaFoldCensus().dropped() + ls.sigmaFoldCensus().partial(),
          "a block with no phase-2-invalid transactions folds cleanly");
    }
  }
}
