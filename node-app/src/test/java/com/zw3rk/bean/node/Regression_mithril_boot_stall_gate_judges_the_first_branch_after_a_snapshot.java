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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Mithril boot stall (2026-11-18), the C5 half. On a fresh snapshot boot nothing has been folded:
 * the UTxO sink, the reward/certificate tracker and the governance tracker all hold the snapshot
 * state. The first branch extends the snapshot AnnTip, and the executor hands it to the gate as a
 * bootstrap branch ({@code validate(null, false, branch)}, ChainDbReorgExecutor.java:591,
 * :837-842), which judges it at its exact ancestor, the point the ledger is applied at. The
 * trackers did not know that point, so a branch that reads any account or certificate was {@code
 * STATE_UNAVAILABLE} and ENFORCE held it for ever ({@code the ledger state at ancestor slot … is
 * not retained}). Upstream validates the first blocks against the snapshot's state, the LedgerDB
 * anchor (ouroboros-consensus 0ce94ef21: Storage/LedgerDB/V2.hs:90-99, V2/LedgerSeq.hs:508-510).
 */
final class Regression_mithril_boot_stall_gate_judges_the_first_branch_after_a_snapshot {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** The DRep deposit the protocol parameters ask for. */
  private static final long DEPOSIT = 500;

  /** A key-locked output in the snapshot's UTxO. */
  private static final byte[] REG_INPUT = SyntheticConwayChain.filled(32, 0x6A);

  /** The verified snapshot AnnTip the store and every derived state start at. */
  private static final LedgerPoint SNAPSHOT =
      new LedgerPoint(100, SyntheticConwayChain.filled(32, 0x5A));

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, SNAPSHOT, 8, 8);
  private final LedgerStateTracker accounts = new LedgerStateTracker(new LedgerState(), EPOCHS);
  private final GovernanceTracker governance = new GovernanceTracker();

  {
    settled.put(REG_INPUT, 0, keyTxOut(1_000), 0);
  }

  /** As LedgerStage does on a fresh snapshot boot (no TRUST resume). */
  private void bootFromTheSnapshot() {
    accounts.seedAnchor(SNAPSHOT);
    governance.seedAnchor(SNAPSHOT);
  }

  private ChainDbReorgExecutor.BranchLedgerValidator.Verdict judgeFirstBranch(long deposit) {
    BuiltBlock first = signedBlock(4_866_830, 200, SNAPSHOT.hash(), 2, regDRepTx(deposit));
    BlockValidator v = validator(DEPOSIT);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            v,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(sink, v, accounts, governance));
    try {
      return gate.validate(null, false, List.of(first.forkBlock()));
    } finally {
      gate.close();
    }
  }

  /** (+) RED before the fix: STATE_UNAVAILABLE, held for ever. GREEN: judged and valid. */
  @Test
  void theFirstBranchAfterASnapshotBootIsJudgedAtTheSnapshotState() {
    bootFromTheSnapshot();
    var verdict = judgeFirstBranch(DEPOSIT);
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        "judged against the snapshot state: " + verdict);
    assertFalse(verdict.refuse(), "ENFORCE adopts a valid first branch");
  }

  /** (−) the judge really judges: a first branch invalid at the snapshot state is refused. */
  @Test
  void anInvalidFirstBranchAfterASnapshotBootIsRefused() {
    bootFromTheSnapshot();
    var verdict = judgeFirstBranch(DEPOSIT - 1);
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "a reg_drep with the wrong deposit is ConwayDRepIncorrectDeposit: " + verdict);
    assertTrue(verdict.refuse());
  }

  /** (−) fail-closed is unchanged: a tracker that does not know the seed point still abstains. */
  @Test
  void aTrackerThatWasNotSeededAtTheSnapshotStillHolds() {
    var verdict = judgeFirstBranch(DEPOSIT);
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        verdict.decision(),
        "no state is invented for a point the tracker cannot name: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE holds what it cannot judge");
  }

  // ── Fixture (from Regression_p9_branch_cert_snapshot_loads_drep_deposits) ─────────────────────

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
      return values.getOrDefault(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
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
