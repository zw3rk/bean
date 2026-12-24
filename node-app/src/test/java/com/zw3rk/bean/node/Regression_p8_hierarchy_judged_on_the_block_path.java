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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P8: on the block path a Dijkstra {@code sub_transactions} hierarchy (body key 23) is judged by
 * the Dijkstra rules, so an enforcing validator refuses a block whose hierarchy is unbalanced or
 * unwitnessed, and the levels it accepts are in the state the next transaction is judged against.
 *
 * <p>Before: the Conway decoder refuses key 23, so {@code ConwayBlockBody} keeps such a transaction
 * as raw parts ({@code decoded() == false}), and {@code BlockValidator} skipped every such
 * transaction on every pass. {@code check} then found no divergence and the block was adopted,
 * while the armed level projection folded every level of the hierarchy into the UTxO with no value,
 * witness or script check.
 *
 * <p>The rule. BBODY applies LEDGERS to every transaction of the block, and one failure fails the
 * block (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:344,363}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code Dijkstra/Rules/Bbody.hs:342-345} via {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:240-242}). LEDGER runs SUBLEDGERS over
 * every sub-transaction and then UTXOW on the top transaction ({@code a8202cd7f3} {@code
 * Dijkstra/Rules/Ledger.hs:401-414, 471-482}, SUBLEDGERS a {@code foldM} of SUBLEDGER at {@code
 * Rules/SubLedgers.hs:138-140}; {@code 1.22.1.0} {@code Dijkstra/Rules/Ledger.hs:416-425}, {@code
 * Rules/SubLedgers.hs:152-154}). UTXO judges value conservation over the whole hierarchy: consumed
 * and produced sum the top transaction and every sub-transaction ({@code a8202cd7f3} {@code
 * Dijkstra/Rules/Utxo.hs:402-409} with {@code Dijkstra/UTxO.hs:90-117}; {@code 1.22.1.0} {@code
 * Dijkstra/Rules/Utxo.hs:280-285} with {@code Dijkstra/UTxO.hs:60-113}). The Leios testnet's ledger
 * {@code d93c6546}, the owner's reference for the Dijkstra era, has the same shape ({@code
 * Rules/Ledger.hs:388-472}, {@code Rules/Utxo.hs:363}).
 */
final class Regression_p8_hierarchy_judged_on_the_block_path {

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5A);
  private static final long SLOT = 4_242L;

  /** {@code A}: spent by the hierarchy's SUB level. */
  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA8);

  /** {@code B}: spent by the hierarchy's PARENT level. */
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB8);

  /** {@code C}: the parent's collateral, where a fixture carries collateral. */
  private static final byte[] INPUT_C = DijkstraSubTxWire.filled(32, 0xC8);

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

  // ---- (−) what was adopted unjudged ---------------------------------------------------------

  /** Sub output 3 ada from a 2-ada input: the hierarchy produces 1 ada more than it consumes. */
  @Test
  void anUnbalancedHierarchyRefusesTheBlockUnderEnforce() {
    ConwayBlockBody body = rankingBlockBody(hierarchy(3_000_000L, true));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
    String parentId = HexFormat.of().formatHex(Blake2b.hash256(parentBody(3_000_000L, true)));
    assertTrue(
        refused.getMessage().contains(parentId),
        "the refusal names the hierarchy: " + refused.getMessage());
  }

  /** The sub level's 2-ada input is key-locked and its witness set is empty. */
  @Test
  void anUnwitnessedSubLevelRefusesTheBlockUnderEnforce() {
    ConwayBlockBody body = rankingBlockBody(hierarchy(TWO_ADA, false));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
    assertTrue(refused.getMessage().contains("witness"), refused.getMessage());
  }

  /** A later transaction re-spends {@code A}, which the hierarchy's SUB level already spent. */
  @Test
  void aLaterTransactionReSpendingASubLevelInputIsADivergence() {
    ConwayBlockBody body = rankingBlockBody(hierarchy(TWO_ADA, true), standaloneSpend(INPUT_A));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, false);

    List<String> divergences = validator.divergences(SLOT, body);

    assertEquals(1, divergences.size(), "the re-spend, and only it: " + divergences);
    assertTrue(
        divergences.get(0).startsWith(HexFormat.of().formatHex(txIdOfSpend(INPUT_A))),
        divergences.get(0));
  }

  /** Monitor posture: the divergence is reported, the block is not refused. */
  @Test
  void monitorReportsAnUnbalancedHierarchyAndDoesNotRefuse() {
    ConwayBlockBody body = rankingBlockBody(hierarchy(3_000_000L, true));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, false);

    assertFalse(validator.check(SLOT, body), "monitor: reported, not refused");
    assertEquals(1L, validator.phase1DivergenceCount());
  }

  /** A refused hierarchy changes nothing: a later spend of its sub output finds no input. */
  @Test
  void aRefusedHierarchyLeavesNoOutputBehind() {
    ConwayBlockBody body =
        rankingBlockBody(
            hierarchy(3_000_000L, true),
            standaloneSpend(Blake2b.hash256(subBody(3_000_000L)), 2_900_000L));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, false);

    List<String> divergences = validator.divergences(SLOT, body);

    assertEquals(2, divergences.size(), "the hierarchy, then the spend: " + divergences);
    assertTrue(divergences.get(1).contains("input not found"), divergences.get(1));
  }

  /**
   * A chain-invalid hierarchy consumes the parent's collateral and creates its collateral return
   * (Babbage {@code collOuts}), so the collateral is judged: here the return pays 5 ada out of a
   * 2-ada collateral input.
   */
  @Test
  void aChainInvalidHierarchyWhoseCollateralReturnExceedsItsCollateralIsRefused() {
    byte[] sub = subBody(TWO_ADA);
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), PARENT_OUT)),
                2, new CborWriter().writeUInt(FEE).toByteArray(),
                13, DijkstraSubTxWire.inputSet(INPUT_C, 0),
                16, DijkstraSubTxWire.txOut(address(), 5_000_000L),
                23,
                    DijkstraSubTxWire.subTransactionSet(
                        List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub)))))));
    byte[] tx = DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent)));
    ConwayBlockBody body =
        ConwayBlockBody.decodeNonSegregated(
            w35BlockBody(List.of(tx), List.of(0)), 12, DijkstraTxLevels.INSTANCE);
    assertFalse(body.transactions().get(0).valid(), "the fixture is chain-invalid");
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
    assertTrue(refused.getMessage().contains("collateral"), refused.getMessage());
  }

  // ---- (+) the valid neighbours --------------------------------------------------------------

  /** Balanced and witnessed at every level: no divergence, the block is taken. */
  @Test
  void aBalancedWitnessedHierarchyIsAccepted() {
    ConwayBlockBody body = rankingBlockBody(hierarchy(TWO_ADA, true));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body));
    assertTrue(validator.check(SLOT, body));
  }

  /**
   * A later transaction in the same block spends the SUB level's output, filed under the sub body's
   * own id ({@code a8202cd7f3} {@code Dijkstra/Rules/SubUtxo.hs} via {@code txouts}): the level the
   * judge accepted is in the state that transaction is judged against.
   */
  @Test
  void aLaterTransactionSpendingASubLevelOutputIsAccepted() {
    ConwayBlockBody body =
        rankingBlockBody(
            hierarchy(TWO_ADA, true), standaloneSpend(Blake2b.hash256(subBody(TWO_ADA))));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body));
  }

  /** The same across two blocks of a branch: block 2 spends what block 1's sub level created. */
  @Test
  void aBranchThreadsTheAcceptedLevelsToTheNextBlock() {
    ConwayBlockBody first = rankingBlockBody(hierarchy(TWO_ADA, true));
    ConwayBlockBody second = rankingBlockBody(standaloneSpend(Blake2b.hash256(subBody(TWO_ADA))));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    BlockValidator.BranchJudgement judgement =
        validator.judgeBranch(
            seededView(),
            List.of(
                new BlockValidator.BranchBlock(SLOT, first),
                new BlockValidator.BranchBlock(SLOT + 1, second)));

    assertTrue(
        judgement.clean(), "phase-1 " + judgement.phase1() + " phase-2 " + judgement.phase2());
  }

  /**
   * The first block of an epoch the ledger state has not entered (FS-J2): the parent's withdrawal
   * is resolved with the leg's other accounts, so it is judged as a decoded transaction's would be
   * there (its amount stands in for the balance the boundary's payout leaves). Read from the
   * pre-boundary balance instead, it would be refused although the chain may hold it.
   */
  @Test
  void aHierarchyWithdrawingInTheFirstBlockOfAnEpochIsJudgedWithTheLegsAccounts() {
    byte[] sub = subBody(TWO_ADA);
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
                1,
                    DijkstraSubTxWire.outputs(
                        DijkstraSubTxWire.txOut(address(), PARENT_OUT + 1_000_000L)),
                2, new CborWriter().writeUInt(FEE).toByteArray(),
                5, DijkstraSubTxWire.withdrawals(rewardAccount(), 1_000_000L),
                23,
                    DijkstraSubTxWire.subTransactionSet(
                        List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub)))))));
    ConwayBlockBody body =
        rankingBlockBody(DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent))));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    validator.setEpochOfSlot(slot -> slot / 1_000); // SLOT is in epoch 4
    validator.setTickedLedger(
        new TickedLedgerView.Source() {
          @Override
          public long currentEpoch() {
            return 3;
          }

          @Override
          public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
            return Optional.empty();
          }

          @Override
          public Set<String> poolsChangedAtBoundary(long epoch) {
            return Set.of();
          }
        });
    Credential stake = Addresses.rewardAccountCredential(rewardAccount());
    validator.setRewardAccounts(
        new RewardAccountView() {
          @Override
          public Accounts lookup(Collection<Credential> credentials) {
            Set<Credential> queried = new LinkedHashSet<>(credentials);
            Map<Credential, Long> registered = new HashMap<>();
            if (queried.contains(stake)) {
              registered.put(stake, 7_000_000L); // before the boundary's payout
            }
            return new Accounts(queried, registered, 0L);
          }

          @Override
          public long accountsVersion() {
            return 0L;
          }
        });

    assertEquals(List.of(), validator.divergences(SLOT, body));
  }

  /**
   * A balanced hierarchy whose sub level registers a stake credential: the projection the folds use
   * does not fold sub-level certificates yet (batch b200), but the ledger the Dijkstra era follows
   * applies them ({@code d93c6546} {@code Rules/Ledger.hs:401-441}, ENTITIES seeded from the state
   * after SUBLEDGERS), so the judge does not refuse the block for it.
   */
  @Test
  void aBalancedHierarchyWithASubLevelCertificateIsNotRefused() {
    // The rule this case states is the W42 one (d93c6546 applies sub-level certificates); an
    // unarmed
    // generation falls back to w35, which refuses them (b200, X42).
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] stakeKeyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    byte[] sub =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_000_000L)),
                4, DijkstraSubTxWire.stakeRegistrationCerts(stakeKeyHash, 1_000_000L)));
    byte[] parent =
        DijkstraSubTxWire.bodyWithSubTransactions(
            INPUT_B,
            0,
            address(),
            PARENT_OUT,
            FEE,
            List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub)))));
    ConwayBlockBody body =
        rankingBlockBody(DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent))));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body));
    assertTrue(validator.check(SLOT, body));
  }

  /** The real intake path: block bytes through BlockView and ConwayShapedBody, then the judge. */
  @Test
  void theFetchedBlockPathJudgesTheHierarchy() {
    byte[] good = dijkstraBlock(hierarchy(TWO_ADA, true));
    byte[] bad = dijkstraBlock(hierarchy(3_000_000L, true));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    BlockView goodView = BlockView.decode(good);
    assertTrue(
        validator.check(
            SLOT,
            goodView.header().headerHash(),
            ConwayShapedBody.of(goodView, false, DijkstraTxLevels.INSTANCE)));
    BlockView badView = BlockView.decode(bad);
    assertThrows(
        ValidationException.class,
        () ->
            validator.check(
                SLOT,
                badView.header().headerHash(),
                ConwayShapedBody.of(badView, false, DijkstraTxLevels.INSTANCE)));
  }

  // ---- without --leios, and when no decoder reads it -----------------------------------------

  /**
   * Without {@code --leios} the hierarchy still never reaches a judge — but since cardano-node
   * 12.0.0 (#6822) released PV12/Dijkstra the block is <em>admitted</em> where it enters (the
   * retired LF2 gate refused it by name at {@code DijkstraIntake}): it decodes as a Dijkstra
   * block, and a Conway block carrying the same body is still refused by the Conway decoder,
   * which has no key 23 ({@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs}: an unknown body key fails the decode).
   * What {@code --leios} still gates is the Dijkstra tx-level projection that would judge the
   * hierarchy, not era admission.
   */
  @Test
  void withoutLeiosTheBlockIsAdmittedButTheHierarchyIsStillUnjudged() {
    TxLevelProjection.resetForTesting(); // a node without --leios arms no Dijkstra projection
    byte[] block = dijkstraBlock(hierarchy(TWO_ADA, true));

    BlockView view = BlockView.decode(block);
    assertEquals(BlockView.DIJKSTRA_BLOCK, view.eraIndex(), "admitted and decoded as Dijkstra");

    byte[] parent = parentBody(TWO_ADA, true);
    List<byte[]> conwaySegments =
        List.of(
            array(parent),
            array(witnesses(Blake2b.hash256(parent))),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray());
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decode(conwaySegments, false, 9, TxLevelProjection.active()),
        "a Conway block is decoded by the Conway decoder alone, which refuses key 23");
  }

  /**
   * A hierarchy neither decoder reads refuses its block at decode: here the sub level carries a
   * fee, which a {@code sub_transaction_body} may not ({@code a8202cd7f3} {@code
   * Dijkstra/TxBody.hs}, the level-aware field picker), so the Dijkstra decoder refuses it too.
   */
  @Test
  void aHierarchyNeitherDecoderReadsRefusesTheBlockAtDecode() {
    byte[] subWithFee =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), TWO_ADA)),
                2, new CborWriter().writeUInt(1).toByteArray()));
    byte[] parent =
        DijkstraSubTxWire.bodyWithSubTransactions(
            INPUT_B,
            0,
            address(),
            PARENT_OUT,
            FEE,
            List.of(DijkstraSubTxWire.tx3(subWithFee, witnesses(Blake2b.hash256(subWithFee)))));
    byte[] tx = DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent)));

    assertThrows(
        RuntimeException.class,
        () ->
            ConwayBlockBody.decodeNonSegregated(
                w35BlockBody(List.of(tx)), 12, DijkstraTxLevels.INSTANCE));
  }

  // ---- wire builders --------------------------------------------------------------------------

  /**
   * The hierarchy: the parent spends {@code B} (2 ada) into 1.8 ada plus a 0.2-ada fee, its one sub
   * level spends {@code A} (2 ada) into {@code subOut}. Balanced when {@code subOut} is 2 ada.
   */
  private static byte[] hierarchy(long subOut, boolean subWitnessed) {
    byte[] parent = parentBody(subOut, subWitnessed);
    return DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent)));
  }

  /** The hierarchy's top-level body, key 23 carrying its one signed (or unsigned) sub level. */
  private static byte[] parentBody(long subOut, boolean subWitnessed) {
    byte[] sub = subBody(subOut);
    byte[] subWitnesses =
        subWitnessed ? witnesses(Blake2b.hash256(sub)) : DijkstraSubTxWire.emptyWitnessSet();
    return DijkstraSubTxWire.bodyWithSubTransactions(
        INPUT_B, 0, address(), PARENT_OUT, FEE, List.of(DijkstraSubTxWire.tx3(sub, subWitnesses)));
  }

  private static byte[] subBody(long subOut) {
    return DijkstraSubTxWire.subTransactionBody(INPUT_A, 0, address(), subOut);
  }

  /** A plain transaction (keys 0, 1, 2) spending {@code input#0} into 1.9 ada plus a 0.1 fee. */
  private static byte[] standaloneSpend(byte[] inputTxId) {
    return standaloneSpend(inputTxId, 1_900_000L);
  }

  /** As {@link #standaloneSpend(byte[])}, paying {@code out} plus a 0.1 fee. */
  private static byte[] standaloneSpend(byte[] inputTxId, long out) {
    byte[] body = DijkstraSubTxWire.conwayShapedBody(inputTxId, 0, address(), out, 100_000L);
    return DijkstraSubTxWire.tx3(body, witnesses(Blake2b.hash256(body)));
  }

  private static byte[] spendBody(byte[] inputTxId) {
    return DijkstraSubTxWire.conwayShapedBody(inputTxId, 0, address(), 1_900_000L, 100_000L);
  }

  private static byte[] txIdOfSpend(byte[] inputTxId) {
    return Blake2b.hash256(spendBody(inputTxId));
  }

  private static byte[] array(byte[] item) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(item).toByteArray();
  }

  /** {@code prototype-2026w35} {@code block_body = [nil, [* transaction], nil, nil]}. */
  private static byte[] w35BlockBody(List<byte[]> transactions) {
    return w35BlockBody(transactions, List.of());
  }

  /**
   * {@code prototype-2026w35} {@code block_body = [invalid_transactions / nil, [* transaction],
   * nil, nil]}, the transactions at {@code invalid} chain-invalid.
   */
  private static byte[] w35BlockBody(List<byte[]> transactions, List<Integer> invalid) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.size());
    for (byte[] tx : transactions) {
      txs.writeEncoded(tx);
    }
    CborWriter w = new CborWriter().writeArrayHeader(4);
    if (invalid.isEmpty()) {
      w.writeNull();
    } else {
      w.writeArrayHeader(invalid.size());
      for (int index : invalid) {
        w.writeUInt(index);
      }
    }
    return w.writeEncoded(txs.toByteArray()).writeNull().writeNull().toByteArray();
  }

  private static ConwayBlockBody rankingBlockBody(byte[]... transactions) {
    return ConwayBlockBody.decodeNonSegregated(
        w35BlockBody(List.of(transactions)), 12, DijkstraTxLevels.INSTANCE);
  }

  /** A CIP-176 Dijkstra block {@code [8, [header, block_body]]}. */
  private static byte[] dijkstraBlock(byte[]... transactions) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK)
        .writeArrayHeader(2)
        .writeEncoded(DijkstraSubTxWire.praosHeader(SLOT, DijkstraSubTxWire.ISSUER_VKEY))
        .writeEncoded(w35BlockBody(List.of(transactions)))
        .toByteArray();
  }

  private static byte[] witnesses(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** The testnet reward account of the same key ({@code 0xe0} header). */
  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xe0;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, account, 1, 28);
    return account;
  }

  /** A key-locked enterprise address, so every level needs its own vkey witness. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /** {@code A}, {@code B} and {@code C}, each 2 ada at the key-locked address. */
  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_A, 0), twoAda);
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    view.put(new Transaction.Input(INPUT_C, 0), twoAda);
    return view;
  }
}
