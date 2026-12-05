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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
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
import com.zw3rk.bean.ledger.conway.MonitoredRule;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>NDC-4 on the candidate-branch path</b>: {@link AnchoredBranchLedger} reads the
 * certificate state at the branch's ancestor for the pool ids the branch names, and it named only
 * the pools a transaction registers. A branch whose transaction is voted on by a stake pool asked
 * for no pool at all, so the fixed snapshot every fork of the branch reads (P9) lacked the voting
 * pool. {@link MonitoredRule#GOV_VOTERS_EXIST} then saw a registered pool as absent, on every valid
 * pool vote of every candidate branch: a false divergence while the rule only counts, and a false
 * {@code VotersDoNotExist} refusal once the property flips it to enforcing.
 *
 * <p>The rule is cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs}: {@code knownStakePools = psStakePools
 * certPState} ({@code :473}), {@code internVoter (StakePoolVoter poolId)} ({@code :593-600}),
 * {@code failOnNonEmpty unknownVoters} ({@code :604}); {@code cardano-ledger-conway-1.22.1.0} has
 * it at {@code :484}, {@code :605-612}, {@code :616}. A live source is asked about the voting pools
 * by {@link com.zw3rk.bean.ledger.conway.CertStateSource#poolIdsFor}; the snapshot a branch
 * reads must hold the same.
 *
 * <p>Fixture: {@code b0 <- b1 <- own2} is our chain, with the voting pool seeded as registered in
 * the ledger state. A candidate extends {@code own2} with one block whose only transaction is a
 * vote by that pool, so the pool vote is the branch's one certificate-state touch.
 */
final class Regression_ndc4_branch_snapshot_holds_voting_pools {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  /** One key pays for the transaction and is the stake pool's cold key. */
  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);

  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] POOL_HASH = Blake2b.hash224(VKEY);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL_HASH);

  /** A key-locked output of 1000 lovelace in the settled base. */
  private static final byte[] INPUT = SyntheticConwayChain.filled(32, 0x6A);

  private static final byte[] ACTION_TX = SyntheticConwayChain.filled(32, 0x70);

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);
  private final LedgerState ledgerState = new LedgerState();
  private final LedgerStateTracker tracker = new LedgerStateTracker(ledgerState, EPOCHS);
  private final GovernanceTracker governance = new GovernanceTracker();

  private final BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
  private final BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
  private final BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);

  {
    settled.put(INPUT, 0, keyTxOut(1_000), 0);
  }

  /** What a judged fork counted for {@link MonitoredRule#GOV_VOTERS_EXIST}. */
  private record Counted(AnchoredBranchLedger.Outcome outcome, long judged, long divergences) {}

  private void follow(boolean poolRegistered) {
    if (poolRegistered) {
      ledgerState.seedPoolVrfKeys(Map.of(POOL_HEX, SyntheticConwayChain.filled(32, 0x44)));
    }
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      sink.applyBlock(b.point(), b.raw());
      tracker.applyBlock(b.point(), b.raw());
      governance.applyBlock(b.point(), b.raw());
    }
  }

  // ── (+) the pool is registered: the vote is judged and agrees ────────────────────────────────

  /**
   * The fork asks its certificate snapshot whether the voting pool is registered. It is, so the
   * rule is judged once and finds nothing: no divergence. Before the fix the snapshot held no pool,
   * and the same vote counted a divergence.
   */
  @Test
  void aRegisteredPoolThatVotesOnACandidateBranchIsKnownToTheForkSnapshot() {
    follow(true);
    Counted counted = judge(tracker, poolVote());
    assertEquals(1, counted.judged(), "the rule saw the pool vote and judged it: " + counted);
    assertEquals(
        0,
        counted.divergences(),
        "the pool is registered at the anchor, so VotersDoNotExist must not be counted: "
            + counted);
  }

  // ── (-) the pool is not registered: the same snapshot still refuses it ───────────────────────

  /** The snapshot answers truthfully both ways: an unregistered pool is still a divergence. */
  @Test
  void anUnregisteredPoolThatVotesOnACandidateBranchStillCountsTheDivergence() {
    follow(false);
    Counted counted = judge(tracker, poolVote());
    assertEquals(1, counted.judged(), "the rule saw the pool vote and judged it: " + counted);
    assertEquals(
        1,
        counted.divergences(),
        "the pool is not registered at the anchor, upstream refuses with VotersDoNotExist: "
            + counted);
  }

  // ── Fail-closed ──────────────────────────────────────────────────────────────────────────────

  /**
   * A pool vote is certificate state the branch needs (Gov.hs:473). With no certificate history to
   * read it from, the branch is not judged; it is never judged against a snapshot that cannot name
   * the pool.
   */
  @Test
  void withoutCertificateHistoryAForkWhosePoolVotesIsNotJudged() {
    follow(true);
    assertEquals(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, judge(null, poolVote()).outcome());
  }

  /** A branch without any pool vote or other certificate-state touch needs no history. */
  @Test
  void aBranchWithoutAPoolVoteStillNeedsNoCertificateHistory() {
    follow(true);
    assertEquals(
        AnchoredBranchLedger.Outcome.VALID,
        judge(null, emptyBlock(3, 400, own2.hash(), 9)).outcome());
  }

  // ── Fixture ──────────────────────────────────────────────────────────────────────────────────

  private Counted judge(LedgerStateTracker certificateHistory, BuiltBlock block) {
    AtomicLong judged = new AtomicLong();
    AtomicLong divergences = new AtomicLong();
    List<BlockValidator.BranchBlock> blocks =
        List.of(
            new BlockValidator.BranchBlock(
                block.point().slot(), ConwayShapedBody.of(BlockView.decode(block.raw()))));
    AnchoredBranchLedger.Outcome outcome =
        new AnchoredBranchLedger(sink, validator(), certificateHistory, governance)
            .judge(
                own2.point(),
                blocks,
                EPOCHS::epochOf,
                (fork, branchBlock) -> {
                  boolean accepted = fork.check(branchBlock.slot(), branchBlock.body());
                  judged.addAndGet(fork.monitoredJudged(MonitoredRule.GOV_VOTERS_EXIST));
                  divergences.addAndGet(
                      fork.monitoredDivergenceCount(MonitoredRule.GOV_VOTERS_EXIST));
                  return accepted;
                });
    return new Counted(outcome, judged.get(), divergences.get());
  }

  private static BlockValidator validator() {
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
            0);
    BlockValidator v = new BlockValidator(new HashMap<>(), params, 0);
    v.setEpochOfSlot(EPOCHS::epochOf);
    return v;
  }

  /** The one-transaction block {@code own2 <- vote} whose transaction is a vote by the pool. */
  private BuiltBlock poolVote() {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(INPUT)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(keyTxOut(1_000))
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(19)
            .writeMapHeader(1);
    // voter = [4, pool key hash]: a stake pool; one vote YES on one action, no anchor
    w.writeArrayHeader(2).writeUInt(4).writeBytes(POOL_HASH);
    w.writeMapHeader(1);
    w.writeArrayHeader(2).writeBytes(ACTION_TX).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(1).writeNull();
    return signedBlock(3, 400, own2.hash(), 9, w.toByteArray());
  }

  /** An output locked by the fixture key. */
  private static byte[] keyTxOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(POOL_HASH, 0, address, 1, 28);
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
