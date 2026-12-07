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
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4, minors m3 and m4 of {@link AnchoredBranchLedger}.
 *
 * <p>m3: the committee rides in the leg's certificate state only on top of a candidate certificate
 * state. With no account source (test and boot shapes) the leg carries none and every certificate
 * rule abstains, as before f2cda150b; a hand-made empty state in its place would make a rule that
 * judges "when the state is present" (a DRep voter's {@code VotersDoNotExist}) count a false
 * divergence.
 *
 * <p>m4: a leg that is {@code STATE_UNAVAILABLE} judges nothing, so it abstains from nothing and
 * counts no boundary abstention.
 *
 * <p>Fixture: as {@code Regression_ndc4_fix3_b18_minors}: {@code b0 <- b1 <- own2} is our chain; a
 * candidate extends {@code own2} with one block.
 */
final class Regression_ndc4_fix4_branch_ledger_minors {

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

  /** RV1: the hot key is a real key, so its vote can carry its witness (Conway/UTxO.hs:182-195). */
  private static final byte[] HOT_SEED = SyntheticConwayChain.filled(32, 0x11);

  private static final byte[] HOT_VKEY = Ed25519.derivePublicKey(HOT_SEED);
  private static final byte[] HOT_HASH = Blake2b.hash224(HOT_VKEY);
  private static final Credential MEMBER =
      Credential.keyHash(SyntheticConwayChain.filled(28, 0x01));
  private static final Credential HOT = Credential.keyHash(HOT_HASH);

  /** MEMBER is seated and has authorised HOT. */
  private static final ConstitutionalCommitteeState AUTHORISED =
      ConstitutionalCommitteeState.of(Map.of(MEMBER, Optional.of(HOT)), Map.of(MEMBER, 500L));

  /** MEMBER is seated and has authorised nobody: a vote by HOT is a VotersDoNotExist. */
  private static final ConstitutionalCommitteeState NOT_AUTHORISED =
      ConstitutionalCommitteeState.of(Map.of(), Map.of(MEMBER, 500L));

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

  /** What a judged fork counted for {@link MonitoredRule#COMMITTEE_VOTERS}. */
  private record Counted(
      AnchoredBranchLedger.Outcome outcome,
      long judged,
      long divergences,
      long votersExistDivergences) {}

  private void follow() {
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      sink.applyBlock(b.point(), b.raw());
      tracker.applyBlock(b.point(), b.raw());
      governance.applyBlock(b.point(), b.raw());
    }
  }

  // ── m3: no candidate certificate state, no pinned committee ─────────────────────────────────

  /**
   * (-) No account source: a block with a committee vote is judged, but the leg carries no
   * certificate state, so the committee rule abstains (judged 0) and no certificate rule counts a
   * divergence against a hand-made empty state. Before: {@code EMPTY.withCommittee(...)} was
   * invented and the vote judged.
   */
  @Test
  void aBranchWithoutAnAccountSourceAbstainsFromTheCertificateRules() {
    follow();
    BlockValidator validator = validator(AUTHORISED, point -> Optional.of(AUTHORISED));
    Counted counted = judge(committeeVote(400), validator, null);
    assertEquals(AnchoredBranchLedger.Outcome.VALID, counted.outcome(), counted.toString());
    assertEquals(0, counted.judged(), "no committee verdict without a state: " + counted);
    assertEquals(0L, counted.divergences(), counted.toString());
    assertEquals(0L, counted.votersExistDivergences(), "no false VotersDoNotExist: " + counted);
  }

  /** (+) With the account source the same block is judged against the anchor's committee. */
  @Test
  void aBranchWithAnAccountSourcePinsTheAnchorsCommittee() {
    follow();
    BlockValidator validator = validator(AUTHORISED, point -> Optional.of(AUTHORISED));
    Counted counted = judge(committeeVote(400), validator, tracker);
    assertEquals(1, counted.judged(), "the committee vote is judged: " + counted);
    assertEquals(0L, counted.divergences(), "the hot key is authorised: " + counted);
  }

  // ── m4: an unavailable leg abstains from nothing ──────────────────────────────────────────────

  /**
   * (-) A leg past the anchor's epoch with no parameters for it is unavailable and counts nothing.
   */
  @Test
  void anUnavailableLegCountsNoBoundaryAbstention() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator =
        validator(AUTHORISED, point -> Optional.of(AUTHORISED), null); // no parameters: unavailable
    Counted counted = judge(committeeVote(nextEpoch + 10), validator, tracker);
    assertEquals(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, counted.outcome());
    assertEquals(0L, validator.boundaryAbstained(), "nothing was left out: it was not judged");
  }

  /** (+) The judged twin still counts: one per committee reader. */
  @Test
  void aJudgedLegPastTheBoundaryStillCountsItsAbstention() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator = validator(AUTHORISED, point -> Optional.of(AUTHORISED));
    Counted counted = judge(committeeVote(nextEpoch + 10), validator, tracker);
    assertEquals(AnchoredBranchLedger.Outcome.VALID, counted.outcome(), counted.toString());
    assertEquals(1L, validator.boundaryAbstained());
  }

  /**
   * AD1 (-): a leg refused under parameters that may not be the chain's is STATE_UNAVAILABLE (the
   * C5-PP arm) and abstains from nothing: the abstention is not counted before that verdict.
   */
  @Test
  void ad1AnUncertainParamsLegCountsNoBoundaryAbstention() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator = validator(AUTHORISED, point -> Optional.of(AUTHORISED));
    validator.markProtocolParamsUncertain(EPOCHS.epochOf(nextEpoch), "AD1: uncertain");
    AnchoredBranchLedger.Outcome outcome =
        judgeRefused(committeeVote(nextEpoch + 10), validator);
    assertEquals(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, outcome);
    assertEquals(0L, validator.boundaryAbstained(), "AD1: not judged, so nothing abstained");
  }

  /** AD1 (+, regression): a refusal with certain parameters is INVALID and still counts. */
  @Test
  void ad1ACertainRefusalIsInvalidAndStillCountsItsAbstention() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator = validator(AUTHORISED, point -> Optional.of(AUTHORISED));
    AnchoredBranchLedger.Outcome outcome =
        judgeRefused(committeeVote(nextEpoch + 10), validator);
    assertEquals(AnchoredBranchLedger.Outcome.INVALID, outcome);
    assertEquals(1L, validator.boundaryAbstained());
  }

  private AnchoredBranchLedger.Outcome judgeRefused(BuiltBlock block, BlockValidator validator) {
    List<BlockValidator.BranchBlock> blocks =
        List.of(
            new BlockValidator.BranchBlock(
                block.point().slot(), ConwayShapedBody.of(BlockView.decode(block.raw()))));
    return new AnchoredBranchLedger(sink, validator, tracker, governance)
        .judge(own2.point(), blocks, EPOCHS::epochOf, (fork, branchBlock) -> false);
  }

  // ── Fixture ──────────────────────────────────────────────────────────────────────────────────

  private Counted judge(BuiltBlock block, BlockValidator validator, LedgerStateTracker accounts) {
    AtomicLong judged = new AtomicLong();
    AtomicLong divergences = new AtomicLong();
    AtomicLong votersExist = new AtomicLong();
    List<BlockValidator.BranchBlock> blocks =
        List.of(
            new BlockValidator.BranchBlock(
                block.point().slot(), ConwayShapedBody.of(BlockView.decode(block.raw()))));
    AnchoredBranchLedger.Outcome outcome =
        new AnchoredBranchLedger(sink, validator, accounts, governance)
            .judge(
                own2.point(),
                blocks,
                EPOCHS::epochOf,
                (fork, branchBlock) -> {
                  boolean accepted = fork.check(branchBlock.slot(), branchBlock.body());
                  judged.addAndGet(fork.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
                  divergences.addAndGet(
                      fork.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
                  votersExist.addAndGet(
                      fork.monitoredDivergenceCount(MonitoredRule.GOV_VOTERS_EXIST));
                  return accepted;
                });
    return new Counted(outcome, judged.get(), divergences.get(), votersExist.get());
  }

  private static BlockValidator validator(
      ConstitutionalCommitteeState live,
      java.util.function.Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
    return validator(live, atPoint, params());
  }

  private static ProtocolParams params() {
    return new ProtocolParams(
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
  }

  private static BlockValidator validator(
      ConstitutionalCommitteeState live,
      java.util.function.Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint,
      ProtocolParams params) {
    BlockValidator v = new BlockValidator(new HashMap<>(), params, 0);
    v.setEpochOfSlot(EPOCHS::epochOf);
    v.setCommitteeSource(() -> live);
    v.setCommitteeAtPoint(atPoint);
    return v;
  }

  /**
   * The one-transaction block {@code own2 <- vote} whose transaction is a vote by the CC hot key.
   */
  private BuiltBlock committeeVote(long slot) {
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
    // voter = [0, hot key hash]: a committee hot key; one vote YES on one action, no anchor
    w.writeArrayHeader(2).writeUInt(0).writeBytes(HOT_HASH);
    w.writeMapHeader(1);
    w.writeArrayHeader(2).writeBytes(ACTION_TX).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(1).writeNull();
    return signedBlock(3, slot, own2.hash(), 9, w.toByteArray());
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

  /** A block carrying {@code txBody}, witnessed by the fixture key and the hot key. */
  private static BuiltBlock signedBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
            // RV1: the committee hot key votes, so it signs too
            .writeArrayHeader(2)
            .writeBytes(HOT_VKEY)
            .writeBytes(Ed25519.sign(HOT_SEED, ConwayTx.txId(txBody)))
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
