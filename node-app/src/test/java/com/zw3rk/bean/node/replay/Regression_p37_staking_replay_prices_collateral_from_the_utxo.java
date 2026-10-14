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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * P37: the from-genesis staking replay accrued a phase-2-invalid transaction's forfeited collateral
 * from the declared {@code total_collateral} (body key 17) alone. A body without key 17 forfeits
 * its collateral all the same, and the replay added nothing to the fees pot: the reward update that
 * reads that pot paid every pool short by it.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3} (the pin), then {@code
 * cardano-ledger-conway-1.22.1.0} (the relays); the two compute the same amount:
 *
 * <ul>
 *   <li>Babbage and later, {@code IsValid False}: {@code utxosFees = utxosFees <> Coin
 *       collateralFees} with {@code collateralFees = collAdaBalance txBody utxoDel} and {@code
 *       utxoDel} the collateral inputs restricted to the UTxO ({@code
 *       eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:489-499}; {@code :497-507});
 *       Conway reaches it through {@code Babbage.updateUTxOState} ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:255}; {@code
 *       updateUTxOStateByTxValidity}, {@code :251}).
 *   <li>{@code collAdaBalance} is the coin of those inputs less the collateral return's coin
 *       ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:30-41}, the same file in
 *       both trees). Key 17 is not read there; it is only checked equal to that balance when
 *       present.
 *   <li>Alonzo, which has no collateral return: {@code utxosFees <> sumAllCoin utxoDel} ({@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:789-797}; {@code :602-609}).
 * </ul>
 *
 * <p>The replay now carries the coin of every output, in the import fold's {@link CoinUtxoMap}
 * (owner ruling of 2026-10-14, "reuse the import fold's coin map"), and prices the collateral from
 * it. Fixtures are hand-built Conway blocks: a valid transaction that creates an output, and a
 * failed one that names that output as its collateral.
 */
final class Regression_p37_staking_replay_prices_collateral_from_the_utxo {

  private static final long FEE = 170_000L;

  /** Red before the fix: the fees pot gained the valid transaction's fee and nothing else. */
  @Test
  void aFailedTransactionWithoutKey17ForfeitsItsCollateralLessItsReturn() {
    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    byte[] funding = validBody(new Transaction.Input(filled(32, 0xA1), 0), 7_000_000L);
    replay.applyBlock(point(10), block(10, List.of(funding), List.of()));

    byte[] failed =
        failedBody(
            new Transaction.Input(ConwayTx.txId(funding), 0),
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), 2_500_000L),
            null);
    replay.applyBlock(point(20), block(20, List.of(failed), List.of(0)));

    assertEquals(
        FEE + 7_000_000L - 2_500_000L,
        ls.pots().orElseThrow().fees(),
        "collAdaBalance = 7000000 of collateral less the 2500000 returned");
  }

  /** Red before the fix, the Alonzo shape: no return, the whole collateral is forfeited. */
  @Test
  void aFailedTransactionWithoutAReturnForfeitsItsWholeCollateral() {
    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    byte[] funding = validBody(new Transaction.Input(filled(32, 0xA2), 0), 5_000_000L);
    byte[] failed = failedBody(new Transaction.Input(ConwayTx.txId(funding), 0), null, null);
    // The collateral is created earlier in the same block: transactions apply in order.
    replay.applyBlock(point(10), block(10, List.of(funding, failed), List.of(1)));

    assertEquals(FEE + 5_000_000L, ls.pots().orElseThrow().fees());
  }

  /**
   * A collateral that spends a genesis output is priced from the seed: the import fold's genesis
   * outputs ({@link GenesisFoldSeed}), here Preprod's 30e15-lovelace Byron balance.
   */
  @Test
  void aCollateralThatSpendsAGenesisOutputIsPricedFromTheSeed() throws IOException {
    String address = "FHnt4NL7yPXuYUxBF33VX5dZMBDAab2kvSNLRzCskvuKNCSDknzrQvKeQhGUw5a";
    long balance = 30_000_000_000_000_000L;
    ByronGenesis byron =
        ByronGenesis.parse(
            Files.readString(
                Path.of(
                    "../ledger-conway/src/test/resources/genesis-real/preprod-byron-genesis.json")));
    byte[] genesisTxId =
        ByronGenesisUtxo.addressEntry(ByronAddress.fromBase58(address), balance).input().txId();

    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    replay.seedGenesisUtxo(GenesisFoldSeed.of(byron, null));
    byte[] failed =
        failedBody(
            new Transaction.Input(genesisTxId, 0),
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), balance - 1_234_567L),
            null);
    replay.applyBlock(point(10), block(10, List.of(failed), List.of(0)));

    assertEquals(1_234_567L, ls.pots().orElseThrow().fees());
    assertEquals(0L, replay.unpricedCollateral());
  }

  /**
   * A collateral that spends a Byron-era output is priced from the Byron block the replay folded (a
   * real mainnet Byron block): a bootstrap address is key-locked, so it may be collateral.
   */
  @Test
  void aCollateralThatSpendsAByronOutputIsPricedFromTheByronBlock() throws IOException {
    byte[] byronBlock =
        Files.readAllBytes(
            Path.of("../ledger-byron/src/test/resources/byron/mainnet-byron-block-1tx.cbor"));
    ByronTx byronTx = ByronTx.decodeBlockTxs(byronBlock).get(0);
    long coin = byronTx.outputs().get(0).coin();

    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    replay.applyByronBlock(byronBlock);
    byte[] failed = failedBody(new Transaction.Input(byronTx.txId(), 0), null, null);
    replay.applyBlock(point(10), block(10, List.of(failed), List.of(0)));

    assertEquals(coin, ls.pots().orElseThrow().fees());
  }

  /**
   * A collateral input the replay's map does not hold, with no key 17: nothing is guessed, and the
   * transaction is counted as not priced. A replay seeded with the genesis outputs that folds every
   * block never sees this on a chain the node accepted.
   */
  @Test
  void aCollateralNotInTheMapWithoutKey17AccruesNothingAndIsCounted() {
    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    byte[] failed = failedBody(new Transaction.Input(filled(32, 0xA4), 0), null, null);
    replay.applyBlock(point(10), block(10, List.of(failed), List.of(0)));

    assertEquals(0L, ls.pots().orElseThrow().fees());
    assertEquals(1L, replay.unpricedCollateral());
    assertTrue(ls.sigmaFoldCensus().clean(), ls.sigmaFoldCensus().statusLine());
  }

  /** The collateral return enters the map at index = the number of outputs, and prices later. */
  @Test
  void aCollateralReturnIsAnOutputALaterCollateralMaySpend() {
    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    byte[] funding = validBody(new Transaction.Input(filled(32, 0xA5), 0), 9_000_000L);
    byte[] first =
        failedBody(
            new Transaction.Input(ConwayTx.txId(funding), 0),
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), 6_000_000L),
            null);
    // failedBody has no regular output, so the return is (txId, 0).
    byte[] second = failedBody(new Transaction.Input(ConwayTx.txId(first), 0), null, null);
    replay.applyBlock(point(10), block(10, List.of(funding, first, second), List.of(1, 2)));

    assertEquals(FEE + 3_000_000L + 6_000_000L, ls.pots().orElseThrow().fees());
  }

  @Test
  void theGenesisOutputsSeedTheMapBeforeTheFirstBlock() {
    GenesisStakingReplay replay = replay(ledger());
    replay.applyBlock(point(10), block(10, List.of(), List.of()));
    assertThrows(IllegalStateException.class, () -> replay.seedGenesisUtxo(GenesisFoldSeed.NONE));
  }

  // ---- the valid neighbour -------------------------------------------------------------------

  /**
   * A body that declares key 17 accrues what it declares, as before: the node requires it equal to
   * the balance when present. The collateral is not in the replay's UTxO here.
   */
  @Test
  void aDeclaredTotalCollateralStillAccruesWhatItDeclares() {
    LedgerState ls = ledger();
    GenesisStakingReplay replay = replay(ls);
    byte[] failed =
        failedBody(
            new Transaction.Input(filled(32, 0xA3), 0),
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), 2_500_000L),
            4_500_000L);
    replay.applyBlock(point(10), block(10, List.of(failed), List.of(0)));

    assertEquals(4_500_000L, ls.pots().orElseThrow().fees());
  }

  // ---- harness -------------------------------------------------------------------------------

  private static LedgerState ledger() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(0L, 0L, 0L));
    return ls;
  }

  /** A replay with no epoch schedule: no boundary is crossed, only the blocks are folded. */
  private static GenesisStakingReplay replay(LedgerState ls) {
    return new GenesisStakingReplay(ls, new GovernanceTracker(), null);
  }

  static byte[] filled(int n, int b) {
    return DijkstraSubTxWire.filled(n, b);
  }

  static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, Blake2b.hash256(header(slot)));
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** {@code {0: [spend], 1: [enterprise output of coin], 2: fee}}. */
  static byte[] validBody(Transaction.Input spend, long coin) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(spend.txId(), spend.index()));
    fields.put(
        1,
        DijkstraSubTxWire.outputs(
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), coin)));
    fields.put(2, uint(FEE));
    return DijkstraSubTxWire.body(fields);
  }

  /**
   * {@code {0: [spend], 1: [], 2: fee, 13: [collateral], 16?: return, 17?: total}}: a transaction
   * whose only effect when its scripts fail is its collateral.
   */
  static byte[] failedBody(Transaction.Input collateral, byte[] collateralReturn, Long total) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(filled(32, 0x7F), 0));
    fields.put(1, DijkstraSubTxWire.outputs());
    fields.put(2, uint(300_000L));
    fields.put(13, DijkstraSubTxWire.inputSet(collateral.txId(), collateral.index()));
    if (collateralReturn != null) {
      fields.put(16, collateralReturn);
    }
    if (total != null) {
      fields.put(17, uint(total));
    }
    return DijkstraSubTxWire.body(fields);
  }

  /** A Conway block {@code [7, [header, bodies, witness sets, {}, invalid]]}. */
  static byte[] block(long slot, List<byte[]> bodies, List<Integer> invalid) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header(slot))
            .writeArrayHeader(bodies.size());
    for (byte[] b : bodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      w.writeMapHeader(0);
    }
    w.writeMapHeader(0).writeArrayHeader(invalid.size());
    for (int i : invalid) {
      w.writeUInt(i);
    }
    return w.toByteArray();
  }

  /** A Praos header whose slot and issuer are the only fields a fold reads. */
  private static byte[] header(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeBytes(new byte[32])
        .writeBytes(filled(32, 0x31))
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
