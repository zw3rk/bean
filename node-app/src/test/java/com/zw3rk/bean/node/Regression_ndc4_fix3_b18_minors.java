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
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 minors (fix3): (1) {@link BlockValidator#committeeAt} logs the first miss for an
 * unretained point and then every 64th, and counts every one; (2) the transactions a
 * candidate-branch fork leaves unjudged past the anchor's epoch boundary ({@link
 * AnchoredBranchLedger}) are counted in {@link BlockValidator#boundaryAbstained()}, the counter the
 * leg path uses.
 *
 * <p>Fixture: as {@code Regression_ndc4_b18_fork_leg_judges_the_committee_at_its_anchor}: {@code b0
 * <- b1 <- own2} is our chain; a candidate extends {@code own2} with one block whose only
 * transaction is a vote by a committee hot key.
 */
final class Regression_ndc4_fix3_b18_minors {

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
  private record Counted(AnchoredBranchLedger.Outcome outcome, long judged, long divergences) {}

  private void follow() {
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      sink.applyBlock(b.point(), b.raw());
      tracker.applyBlock(b.point(), b.raw());
      governance.applyBlock(b.point(), b.raw());
    }
  }

  // ── the branch path counts its boundary abstentions ───────────────────────────────────────────

  /** (+) A committee-reading transaction past the anchor's epoch is abstained, and counted. */
  @Test
  void aForkBlockPastTheAnchorsEpochCountsItsAbstention() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator = validator(NOT_AUTHORISED, point -> Optional.of(NOT_AUTHORISED));
    Counted counted = judge(committeeVote(nextEpoch + 10), validator);
    assertEquals(AnchoredBranchLedger.Outcome.VALID, counted.outcome(), counted.toString());
    assertEquals(0, counted.judged(), "abstained: " + counted);
    assertEquals(1L, validator.boundaryAbstained(), "the abstention is counted");
  }

  /** (-) The same vote in the anchor's own epoch is judged, not abstained. */
  @Test
  void aForkBlockInTheAnchorsEpochIsNotCountedAsAbstained() {
    follow();
    BlockValidator validator = validator(NOT_AUTHORISED, point -> Optional.of(NOT_AUTHORISED));
    Counted counted = judge(committeeVote(400), validator);
    assertEquals(1, counted.judged(), "judged: " + counted);
    assertEquals(0L, validator.boundaryAbstained());
  }

  /**
   * (-) Past the boundary but reading no committee state: nothing was left out, nothing counted.
   */
  @Test
  void aBlockPastTheEpochThatReadsNoCommitteeStateCountsNothing() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator = validator(NOT_AUTHORISED, point -> Optional.of(NOT_AUTHORISED));
    judge(emptyBlock(3, nextEpoch + 10, own2.hash(), 9), validator);
    assertEquals(0L, validator.boundaryAbstained());
  }

  /** (-) With the committee seam not wired no rule reads a committee, so nothing is abstained. */
  @Test
  void anUnwiredCommitteeCountsNothing() {
    follow();
    long nextEpoch = EPOCHS.firstSlotOf(EPOCHS.epochOf(300) + 1);
    BlockValidator validator = validator(NOT_AUTHORISED, point -> Optional.of(NOT_AUTHORISED));
    validator.setCommitteeSource(null);
    judge(committeeVote(nextEpoch + 10), validator);
    assertEquals(0L, validator.boundaryAbstained());
  }

  // ── committeeAt thins its WARNING ─────────────────────────────────────────────────────────────

  /** (+) 130 misses are all counted and logged three times: the 1st, the 64th and the 128th. */
  @Test
  void anUnretainedPointIsCountedEveryTimeAndLoggedFirstAndEvery64th() {
    BlockValidator validator = validator(AUTHORISED, point -> Optional.empty());
    LedgerPoint point = new LedgerPoint(900, SyntheticConwayChain.filled(32, 0x66));
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    try {
      System.setErr(new PrintStream(errBuf, true));
      for (int i = 0; i < 130; i++) {
        assertEquals(ConstitutionalCommitteeState.UNKNOWN, validator.committeeAt(point));
      }
    } finally {
      System.setErr(savedErr);
    }
    assertEquals(130L, validator.committeeMisses());
    String log = errBuf.toString();
    assertEquals(3, occurrences(log, "committee view not retained"), log);
    assertTrue(log.contains("miss #1)"), log);
    assertTrue(log.contains("miss #64)"), log);
    assertTrue(log.contains("miss #128)"), log);
  }

  /** (-) A retained point and an unwired seam are not misses. */
  @Test
  void aRetainedPointAndAnUnwiredSeamAreNotMisses() {
    LedgerPoint point = new LedgerPoint(900, SyntheticConwayChain.filled(32, 0x66));
    BlockValidator retained = validator(AUTHORISED, p -> Optional.of(NOT_AUTHORISED));
    assertEquals(NOT_AUTHORISED, retained.committeeAt(point));
    assertEquals(0L, retained.committeeMisses());
    BlockValidator unwired = validator(AUTHORISED, p -> Optional.empty());
    unwired.setCommitteeSource(null);
    assertEquals(ConstitutionalCommitteeState.UNKNOWN, unwired.committeeAt(point));
    assertEquals(0L, unwired.committeeMisses());
  }

  private static int occurrences(String text, String needle) {
    int n = 0;
    for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
      n++;
    }
    return n;
  }

  // ── Fixture ──────────────────────────────────────────────────────────────────────────────────

  private Counted judge(BuiltBlock block, BlockValidator validator) {
    AtomicLong judged = new AtomicLong();
    AtomicLong divergences = new AtomicLong();
    List<BlockValidator.BranchBlock> blocks =
        List.of(
            new BlockValidator.BranchBlock(
                block.point().slot(), ConwayShapedBody.of(BlockView.decode(block.raw()))));
    AnchoredBranchLedger.Outcome outcome =
        new AnchoredBranchLedger(sink, validator, tracker, governance)
            .judge(
                own2.point(),
                blocks,
                EPOCHS::epochOf,
                (fork, branchBlock) -> {
                  boolean accepted = fork.check(branchBlock.slot(), branchBlock.body());
                  judged.addAndGet(fork.monitoredJudged(MonitoredRule.COMMITTEE_VOTERS));
                  divergences.addAndGet(
                      fork.monitoredDivergenceCount(MonitoredRule.COMMITTEE_VOTERS));
                  return accepted;
                });
    return new Counted(outcome, judged.get(), divergences.get());
  }

  private static BlockValidator validator(
      ConstitutionalCommitteeState live,
      java.util.function.Function<LedgerPoint, Optional<ConstitutionalCommitteeState>> atPoint) {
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
