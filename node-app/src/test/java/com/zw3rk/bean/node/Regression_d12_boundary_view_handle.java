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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.BoundaryViewHandle;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.ChainDbReorgExecutor.BranchLedgerValidator.Decision;
import com.zw3rk.bean.node.ChainDbReorgExecutor.BranchLedgerValidator.Verdict;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * D12 option C: the MONITOR worker is handed, by reference, the reward view of the real epoch
 * transition the tracker folded, and judges the withdrawal amounts of the first leg of the epoch
 * instead of abstaining on them (see {@code BlockValidator#boundaryViews}, {@link
 * com.zw3rk.bean.ledger.conway.BoundaryViewHandle}). The scenario is the one of the FS-J2
 * tests: epoch 3 into epoch 4, pool A pays {@code K}, pool B retires and refunds {@code R}.
 */
final class Regression_d12_boundary_view_handle {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting(); // one case arms Dijkstra's withdrawal rule
  }

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100;
  private static final EpochSchedule SCHEDULE = EpochSchedule.fromGenesis(EPOCH);
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long PROPOSAL_DEPOSIT = 100_000_000_000L;
  private static final long K_BEFORE = 5_000_000L;
  private static final long R_BEFORE = 1_000_000L;
  private static final long TREASURY_BEFORE = 7_000_000_000L;
  private static final long SEED_COIN = 2_000_000L;

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(390, SNAPSHOT_HASH);
  private static final byte[] POOL_A = SyntheticConwayChain.filled(28, 0xA1);
  // Pool B's id is the hash of a real operator key, so one case can sign its registration.
  private static final byte[] B_OPERATOR_SEED = SyntheticConwayChain.filled(32, 0xB2);
  private static final byte[] POOL_B = Blake2b.hash224(Ed25519.derivePublicKey(B_OPERATOR_SEED));

  /** The {@code poolDeposit} parameter of the cases that judge a pool registration. */
  private static final long POOL_DEPOSIT_PARAM = 1_000_000L;

  private static final byte[] K_SEED = SyntheticConwayChain.filled(32, 0x4B);
  private static final byte[] R_SEED = SyntheticConwayChain.filled(32, 0x52);
  private static final byte[] U_SEED = SyntheticConwayChain.filled(32, 0x55);
  private static final Credential K = credential(K_SEED);
  private static final Credential R = credential(R_SEED);
  private static final Credential U = credential(U_SEED);

  private static Credential credential(byte[] seed) {
    return Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(seed)));
  }

  // ── raw block fixtures ───────────────────────────────────────────────────────────────────────

  private static byte[] keyAddress(byte[] seed) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(seed)), 0, address, 1, 28);
    return address;
  }

  private static byte[] rewardAccount(Credential c) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(c.hash(), 0, account, 1, 28);
    return account;
  }

  /**
   * One transaction: the output it spends, the key that owns it and signs, and what it withdraws
   * from that key's own reward account ({@code withdrawn < 0}: no withdrawal). {@code treasury} is
   * the declared {@code current_treasury_value}, or negative for none.
   */
  private record Spec(
      Transaction.Input input,
      byte[] signer,
      long withdrawn,
      long treasury,
      byte[] certificate,
      byte[] cosigner,
      long locked) {

    /** A transaction without a certificate. */
    Spec(Transaction.Input input, byte[] signer, long withdrawn, long treasury) {
      this(input, signer, withdrawn, treasury, null, null, 0);
    }
  }

  /** The {@code n}-th output {@code seed} owns in the parent UTxO. */
  private static Transaction.Input owned(byte[] seed, int n) {
    return new Transaction.Input(SyntheticConwayChain.filled(32, (seed[0] & 0x0F) * 16 + n), 0);
  }

  private static Spec plain(byte[] signer, int n) {
    return new Spec(owned(signer, n), signer, -1, -1);
  }

  private static Spec withdraw(byte[] signer, int n, long coin) {
    return new Spec(owned(signer, n), signer, coin, -1);
  }

  private static Spec declareTreasury(byte[] signer, int n, long treasury) {
    return new Spec(owned(signer, n), signer, -1, treasury);
  }

  /**
   * {@code signer} withdraws {@code withdrawn} from its reward account and deregisters its stake
   * key in the same transaction: stake_deregistration = (1, stake_credential).
   */
  private static Spec deregister(byte[] signer, int n, long withdrawn) {
    byte[] certificate =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credential(signer).hash())
            .toByteArray();
    return new Spec(owned(signer, n), signer, withdrawn, -1, certificate, null, 0);
  }

  /**
   * A registration of pool B, signed by its operator as well, that locks {@code deposit} out of the
   * spent output: pool_registration = (3, operator, vrf, pledge, cost, margin, reward_account,
   * owners, relays, metadata).
   */
  private static Spec registerPoolB(byte[] signer, int n, long deposit) {
    byte[] certificate =
        new CborWriter()
            .writeArrayHeader(10)
            .writeUInt(3)
            .writeBytes(POOL_B)
            .writeBytes(SyntheticConwayChain.filled(32, 0x2B))
            .writeUInt(0)
            .writeUInt(170_000_000L)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(1)
            .writeBytes(rewardAccount(R))
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeNull()
            .toByteArray();
    return new Spec(owned(signer, n), signer, -1, -1, certificate, B_OPERATOR_SEED, deposit);
  }

  private static byte[] body(Spec s) {
    boolean withdraws = s.withdrawn() >= 0;
    int fields =
        3 + (s.certificate() != null ? 1 : 0) + (withdraws ? 1 : 0) + (s.treasury() >= 0 ? 1 : 0);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(fields)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(s.input().txId())
            .writeUInt(s.input().index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(keyAddress(s.signer()))
            .writeUInt(1)
            .writeUInt(SEED_COIN + Math.max(0, s.withdrawn()) - s.locked())
            .writeUInt(2)
            .writeUInt(0);
    if (s.certificate() != null) {
      w.writeUInt(4).writeArrayHeader(1).writeEncoded(s.certificate());
    }
    if (withdraws) {
      w.writeUInt(5)
          .writeMapHeader(1)
          .writeBytes(rewardAccount(credential(s.signer())))
          .writeUInt(s.withdrawn());
    }
    if (s.treasury() >= 0) {
      w.writeUInt(21).writeUInt(s.treasury());
    }
    return w.toByteArray();
  }

  private static byte[] witnessSet(Spec s, byte[] body) {
    List<byte[]> signers = new ArrayList<>(List.of(s.signer()));
    if (s.cosigner() != null) {
      signers.add(s.cosigner());
    }
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(signers.size());
    for (byte[] signer : signers) {
      w.writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(signer))
          .writeBytes(Ed25519.sign(signer, ConwayTx.txId(body)));
    }
    return w.toByteArray();
  }

  private static byte[] rawBlock(long blockNo, long slot, byte[] prevHash, Spec... txs) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, (int) blockNo, ISSUER, 0);
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(txs.length);
    byte[][] bodies = new byte[txs.length][];
    for (int i = 0; i < txs.length; i++) {
      bodies[i] = body(txs[i]);
      w.writeEncoded(bodies[i]);
    }
    w.writeArrayHeader(txs.length);
    for (int i = 0; i < txs.length; i++) {
      w.writeEncoded(witnessSet(txs[i], bodies[i]));
    }
    return w.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static ReorgCoordinator.ForkBlock fork(byte[] raw) {
    var header = BlockView.decode(raw).header();
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            header.rawHeader(),
            raw),
        new LedgerPoint(header.slot(), header.headerHash()),
        raw);
  }

  /** A chain from the snapshot point: each block links onto the one before it. */
  private static final class Chain {
    private byte[] prev = SNAPSHOT_HASH;
    private long blockNo = 0;

    ReorgCoordinator.ForkBlock next(long slot, Spec... txs) {
      byte[] raw = rawBlock(++blockNo, slot, prev, txs);
      prev = SyntheticConwayChain.hashOf(raw);
      return fork(raw);
    }

    /** A sibling of the block after {@code parent}: the same parent, another slot. */
    ReorgCoordinator.ForkBlock forkAfter(ReorgCoordinator.ForkBlock parent, long slot) {
      return fork(
          rawBlock(++blockNo, slot, SyntheticConwayChain.hashOf(parent.rawBlock()), new Spec[0]));
    }
  }

  private static ConwayBlockBody bodyOf(ReorgCoordinator.ForkBlock block) {
    return ConwayShapedBody.of(BlockView.decode(block.rawBlock()), false);
  }

  // ── the node state: a tracker, the UTxO, and the validator wired as the boot wires it ─────────

  private static PoolParameters params(Credential rewardAccount) {
    return new PoolParameters(
        0L,
        170_000_000L,
        Ratio.ZERO,
        rewardAccount,
        List.of(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static LedgerState state() {
    LedgerState s = new LedgerState();
    String a = HEX.formatHex(POOL_A);
    String b = HEX.formatHex(POOL_B);
    StakeSnapshot snap =
        new StakeSnapshot(
            Map.of(K, 1_000_000_000_000L, U, 1_000_000_000_000L), Map.of(K, POOL_A, U, POOL_A));
    s.seedSnapshots(snap, snap, snap, 3L);
    s.seedPots(new Pots(TREASURY_BEFORE, 14_999_999_099_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
    s.seedPoolVrfKeys(
        Map.of(a, SyntheticConwayChain.filled(32, 0x0A), b, SyntheticConwayChain.filled(32, 0x0B)));
    s.seedPoolParams(Map.of(a, params(K), b, params(R)));
    s.seedCurrentPoolParams(Map.of(a, params(K), b, params(R)));
    s.seedBlocksPrevEpoch(Map.of(a, 30L));
    s.seedRegisteredStake(List.of(K, R)); // U has no account
    s.seedDelegations(Map.of(K, POOL_A));
    s.seedRewards(Map.of(K, K_BEFORE, R, R_BEFORE));
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.seedPendingRetirements(Map.of(b, 4L));
    return s;
  }

  /** One node: the tracker, the live UTxO, and the validator the judges share. */
  private static final class Node {
    final Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    final LedgerState state = state();
    final LedgerStateTracker tracker =
        new LedgerStateTracker(state, SCHEDULE, 20, EPOCH, MAX_SUPPLY);
    final BlockValidator validator;

    Node() {
      this(null);
    }

    /** {@code params} null: no protocol parameters, so no deposit enters value conservation. */
    Node(ProtocolParams params) {
      validator = new BlockValidator(utxo, params, -1, true);
      for (byte[] seed : List.of(K_SEED, R_SEED, U_SEED)) {
        for (int n = 0; n < 8; n++) {
          utxo.put(
              owned(seed, n),
              LedgerValidator.entryOf(
                  new Transaction.Output(keyAddress(seed), Transaction.Value.ada(SEED_COIN))));
        }
      }
      // The boot's own wiring step: reward accounts, certificate state, treasury, VRF ownership,
      // the history pins of the MONITOR hand-off, and (FS-J2) the tickable ledger.
      StatefulValidationWiring.wireLedgerStateIntoMempool(
          tracker, new Mempool(new HashMap<>(), null, -1, 1 << 20), validator);
      validator.setEpochOfSlot(SCHEDULE::epochOf);
      validator.setDRepDelegations(c -> true);
      validator.setEnactedProtocolMajor(() -> 10);
      // The MONITOR hand-off pins the UTxO; a copy stands in for the pinned LSM handle.
      validator.setParentUtxoPin(() -> new HashMap<>(utxo));
    }

    MultiPeerBranchLedgerGate gate(MultiPeerBranchLedgerGate.Mode mode) {
      return MultiPeerBranchLedgerGate.configure(validator, mode, false);
    }

    /** Fold one block: the tracker, then the UTxO, as the composed sink does. */
    void fold(ReorgCoordinator.ForkBlock block) {
      sink().applyBlock(block.point(), block.rawBlock());
    }

    BlockSink sink() {
      return new BlockSink() {
        @Override
        public void applyBlock(LedgerPoint point, byte[] rawBlock) {
          tracker.applyBlock(point, rawBlock);
          for (ConwayBlockBody.BlockTransaction bt :
              ConwayShapedBody.of(BlockView.decode(rawBlock), false).transactions()) {
            bt.tx().inputs().forEach(utxo::remove);
            List<Transaction.Output> outputs = bt.tx().outputs();
            for (int i = 0; i < outputs.size(); i++) {
              utxo.put(
                  new Transaction.Input(bt.tx().txId(), i),
                  LedgerValidator.entryOf(outputs.get(i)));
            }
          }
        }

        @Override
        public void rollbackTo(LedgerPoint point) {
          tracker.rollbackTo(point);
        }
      };
    }

    byte[] checkpoint() {
      return LedgerStateCheckpointCodec.encode(state.snapshot());
    }
  }

  /** What the chain holds after the transition into epoch 4: read off a real fold. */
  private record AfterBoundary(long k, long r, long treasury) {}

  private static AfterBoundary afterBoundary() {
    Node n = new Node();
    n.fold(new Chain().next(400));
    return new AfterBoundary(
        n.state.rewardBalanceOf(K),
        n.state.rewardBalanceOf(R),
        n.state.pots().orElseThrow().treasury());
  }

  private record Monitored(List<Verdict> verdicts, long abstained, long judged, long unjudged) {}

  /**
   * MONITOR as the executor drives it: pin the parent, adopt, then hand the chunk to the worker.
   * The chunk is one block, the first of epoch 4, with {@code transactions}.
   */
  private static Monitored monitorJudges(Node node, Spec... transactions)
      throws InterruptedException {
    // A block of the old epoch first, so the parent of the epoch's first block is a point the
    // tracker's journal holds (the MONITOR pins read the state at the parent from it).
    Chain chain = new Chain();
    ReorgCoordinator.ForkBlock parent = chain.next(399, plain(K_SEED, 7));
    node.fold(parent);
    ReorgCoordinator.ForkBlock block = chain.next(400, transactions);

    MultiPeerBranchLedgerGate gate = node.gate(MultiPeerBranchLedgerGate.Mode.MONITOR);
    List<Verdict> verdicts = Collections.synchronizedList(new ArrayList<>());
    gate.setAsyncVerdictSink(verdicts::add);
    try {
      Object pinned = gate.captureForMonitor(parent.point(), true, List.of(block));
      node.fold(block); // MONITOR adopts first: the tracker is in epoch 4 when the worker judges
      assertEquals(4, node.tracker.currentEpoch());
      gate.enqueueMonitor(pinned);
      assertTrue(gate.awaitMonitor(Duration.ofSeconds(30)));
      assertEquals(0, gate.monitorStale());
      return new Monitored(
          List.copyOf(verdicts),
          gate.boundaryAbstained(),
          gate.monitorJudged(),
          gate.boundaryUnjudged());
    } finally {
      gate.close();
    }
  }

  // ── the worker is handed the view ────────────────────────────────────────────────────────────

  @Test
  void aFirstLegWithdrawalOfWhatTheBoundaryPaidIsJudgedValidNotAbstained() throws Exception {
    AfterBoundary after = afterBoundary();
    Node node = new Node();
    Monitored judged = monitorJudges(node, withdraw(K_SEED, 0, after.k()));
    assertEquals(1, judged.judged());
    assertEquals(1, judged.verdicts().size());
    assertEquals(
        Decision.VALID, judged.verdicts().get(0).decision(), judged.verdicts().get(0).detail());
    assertEquals(0, judged.abstained(), "the amount is judged now, not left out");
    assertEquals(1, node.validator.boundaryViewJudged());
  }

  @Test
  void aWrongFirstLegWithdrawalAmountIsADivergence() throws Exception {
    AfterBoundary after = afterBoundary();
    for (long wrong : new long[] {after.k() + 1, after.k() - 1, K_BEFORE}) {
      Monitored judged = monitorJudges(new Node(), withdraw(K_SEED, 0, wrong));
      assertEquals(1, judged.verdicts().size(), "withdrawing " + wrong);
      Verdict verdict = judged.verdicts().get(0);
      assertEquals(Decision.INVALID, verdict.decision(), "withdrawing " + wrong);
      assertTrue(verdict.detail().contains("IncompleteWithdrawals"), verdict.detail());
      assertEquals(0, judged.abstained());
    }
  }

  @Test
  void theCreditOfAReapedPoolsDepositIsInTheHandedView() throws Exception {
    // R holds R_BEFORE and receives pool B's deposit at the boundary: a credit that is not in the
    // reward update, carried by the handle's other credits.
    AfterBoundary after = afterBoundary();
    assertEquals(R_BEFORE + POOL_DEPOSIT, after.r());
    Monitored judged = monitorJudges(new Node(), withdraw(R_SEED, 0, after.r()));
    assertEquals(Decision.VALID, judged.verdicts().get(0).decision());
    assertEquals(0, judged.abstained());
    Monitored stale = monitorJudges(new Node(), withdraw(R_SEED, 0, R_BEFORE));
    assertEquals(Decision.INVALID, stale.verdicts().get(0).decision());
  }

  /** A tickable ledger that offers no handle: the worker is shown nothing of the transition. */
  private static TickedLedgerView.Source noHandle(LedgerStateTracker tracker) {
    return new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return tracker.currentEpoch();
      }

      @Override
      public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
        return tracker.tickedView(request);
      }

      @Override
      public java.util.Set<String> poolsChangedAtBoundary(long epoch) {
        return tracker.poolsChangedAtBoundary(epoch);
      }
    };
  }

  @Test
  void withoutAHandleTheWorkerStillAbstainsOnTheAmount() throws Exception {
    AfterBoundary after = afterBoundary();
    for (long amount : new long[] {after.k(), after.k() + 1}) {
      Node node = new Node();
      node.validator.setTickedLedger(noHandle(node.tracker));
      Monitored judged = monitorJudges(node, withdraw(K_SEED, 0, amount));
      assertEquals(Decision.VALID, judged.verdicts().get(0).decision(), "withdrawing " + amount);
      assertEquals(1, judged.abstained(), "the amount is left unjudged, and counted");
      assertEquals(0, node.validator.boundaryViewJudged());
    }
  }

  // ── the handle's lifetime ────────────────────────────────────────────────────────────────────

  @Test
  void aDryRunPinsNoHandleAndTheRealFoldPinsOne() {
    Node node = new Node();
    Chain chain = new Chain();
    ReorgCoordinator.ForkBlock parent = chain.next(399);
    node.fold(parent);
    TickedLedgerView.Request request =
        new TickedLedgerView.Request(
            400, false, List.of(K), List.of(), List.of(), List.<TickedLedgerView.VrfQuery>of());
    assertTrue(node.tracker.tickedView(request).isPresent());
    assertEquals(3, node.tracker.currentEpoch());
    assertTrue(
        node.tracker.boundaryView(4, parent.point()).isEmpty(),
        "the dry run's transition was undone: nothing of it happened");
    node.fold(chain.next(400));
    BoundaryViewHandle handle = node.tracker.boundaryView(4, parent.point()).orElseThrow();
    assertEquals(3, handle.fromEpoch());
    assertEquals(4, handle.enteredEpoch());
    assertEquals(parent.point(), handle.parent());
    assertEquals(after().k(), K_BEFORE + handle.creditOf(K));
    assertTrue(
        node.tracker.boundaryView(4, new LedgerPoint(399, SNAPSHOT_HASH)).isEmpty(),
        "another parent is another fork: it is not shown this transition");
  }

  @Test
  void onlyTheLastFewBoundariesStayPinned() {
    Node node = new Node();
    Chain chain = new Chain();
    List<LedgerPoint> parents = new ArrayList<>();
    int boundaries = LedgerStateTracker.BOUNDARY_VIEWS_RETAINED + 2;
    for (int i = 0; i < boundaries; i++) {
      long epoch = 4 + i;
      ReorgCoordinator.ForkBlock before = chain.next(epoch * 100 - 1);
      node.fold(before);
      parents.add(before.point());
      node.fold(chain.next(epoch * 100));
      assertEquals(epoch, node.tracker.currentEpoch());
    }
    for (int i = 0; i < boundaries; i++) {
      boolean pinned = i >= boundaries - LedgerStateTracker.BOUNDARY_VIEWS_RETAINED;
      assertEquals(
          pinned,
          node.tracker.boundaryView(4 + i, parents.get(i)).isPresent(),
          "boundary into epoch " + (4 + i));
    }
  }

  // ── review of D12: a frame that folded a certified closure pins no handle ────────────────────

  /** A closure entry the tracker folds like a certified Endorser Block's (it carries no effect). */
  private static final List<byte[]> CLOSURE = List.of(new byte[] {(byte) 0xA0});

  @Test
  void aBoundaryBlockThatFoldedAClosurePinsNoHandle() {
    Node node = new Node();
    Chain chain = new Chain();
    ReorgCoordinator.ForkBlock parent = chain.next(399);
    node.fold(parent);
    ReorgCoordinator.ForkBlock crossing = chain.next(400);
    node.tracker.applyBlock(crossing.point(), crossing.rawBlock(), CLOSURE);
    assertEquals(4, node.tracker.currentEpoch(), "the boundary was crossed");
    assertTrue(
        node.tracker.boundaryView(4, parent.point()).isEmpty(),
        "the closure's withdrawals precede the transition: parent balances plus the credits would"
            + " overstate them, so no view is handed and the judge abstains");
  }

  @Test
  void twoSiblingsOnOneParentCannotShareOrOverwriteAHandle() {
    Node node = new Node();
    Chain chain = new Chain();
    ReorgCoordinator.ForkBlock parent = chain.next(399);
    node.fold(parent);
    ReorgCoordinator.ForkBlock plain = chain.next(400);
    node.fold(plain);
    BoundaryViewHandle handle = node.tracker.boundaryView(4, parent.point()).orElseThrow();
    node.tracker.rollbackTo(parent.point());
    // A sibling on the same parent whose frame folds a closure: another post-state, no handle.
    ReorgCoordinator.ForkBlock sibling = new Chain().forkAfter(parent, 401);
    node.tracker.applyBlock(sibling.point(), sibling.rawBlock(), CLOSURE);
    assertEquals(4, node.tracker.currentEpoch());
    assertEquals(
        Optional.of(handle),
        node.tracker.boundaryView(4, parent.point()),
        "the closure sibling pinned nothing and did not replace the plain one's handle");
  }

  @Test
  void theJudgedCounterIsExportedAsAMetric() {
    Node node = new Node();
    String text = node.validator.boundaryViewMetrics();
    assertTrue(text.contains("# TYPE ledger_judge_boundary_view_judged counter"));
    assertTrue(text.contains("\nledger_judge_boundary_view_judged 0\n"));
  }

  @Test
  void aSumThatOverflowsIsNoViewNotASaturatedBalance() {
    BoundaryViewHandle h =
        new BoundaryViewHandle(
            3, 4, new LedgerPoint(399, SNAPSHOT_HASH), 400, Map.of(K, Long.MAX_VALUE), Map.of(K, 1L));
    assertThrows(ArithmeticException.class, () -> h.creditOf(K));
    RewardAccountView.Accounts before =
        new RewardAccountView.Accounts(java.util.Set.of(K), Map.of(K, 1L), 0L);
    assertTrue(h.after(before).isEmpty(), "the judge abstains");
    BoundaryViewHandle ok =
        new BoundaryViewHandle(
            3, 4, new LedgerPoint(399, SNAPSHOT_HASH), 400, Map.of(K, 2L), Map.of());
    assertEquals(3L, ok.after(before).orElseThrow().registeredBalances().get(K));
  }

  private static AfterBoundary after() {
    return afterBoundary();
  }
}
