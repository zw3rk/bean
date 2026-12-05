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
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>P9</b>: {@link AnchoredBranchLedger} reconstructs the certificate state at a
 * branch's ancestor for the credentials the branch names, and it named no DRep credential. The
 * deposit a DRep registered before the ancestor had paid was therefore missing from the state the
 * candidate fork is judged against, and its {@code unreg_drep_cert} (tag 17) was held only to the
 * one-sided bound {@code refund <= ppDRepDeposit}.
 *
 * <p>The rule is cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242} ({@code ConwayUnRegDRep}):
 * the declared refund must equal the {@code drepDeposit} held in the DRep's {@code DRepState}, else
 * {@code ConwayDRepIncorrectRefund}. That value is written once, at registration ({@code
 * GovCert.hs:228}), from the parameter then in force; the parameter of the deregistering block is
 * not read. cardano-ledger-conway-1.22.1.0 has the same text at {@code GovCert.hs:237-245}.
 *
 * <p>Fixture: {@code b0 ← b1 ← own2} is our chain and {@code b1} registers the DRep, paying {@link
 * #PAID}. A candidate forks at {@code b1}, where the state is read back through the undo journal,
 * or extends {@code own2}, where it is read at the applied tip. Both reads were affected. The
 * blocks are judged the way the single-peer window judges them ({@link BlockValidator#check}), and
 * once through the multi-peer gate under ENFORCE.
 */
final class Regression_p9_branch_cert_snapshot_loads_drep_deposits {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  /** One key pays for every transaction and is the DRep credential. */
  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);

  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** The deposit the registration in {@code b1} paid, which the ledger recorded. */
  private static final long PAID = 500;

  /** {@code ppDRepDeposit} after governance raised it; the registration predates the change. */
  private static final long RAISED = 900;

  /** {@code ppDRepDeposit} after governance lowered it; the registration predates the change. */
  private static final long LOWERED = 100;

  /** Key-locked outputs of 1000 lovelace in the settled base, unspent at {@code b0}. */
  private static final byte[] REG_INPUT = SyntheticConwayChain.filled(32, 0x6A);

  private static final byte[] UNREG_INPUT = SyntheticConwayChain.filled(32, 0x6B);

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);
  private final LedgerStateTracker tracker = new LedgerStateTracker(new LedgerState(), EPOCHS);

  private final BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
  private final BuiltBlock b1 = signedBlock(1, 200, b0.hash(), 2, regDRepTx(PAID));
  private final BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);

  {
    settled.put(REG_INPUT, 0, keyTxOut(1_000), 0);
    settled.put(UNREG_INPUT, 0, keyTxOut(1_000), 0);
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      sink.applyBlock(b.point(), b.raw());
      tracker.applyBlock(b.point(), b.raw());
    }
  }

  // ── (−) was VALID: the refund is not the deposit the registration recorded ───────────────────

  /**
   * {@code GovCert.hs:236-242}: {@code guard (refund /= paidDeposit)} fails the certificate in both
   * directions. The parameter is {@link #RAISED} here, so both refunds are inside today's bound.
   */
  @Test
  void aRefundThatIsNotTheRecordedDepositIsInvalidAtTheAncestor() {
    assertEquals(
        AnchoredBranchLedger.Outcome.INVALID,
        judge(RAISED, tracker, b1.point(), unregFork(b1, RAISED)),
        "the DRep paid " + PAID + ", so a refund of " + RAISED + " is ConwayDRepIncorrectRefund");
    assertEquals(
        AnchoredBranchLedger.Outcome.INVALID,
        judge(RAISED, tracker, b1.point(), unregFork(b1, PAID - 1)),
        "the DRep paid " + PAID + ", so a refund of one less is ConwayDRepIncorrectRefund");
  }

  /** The same rule where the ancestor is the applied tip and the state is read without a walk. */
  @Test
  void aRefundThatIsNotTheRecordedDepositIsInvalidAtTheAppliedTip() {
    assertEquals(
        AnchoredBranchLedger.Outcome.INVALID,
        judge(RAISED, tracker, own2.point(), unregFork(own2, RAISED)));
  }

  /** The gate that decides adoption: under ENFORCE the fork is refused. */
  @Test
  void anEnforcingGateRefusesAForkWhoseRefundIsNotTheRecordedDeposit() {
    BlockValidator v = validator(RAISED);
    var verdict =
        MultiPeerBranchLedgerGate.configure(
                v,
                MultiPeerBranchLedgerGate.Mode.ENFORCE,
                false,
                new AnchoredBranchLedger(sink, v, tracker, null))
            .validate(b1.point(), false, List.of(unregFork(b1, RAISED).forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "judged against the deposit recorded at b1: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE refuses a fork that is invalid at its ancestor");
  }

  // ── (−) was INVALID: the recorded deposit, above today's parameter ───────────────────────────

  /**
   * {@code GovCert.hs:238}: {@code paidDeposit} is the {@code DRepState}'s, so a parameter decrease
   * after the registration does not shrink what the deregistration refunds.
   */
  @Test
  void theRecordedDepositIsRefundedAfterTheParameterFell() {
    assertEquals(
        AnchoredBranchLedger.Outcome.VALID,
        judge(LOWERED, tracker, b1.point(), unregFork(b1, PAID)),
        "refund == the recorded deposit is chain-valid above today's ppDRepDeposit");
  }

  // ── (+) the valid neighbours, VALID before and after ─────────────────────────────────────────

  /** {@code GovCert.hs:239}: {@code refund == paidDeposit} passes; the parameter never moved. */
  @Test
  void theRecordedDepositIsRefundedUnderAnUnchangedParameter() {
    assertEquals(
        AnchoredBranchLedger.Outcome.VALID, judge(PAID, tracker, b1.point(), unregFork(b1, PAID)));
    assertEquals(
        AnchoredBranchLedger.Outcome.VALID,
        judge(PAID, tracker, own2.point(), unregFork(own2, PAID)));
  }

  /**
   * {@code GovCert.hs:228,238}: a DRep the fork registers itself is refunded what that registration
   * paid, and nothing else. The fork leaves at {@code b0}, where the DRep of {@code b1} does not
   * exist yet, so the record comes from the fork's own first block.
   */
  @Test
  void aDRepTheForkRegistersItselfIsRefundedWhatItPaidThere() {
    BuiltBlock registers = signedBlock(1, 201, b0.hash(), 9, regDRepTx(PAID));
    BuiltBlock unregisters =
        signedBlock(2, 301, registers.hash(), 10, unregDRepTx(1_000 + PAID, PAID));
    BuiltBlock underRefunds =
        signedBlock(2, 301, registers.hash(), 11, unregDRepTx(1_000 + PAID - 1, PAID - 1));

    assertEquals(
        AnchoredBranchLedger.Outcome.VALID,
        judge(PAID, tracker, b0.point(), registers, unregisters));
    assertEquals(
        AnchoredBranchLedger.Outcome.INVALID,
        judge(PAID, tracker, b0.point(), registers, underRefunds),
        "the rule is read on this fork: one less than its own registration paid is refused");
  }

  // ── Fail-closed ──────────────────────────────────────────────────────────────────────────────

  /**
   * The recorded deposit is state the branch needs ({@code GovCert.hs:235}, {@code Map.lookup cred
   * vsDReps}). With no certificate history to read it from, the branch is not judged.
   */
  @Test
  void withoutCertificateHistoryAForkThatUnregistersADRepIsNotJudged() {
    assertEquals(
        AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE,
        judge(PAID, null, b1.point(), unregFork(b1, PAID)),
        "never judged against a certificate state that cannot name the recorded deposit");
  }

  // ── Fixture ──────────────────────────────────────────────────────────────────────────────────

  /** One block on {@code parent} that unregisters the DRep, declaring {@code refund}. */
  private static BuiltBlock unregFork(BuiltBlock parent, long refund) {
    return signedBlock(
        parent.header().blockNo() + 1,
        parent.point().slot() + 101,
        parent.hash(),
        9,
        unregDRepTx(1_000 + refund, refund));
  }

  private AnchoredBranchLedger.Outcome judge(
      long drepDepositToday,
      LedgerStateTracker certificateHistory,
      LedgerPoint anchor,
      BuiltBlock... branch) {
    List<BlockValidator.BranchBlock> blocks =
        Arrays.stream(branch)
            .map(
                b ->
                    new BlockValidator.BranchBlock(
                        b.point().slot(), ConwayShapedBody.of(BlockView.decode(b.raw()))))
            .toList();
    return new AnchoredBranchLedger(sink, validator(drepDepositToday), certificateHistory, null)
        .judge(
            anchor,
            blocks,
            EPOCHS::epochOf,
            (fork, block) -> fork.check(block.slot(), block.body()));
  }

  private static BlockValidator validator(long drepDepositToday) {
    ProtocolParams params =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            0,
            CostModels.EMPTY,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            0,
            0,
            drepDepositToday);
    BlockValidator v = new BlockValidator(new HashMap<>(), params, 0);
    v.setEpochOfSlot(EPOCHS::epochOf);
    return v;
  }

  /**
   * {@code {0: [REG_INPUT#0], 1: [1000 - deposit], 2: 0, 4: [[16, [0, key], deposit, null]]}}: a
   * {@code reg_drep_cert} with no anchor.
   */
  private static byte[] regDRepTx(long deposit) {
    CborWriter w = spendPrefix(REG_INPUT, 1_000 - deposit);
    w.writeArrayHeader(4).writeUInt(16);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(KEY_HASH);
    w.writeUInt(deposit).writeNull();
    return w.toByteArray();
  }

  /**
   * {@code {0: [UNREG_INPUT#0], 1: [outputCoin], 2: 0, 4: [[17, [0, key], refund]]}}: an {@code
   * unreg_drep_cert}. It balances when {@code outputCoin == 1000 + refund}.
   */
  private static byte[] unregDRepTx(long outputCoin, long refund) {
    CborWriter w = spendPrefix(UNREG_INPUT, outputCoin);
    w.writeArrayHeader(3).writeUInt(17);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(KEY_HASH);
    w.writeUInt(refund);
    return w.toByteArray();
  }

  /** A body spending {@code spentId#0} into one output, fee 0, up to the one-certificate array. */
  private static CborWriter spendPrefix(byte[] spentId, long outputCoin) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spentId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(keyTxOut(outputCoin))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1);
  }

  /** An output locked by the fixture key. */
  private static byte[] keyTxOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(KEY_HASH, 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  // ── Block builders (mirror Regression_la1_gate_reconstructs_ancestor_state) ──────────────────

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0) // invalid_transactions
            .toByteArray();
    return built(raw);
  }

  /** A block carrying {@code txBody}, witnessed by the fixture key. */
  private static BuiltBlock signedBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
            .toByteArray();
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(witnesses)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return built(raw);
  }

  private static BuiltBlock built(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    ChainDb.Block stored =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            rawBlock);
    LedgerPoint point = new LedgerPoint(header.slot(), header.headerHash());
    return new BuiltBlock(
        rawBlock, header, point, new ReorgCoordinator.ForkBlock(stored, point, rawBlock));
  }

  private record BuiltBlock(
      byte[] raw, BlockHeader header, LedgerPoint point, ReorgCoordinator.ForkBlock forkBlock) {
    byte[] hash() {
      return header.headerHash();
    }
  }

  private static final class MemorySettled implements SettledStore {
    private final Map<com.zw3rk.bean.storage.UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(
          new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
