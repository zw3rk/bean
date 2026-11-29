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
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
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
 * H2 (round-9 review of {@code cc3c128da}): the P7 genesis-fork fix converged forks only while no
 * ledger gate was wired. Under the default ENFORCE gate the executor judges the reorg chunk at an
 * {@link LedgerPoint#ORIGIN} anchor, and every anchor read answered empty on a genesis-based sink
 * ({@code handleAt}, {@code lookupAt}, {@code certStateAt}, {@code govStateAt}), so the branch
 * stayed {@code HELD_UNJUDGED} for ever instead of converging.
 *
 * <p>The fix resolves ORIGIN to the genesis base handle — the HC21 {@code pin(ORIGIN)} /
 * {@code genesisBase()} path for the UTxO, and the journal/point-state anchors the same boot names
 * for accounts, certs and governance — while nothing is settled on a genesis-bootstrapped store.
 * Snapshot-seeded stores never name those anchors, so ORIGIN stays {@code STATE_UNAVAILABLE}
 * there.
 */
final class Regression_h2_genesis_origin_gate {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A key-locked output present in the genesis settled base. */
  private static final byte[] GENESIS_ID = SyntheticConwayChain.filled(32, 0x6A);

  /** An output absent at genesis: spending it is invalid against the genesis state. */
  private static final byte[] ABSENT_ID = SyntheticConwayChain.filled(32, 0x7E);

  /** A from-genesis world whose own block 0 spent the genesis output. */
  private static final class GenesisWorld {
    final MemorySettled settled = new MemorySettled();
    final MultiForkUtxoSink sink;
    final LedgerStateTracker tracker;
    final GovernanceTracker governance;
    final BlockValidator validator;
    final MultiPeerBranchLedgerGate gate;

    GenesisWorld() {
      settled.put(GENESIS_ID, 0, keyTxOut(1_000), 0);
      sink =
          new MultiForkUtxoSink(
              new MultiForkUtxo(settled, "main"), "main", null, FullNodeMain.GENESIS_POINT, 8, 8);
      tracker =
          new LedgerStateTracker(
              new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
      governance = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
      // Mirror PastPointWiring on a from-genesis boot: the state before the first block is the
      // genesis state, named ORIGIN, before anything is folded.
      tracker.seedOriginAnchor();
      governance.seedPointStateAnchor(LedgerPoint.ORIGIN);
      // Our own block 0 spends the genesis output, so the live view differs from genesis: a
      // judgement that fell back to the live tip would answer differently.
      BuiltBlock ours = signedBlock(0, 100, new byte[0], 0xFF, spendTx(GENESIS_ID, 0, keyTxOut(1_000)));
      sink.applyBlock(ours.point(), ours.raw());
      tracker.applyBlock(ours.point(), ours.raw());
      governance.applyBlock(ours.point(), ours.raw());
      validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
      validator.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
      gate =
          MultiPeerBranchLedgerGate.configure(
              validator,
              MultiPeerBranchLedgerGate.Mode.ENFORCE,
              false,
              new AnchoredBranchLedger(sink, validator, tracker, governance));
    }
  }

  /**
   * The discriminating case: a competing block 0 spending the genesis output is VALID against the
   * genesis state (the input is present there) but would be INVALID against our live tip (we
   * already spent it). VALID proves the gate judged at genesis, not at the live tip.
   */
  @Test
  void enforceJudgesAGenesisSpendAgainstTheGenesisStateNotTheLiveTip() {
    GenesisWorld w = new GenesisWorld();
    BuiltBlock fork =
        signedBlock(0, 100, new byte[0], 0x01, spendTx(GENESIS_ID, 0, keyTxOut(1_000)));

    var verdict =
        w.gate.validate(LedgerPoint.ORIGIN, false, List.of(fork.forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        "the genesis output is unspent at the ORIGIN anchor: " + verdict);
    assertFalse(verdict.refuse(), "an enforcing gate adopts what it judged valid: " + verdict);
  }

  /** A block that is invalid against the genesis state is still REJECTED, not held. */
  @Test
  void aBlockInvalidAgainstTheGenesisStateIsRejected() {
    GenesisWorld w = new GenesisWorld();
    BuiltBlock fork =
        signedBlock(0, 100, new byte[0], 0x01, spendTx(ABSENT_ID, 0, keyTxOut(2_000)));

    var verdict =
        w.gate.validate(LedgerPoint.ORIGIN, false, List.of(fork.forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "the input is absent at genesis too: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE refuses an invalid branch: " + verdict);
  }

  /** While nothing is settled on a genesis-based store, every anchor read answers ORIGIN. */
  @Test
  void originReadsAnswerTheGenesisStateWhileNothingIsSettled() {
    GenesisWorld w = new GenesisWorld();

    assertTrue(
        w.sink.handleAt(LedgerPoint.ORIGIN).isPresent(), "the UTxO resolves ORIGIN to genesis");
    assertTrue(
        w.tracker.lookupAt(LedgerPoint.ORIGIN, List.of()).isPresent(),
        "accounts resolve ORIGIN to genesis");
    assertTrue(
        w.tracker.certStateAt(LedgerPoint.ORIGIN, List.of(), List.of()).isPresent(),
        "certs resolve ORIGIN to genesis");
    assertTrue(
        w.governance.govStateAt(LedgerPoint.ORIGIN).isPresent(),
        "governance resolves ORIGIN to genesis");
  }

  /**
   * The snapshot negative: a snapshot-seeded store never names the genesis anchors, so ORIGIN
   * stays {@code STATE_UNAVAILABLE} and an enforcing gate holds the branch instead of judging it
   * against the wrong state.
   */
  @Test
  void snapshotSeededStoresHoldAnOriginAnchor() {
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0x5E);
    LedgerPoint snapPoint = new LedgerPoint(50, snapshotHash);
    MemorySettled settled = new MemorySettled();
    settled.put(GENESIS_ID, 0, keyTxOut(1_000), 0);
    MultiForkUtxoSink sink =
        new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, snapPoint, 8, 8);
    LedgerStateTracker tracker =
        new LedgerStateTracker(
            new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    GovernanceTracker governance =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
    // Mirror LedgerStage on a snapshot boot: the trackers are the snapshot state at its point.
    // No origin anchor is ever named.
    tracker.seedAnchor(snapPoint);
    governance.seedAnchor(snapPoint);
    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            v,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(sink, v, tracker, governance));

    BuiltBlock fork = emptyBlock(0, 100, new byte[0], 0x01);
    var verdict = gate.validate(LedgerPoint.ORIGIN, false, List.of(fork.forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        verdict.decision(),
        "no genesis anchor on a snapshot-seeded store: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE holds what it could not judge: " + verdict);
    assertTrue(sink.handleAt(LedgerPoint.ORIGIN).isEmpty(), "UTxO answers empty for ORIGIN");
    assertTrue(
        tracker.lookupAt(LedgerPoint.ORIGIN, List.of()).isEmpty(), "accounts answer empty");
    assertTrue(
        tracker.certStateAt(LedgerPoint.ORIGIN, List.of(), List.of()).isEmpty(),
        "certs answer empty");
    assertTrue(governance.govStateAt(LedgerPoint.ORIGIN).isEmpty(), "governance answers empty");
  }

  /**
   * N2 (round-9 re-review): the default node posture — no LSQ past points, no shadow — wires the
   * same ORIGIN anchors through {@link PastPointWiring}, not through the past-point path. A from-
   * genesis boot therefore converges a fork whose early block carries a stake registration even
   * with typed priors off. Before the fix only the UTxO resolved (the ledger journal never named
   * ORIGIN and the guards required typed priors), so the cert-bearing branch stayed {@code
   * HELD_UNJUDGED} for ever.
   */
  @Test
  void defaultPostureConvergesACertBearingGenesisFork() {
    DefaultPostureWorld w = new DefaultPostureWorld();
    assertTrue(
        w.tracker.retainedPoints().isEmpty(),
        "typed priors off: seeding the anchors must not make any LSQ pin possible");
    assertTrue(
        w.sink.handleAt(LedgerPoint.ORIGIN).isPresent(), "the UTxO resolves ORIGIN to genesis");
    assertTrue(
        w.tracker.lookupAt(LedgerPoint.ORIGIN, List.of()).isPresent(),
        "accounts resolve ORIGIN to genesis");
    assertTrue(
        w.tracker.certStateAt(LedgerPoint.ORIGIN, List.of(), List.of()).isPresent(),
        "certs resolve ORIGIN to genesis");
    assertTrue(
        w.governance.govStateAt(LedgerPoint.ORIGIN).isPresent(),
        "governance resolves ORIGIN to genesis");

    // The fork's block 0 spends the genesis output and registers the fixture credential, which
    // is unregistered at genesis: VALID against the ORIGIN anchor (and it would read as a
    // duplicate against our live tip, which already spent the output).
    BuiltBlock fork = signedBlock(0, 100, new byte[0], 0x01, regTx());
    var verdict = w.gate.validate(LedgerPoint.ORIGIN, false, List.of(fork.forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        "the registration is fresh at the ORIGIN anchor: " + verdict);
    assertFalse(verdict.refuse(), "an enforcing gate adopts what it judged valid: " + verdict);
  }

  /**
   * N2 negative, same posture: a withdrawal from a never-registered account is judged ({@code
   * INVALID}), not held. Before the fix {@code lookupAt} answered empty with typed priors off,
   * so the gate held the branch as {@code STATE_UNAVAILABLE} instead of judging it.
   */
  @Test
  void defaultPostureJudgesAWithdrawalInsteadOfHoldingIt() {
    DefaultPostureWorld w = new DefaultPostureWorld();
    BuiltBlock fork = signedBlock(0, 100, new byte[0], 0x01, withdrawTx());
    var verdict = w.gate.validate(LedgerPoint.ORIGIN, false, List.of(fork.forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "the account is absent at genesis too: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE refuses a judged-invalid branch: " + verdict);
  }

  /**
   * N3 (round-9 re-review): {@code govStateAt} answers only ORIGIN below the oldest retained
   * checkpoint. A snapshot- or TRUST-seeded point-state anchor keeps reading empty, exactly as on
   * master before H2 widened the branch to every anchor.
   */
  @Test
  void snapshotPointAnchorStaysEmptyInGovStateAt() {
    LedgerPoint snapPoint = new LedgerPoint(50, SyntheticConwayChain.filled(32, 0x5E));
    GovernanceTracker governance =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
    governance.seedPointStateAnchor(snapPoint);
    assertTrue(
        governance.govStateAt(snapPoint).isEmpty(),
        "a snapshot/TRUST anchor is not answered, as on master");
    assertTrue(
        governance.govStateAt(LedgerPoint.ORIGIN).isEmpty(), "ORIGIN is not this boot's anchor");
  }

  /**
   * The default-posture world: the anchors are seeded by the real {@link PastPointWiring} bind
   * with both LSQ properties unset (as on a default node), so typed priors go off and no resolver
   * is bound — exactly the posture the re-review's probe reproduced.
   */
  private static final class DefaultPostureWorld {
    final MemorySettled settled = new MemorySettled();
    final MultiForkUtxoSink sink;
    final LedgerStateTracker tracker;
    final GovernanceTracker governance;
    final BlockValidator validator;
    final MultiPeerBranchLedgerGate gate;

    DefaultPostureWorld() {
      System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
      System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
      settled.put(GENESIS_ID, 0, keyTxOut(1_000), 0);
      sink =
          new MultiForkUtxoSink(
              new MultiForkUtxo(settled, "main"), "main", null, FullNodeMain.GENESIS_POINT, 8, 8);
      tracker =
          new LedgerStateTracker(
              new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
      governance = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
      // The production default-posture boot: seeds the ORIGIN anchors, then switches typed
      // priors off and binds no resolver.
      PastPointWiring.bind(null, null, null, tracker, governance, sink, null, null, 16);
      // Our own block 0 spends the genesis output, so the live view differs from genesis: a
      // judgement that fell back to the live tip would answer differently.
      BuiltBlock ours = signedBlock(0, 100, new byte[0], 0xFF, spendTx(GENESIS_ID, 0, keyTxOut(1_000)));
      sink.applyBlock(ours.point(), ours.raw());
      tracker.applyBlock(ours.point(), ours.raw());
      governance.applyBlock(ours.point(), ours.raw());
      validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
      validator.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
      gate =
          MultiPeerBranchLedgerGate.configure(
              validator,
              MultiPeerBranchLedgerGate.Mode.ENFORCE,
              false,
              new AnchoredBranchLedger(sink, validator, tracker, governance));
    }
  }

  /** A Conway {@code reg_cert} (tag 7) for the fixture credential, with a zero deposit. */
  private static byte[] regCert() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(KEY_HASH)
        .writeUInt(0)
        .toByteArray();
  }

  /** A transaction spending the genesis output and registering the fixture credential. */
  private static byte[] regTx() {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(GENESIS_ID)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(keyTxOut(1_000))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeEncoded(regCert())
        .toByteArray();
  }

  /** A transaction spending the genesis output and withdrawing from an absent account. */
  private static byte[] withdrawTx() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(KEY_HASH, 0, account, 1, 28);
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(GENESIS_ID)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(keyTxOut(1_500))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeBytes(account)
        .writeUInt(500)
        .toByteArray();
  }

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

  private static byte[] spendTx(byte[] txId, long index, byte[] output) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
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
        rawBlock, header, stored, point, new ReorgCoordinator.ForkBlock(stored, point, rawBlock));
  }

  private record BuiltBlock(
      byte[] raw,
      BlockHeader header,
      ChainDb.Block stored,
      LedgerPoint point,
      ReorgCoordinator.ForkBlock forkBlock) {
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
