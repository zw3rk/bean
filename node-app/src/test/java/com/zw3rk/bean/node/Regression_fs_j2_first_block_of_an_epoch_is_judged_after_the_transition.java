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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.ChainDbReorgExecutor.BranchLedgerValidator.Decision;
import com.zw3rk.bean.node.ChainDbReorgExecutor.BranchLedgerValidator.Verdict;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FS-J2: the first block of an epoch is judged against the ledger state AFTER the epoch transition
 * into that epoch, as upstream judges it (TICK before BBODY) and as bean's own fold applies it. The
 * ledger-state tracker crosses the boundary only while it folds that block, so before FS-J2 the
 * judge read the reward balances from before the payout: a withdrawal, in the first block of an
 * epoch, of a reward paid at the boundary was reported as {@code IncompleteWithdrawals} although
 * the chain accepts it. An enforcing judge then refuses a canonical block: the settled catch-up
 * stage stops there, and the follower under {@code -Dcardano.bean.multipeer.ledgerGate=enforce}
 * refuses the first block of an epoch.
 *
 * <p>Every case runs on a real {@link LedgerStateTracker} wired into the {@link BlockValidator} by
 * the production step ({@link StatefulValidationWiring#wireLedgerStateIntoMempool}), through the
 * three judges: {@link MultiPeerBranchLedgerGate#validate} (the follower's gate), {@link
 * SettledCatchUpWiring#ledgerJudge} (the stage's judge) and {@link BlockValidator#check} (the
 * single-block judgement).
 *
 * <p>The state: epoch 3, 100-slot epochs. Pool A made every block of epoch 2 and pays its leader
 * reward to {@code K}; pool B retires at the boundary into epoch 4 and its deposit returns to
 * {@code R}; {@code U} delegated to pool A when the reward snapshot was taken and has no account.
 */
final class Regression_fs_j2_first_block_of_an_epoch_is_judged_after_the_transition {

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
  private static final byte[] V_SEED = SyntheticConwayChain.filled(32, 0x56);
  private static final Credential K = credential(K_SEED);
  private static final Credential R = credential(R_SEED);
  private static final Credential U = credential(U_SEED);
  private static final Credential V = credential(V_SEED);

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
   * {@code signer} registers the fresh stake credential {@code c} without touching any reward
   * account: stake_registration = (0, stake_credential). Tag 0 carries no deposit and needs no
   * witness, so the signer is any funded key.
   */
  private static Spec register(byte[] signer, int n, Credential c) {
    byte[] certificate =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(c.hash())
            .toByteArray();
    return new Spec(owned(signer, n), signer, -1, -1, certificate, null, 0);
  }

  /**
   * {@code signer} registers its own stake key and delegates it to {@code pool} in the same
   * transaction, without touching any reward account: stake_reg_deleg_cert = (11,
   * stake_credential, pool_keyhash, coin). The credential authorizes, so it signs its own
   * transaction; the deposit coin is 0, unchecked with the null parameters of this fixture.
   */
  private static Spec registerDeleg(byte[] signer, int n, byte[] pool) {
    byte[] certificate =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(11)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credential(signer).hash())
            .writeBytes(pool)
            .writeUInt(0)
            .toByteArray();
    return new Spec(owned(signer, n), signer, -1, -1, certificate, null, 0);
  }

  /**
   * {@code signer} delegates its own stake key to {@code pool} without touching any reward
   * account: stake_delegation = (2, stake_credential, pool_keyhash). The credential authorizes,
   * so it signs its own transaction.
   */
  private static Spec delegate(byte[] signer, int n, byte[] pool) {
    byte[] certificate =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credential(signer).hash())
            .writeBytes(pool)
            .toByteArray();
    return new Spec(owned(signer, n), signer, -1, -1, certificate, null, 0);
  }

  /**
   * {@code signer} deregisters the stake key of {@code cosigner} without touching any reward
   * account: stake_deregistration = (1, stake_credential). The credential authorizes, so its key
   * co-signs a transaction spending the signer's input.
   */
  private static Spec deregisterOnly(byte[] signer, int n, Credential c, byte[] cosigner) {
    byte[] certificate =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(c.hash())
            .toByteArray();
    return new Spec(owned(signer, n), signer, -1, -1, certificate, cosigner, 0);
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

  // ── the three judges ─────────────────────────────────────────────────────────────────────────

  /** The verdict of each judge on one leg, judged against {@code node}'s state. */
  private record Judged(boolean gate, String gateDetail, boolean stage, boolean single) {
    boolean allAccept() {
      return !gate && !stage && !single;
    }

    boolean allRefuse() {
      return gate && stage && single;
    }
  }

  private static Judged judge(Node node, List<ReorgCoordinator.ForkBlock> leg) {
    Verdict verdict = node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE).validate(true, leg);
    boolean stage;
    try {
      SettledCatchUpWiring.ledgerJudge(node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE))
          .judge(leg);
      stage = false;
    } catch (SettledCatchUpStore.Refusal refusal) {
      assertEquals(SettledCatchUpMetrics.Reason.LEDGER_REFUSED, refusal.reason());
      stage = true;
    }
    // The single-block judgement is of the leg's first block (every leg here is one block, or its
    // verdict is decided by the first).
    ReorgCoordinator.ForkBlock first = leg.get(0);
    boolean single;
    try {
      single = !node.validator.check(first.point().slot(), first.point().hash(), bodyOf(first));
    } catch (ValidationException rejected) {
      single = true;
    }
    return new Judged(verdict.refuse(), verdict.detail(), stage, single);
  }

  private static void assertAccepted(Judged j) {
    assertTrue(j.allAccept(), "every judge must accept: " + j);
  }

  private static void assertRefused(Judged j, String rule) {
    assertTrue(j.allRefuse(), "every judge must refuse: " + j);
    assertTrue(j.gateDetail().contains(rule), "expected " + rule + " in: " + j.gateDetail());
  }

  // ── (1) a reward paid at the boundary is withdrawn in the first block of the epoch ───────────

  @Test
  void aRewardPaidAtTheBoundaryIsWithdrawnInTheFirstBlockOfTheNewEpoch() {
    AfterBoundary after = afterBoundary();
    assertTrue(after.k() > K_BEFORE, "the fixture pays K a reward at the boundary");
    Node node = new Node();
    byte[] before = node.checkpoint();

    assertAccepted(judge(node, List.of(new Chain().next(400, withdraw(K_SEED, 0, after.k())))));

    assertEquals(3, node.tracker.currentEpoch(), "the judge did not move the tracker");
    assertArrayEquals(before, node.checkpoint(), "nor change one byte of its checkpoint");
    assertEquals(0, node.validator.boundaryAbstained(), "and nothing was left unjudged");
  }

  // ── (2) the amount is still judged ───────────────────────────────────────────────────────────

  @Test
  void withdrawingMoreThanWasPaidIsStillRefused() {
    AfterBoundary after = afterBoundary();
    Node node = new Node();
    assertRefused(
        judge(node, List.of(new Chain().next(400, withdraw(K_SEED, 0, after.k() + 1)))),
        "IncompleteWithdrawals");
  }

  @Test
  void withdrawingOnlyTheBalanceFromBeforeTheBoundaryIsRefused() {
    // The verdict from before FS-J2, inverted: the old balance is what the judge used to demand.
    Node node = new Node();
    assertRefused(
        judge(node, List.of(new Chain().next(400, withdraw(K_SEED, 0, K_BEFORE)))),
        "IncompleteWithdrawals");
  }

  // ── (3) what else the boundary does to an account ────────────────────────────────────────────

  @Test
  void theDepositOfAPoolRetiredAtTheBoundaryIsInItsRewardAccount() {
    AfterBoundary after = afterBoundary();
    assertEquals(R_BEFORE + POOL_DEPOSIT, after.r(), "the fixture refunds pool B's deposit to R");
    assertAccepted(
        judge(new Node(), List.of(new Chain().next(400, withdraw(R_SEED, 0, after.r())))));
    assertRefused(
        judge(new Node(), List.of(new Chain().next(400, withdraw(R_SEED, 0, R_BEFORE)))),
        "IncompleteWithdrawals");
  }

  @Test
  void anAccountNotRegisteredAtTheBoundaryIsPaidNothingAndCannotWithdraw() {
    // U's share of pool A's reward has no account to go to: the transition puts it in the
    // treasury, and a withdrawal from U names an account that does not exist.
    assertRefused(
        judge(new Node(), List.of(new Chain().next(400, withdraw(U_SEED, 0, 0)))),
        "WithdrawalsMissingAccounts");
  }

  /**
   * K withdraws its balance and deregisters in the last block of epoch 3; {@code first} is the
   * first block of epoch 4. The same bytes on every call, so every node sees the same chain.
   */
  private static List<ReorgCoordinator.ForkBlock> deregisteredThen(Spec... first) {
    Chain chain = new Chain();
    return List.of(chain.next(399, deregister(K_SEED, 0, K_BEFORE)), chain.next(400, first));
  }

  /** A node that has folded the deregistration, and the first block of epoch 4 to judge on it. */
  private static Judged judgeAfterTheDeregistration(Spec... first) {
    List<ReorgCoordinator.ForkBlock> chain = deregisteredThen(first);
    Node node = new Node();
    node.fold(chain.get(0));
    assertFalse(node.state.isRegistered(K), "the fold deregistered K");
    return judge(node, List.of(chain.get(1)));
  }

  @Test
  void theRewardOfAnAccountDeregisteredBeforeTheBoundaryStaysInTheTreasury() {
    // K is in the snapshot the boundary pays rewards from, and leaves in the last block of the
    // epoch. The transition finds no account to pay, so what K would have been paid stays in the
    // treasury, and the first block of the new epoch is judged against exactly that.
    AfterBoundary paidToK = afterBoundary();
    long reward = paidToK.k() - K_BEFORE;
    List<ReorgCoordinator.ForkBlock> folded = deregisteredThen(plain(R_SEED, 0));
    Node reference = new Node();
    folded.forEach(reference::fold);
    long treasury = reference.state.pots().orElseThrow().treasury();
    assertEquals(paidToK.treasury() + reward, treasury, "K's reward went to the treasury");

    // K has no account in the new epoch: nothing to withdraw, not even the reward it earned. The
    // rule that says so first is the withdrawals-delegated one (it runs before the drain rule, and
    // a deregistered account is delegated to no DRep).
    assertRefused(
        judgeAfterTheDeregistration(withdraw(K_SEED, 1, reward)), "ConwayWdrlNotDelegatedToDRep");
    // The treasury the first block declares is the one that kept K's reward.
    assertAccepted(judgeAfterTheDeregistration(declareTreasury(R_SEED, 0, treasury)));
    assertRefused(
        judgeAfterTheDeregistration(declareTreasury(R_SEED, 0, paidToK.treasury())),
        "ConwayTreasuryValueMismatch");
    // The refund of pool B's deposit is independent of K and is still in R's account.
    assertAccepted(judgeAfterTheDeregistration(withdraw(R_SEED, 0, paidToK.r())));
  }

  @Test
  void theTreasuryOfTheNewEpochIsJudgedInItsFirstBlock() {
    AfterBoundary after = afterBoundary();
    assertTrue(after.treasury() > TREASURY_BEFORE);

    Node right = new Node();
    assertAccepted(
        judge(right, List.of(new Chain().next(400, declareTreasury(K_SEED, 0, after.treasury())))));
    assertTrue(
        right.validator.monitoredJudged(MonitoredRule.TREASURY_VALUE) > 0,
        "the rule compared a value: before FS-J2 it abstained on the first block of an epoch");

    // The treasury from before the boundary is not the treasury of the new epoch. The rule is
    // enforced on the block path (WS65), so every judge refuses.
    assertRefused(
        judge(
            new Node(),
            List.of(new Chain().next(400, declareTreasury(K_SEED, 0, TREASURY_BEFORE)))),
        "ConwayTreasuryValueMismatch");
  }

  // ── (3b) stake certificates without withdrawals in the first block of the epoch ──────────

  /**
   * ZD126: the first block of epoch 4 carries one transaction per stake-certificate shape —
   * registration, registration+delegation, delegation, deregistration — none of which withdraws
   * from or deposits into a reward account. The boundary judge resolves the ticked accounts for
   * exactly the union the account pass judges against ({@link
   * LedgerValidator#openAccountsPass}), so the block path's registration rules find every
   * certificate credential covered and accept the leg. Before the fix the union held only
   * withdrawals, direct deposits and account reads, and catch-up validation refused the leg with
   * {@code reward-account state does not cover}.
   *
   * <p>V is fresh: the first transaction registers it and the last deregisters it (a zero-balance
   * account deregisters cleanly), so every certificate is judged valid on its own merits.
   */
  @Test
  void stakeCertificatesWithoutWithdrawalsAreJudgedInTheFirstBlockOfTheNewEpoch() {
    Node node = new Node();
    byte[] before = node.checkpoint();

    assertAccepted(
        judge(
            node,
            List.of(
                new Chain()
                    .next(
                        400,
                        register(K_SEED, 0, V),
                        registerDeleg(U_SEED, 0, POOL_A),
                        delegate(K_SEED, 1, POOL_A),
                        deregisterOnly(K_SEED, 2, V, V_SEED)))));

    assertEquals(3, node.tracker.currentEpoch(), "the judge did not move the tracker");
    assertArrayEquals(before, node.checkpoint(), "nor change one byte of its checkpoint");
    assertEquals(
        0, node.validator.boundaryAbstained(), "and nothing was left unjudged (no withdrawals)");
  }

  // ── (4) one chunk, two legs, block by block ──────────────────────────────────────────────────

  /**
   * Two blocks before the boundary, two after. K withdraws its old balance in the first block and
   * the reward of the boundary, {@code paid}, in the third (the first of the new epoch).
   */
  private static List<ReorgCoordinator.ForkBlock> crossing(long thirdWithdraws) {
    Chain chain = new Chain();
    return List.of(
        chain.next(398, withdraw(K_SEED, 0, K_BEFORE)),
        chain.next(399, plain(K_SEED, 1)),
        chain.next(400, withdraw(K_SEED, 2, thirdWithdraws)),
        chain.next(401, withdraw(K_SEED, 3, 0)));
  }

  private static SettledCatchUpStore stageStore(ChainDb db, Node node) {
    MultiPeerBranchLedgerGate gate = node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    return new SettledCatchUpStore(
        db,
        SNAPSHOT,
        new SettledCatchUpStore.Checks(
            null,
            null,
            SettledCatchUpWiring.ledgerJudge(gate),
            SettledCatchUpWiring.applier(db, node.sink())),
        p -> true,
        () -> null,
        () -> {});
  }

  private static List<byte[]> raw(List<ReorgCoordinator.ForkBlock> blocks) {
    List<byte[]> out = new ArrayList<>();
    blocks.forEach(b -> out.add(b.rawBlock()));
    return out;
  }

  /** The index of the first block a driver refused, or -1 when it took the whole chain. */
  private interface Driver {
    int drive(Node node, List<ReorgCoordinator.ForkBlock> chain) throws Exception;
  }

  private static int twoLegs(Node node, List<ReorgCoordinator.ForkBlock> chain) {
    MultiPeerBranchLedgerGate gate = node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    int from = 0;
    while (from < chain.size()) {
      long[] slots = new long[chain.size() - from];
      for (int i = 0; i < slots.length; i++) {
        slots[i] = chain.get(from + i).point().slot();
      }
      int to = from + gate.judgeablePrefix(true, slots);
      if (gate.validate(true, chain.subList(from, to)).refuse()) {
        return from;
      }
      chain.subList(from, to).forEach(node::fold);
      from = to;
    }
    return -1;
  }

  private static int blockByBlock(Node node, List<ReorgCoordinator.ForkBlock> chain) {
    MultiPeerBranchLedgerGate gate = node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    for (int i = 0; i < chain.size(); i++) {
      if (gate.validate(true, List.of(chain.get(i))).refuse()) {
        return i;
      }
      node.fold(chain.get(i));
    }
    return -1;
  }

  private static int singleBlockJudgement(Node node, List<ReorgCoordinator.ForkBlock> chain) {
    for (int i = 0; i < chain.size(); i++) {
      ReorgCoordinator.ForkBlock b = chain.get(i);
      try {
        node.validator.check(b.point().slot(), b.point().hash(), bodyOf(b));
      } catch (ValidationException rejected) {
        return i;
      }
      node.fold(b);
    }
    return -1;
  }

  private static int oneChunkThroughTheStage(
      Path dir, Node node, List<ReorgCoordinator.ForkBlock> chain) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir), 2160)) {
      SettledCatchUpStore store = stageStore(db, node);
      try {
        store.applyAndStore(raw(chain));
      } catch (SettledCatchUpStore.Refusal refusal) {
        assertEquals(SettledCatchUpMetrics.Reason.LEDGER_REFUSED, refusal.reason());
        assertEquals(store.storedBlocks(), store.judgedBlocks(), "judged blocks = stored blocks");
        return (int) store.storedBlocks();
      }
      assertEquals(chain.size(), store.storedBlocks());
      assertEquals(chain.size(), store.judgedBlocks(), "judged blocks equal stored blocks");
      return -1;
    }
  }

  @Test
  void oneChunkTwoLegsAndBlockByBlockGiveTheSameVerdicts(@TempDir Path dir) throws Exception {
    long paid = afterBoundary().k() - K_BEFORE;
    List<ReorgCoordinator.ForkBlock> good = crossing(paid);
    // The third block withdraws the reward AND the balance the first block already drained.
    List<ReorgCoordinator.ForkBlock> bad = crossing(paid + K_BEFORE);

    AtomicInteger stores = new AtomicInteger();
    Map<String, Driver> drivers = new java.util.LinkedHashMap<>();
    drivers.put(
        "one chunk through the stage",
        (n, c) -> oneChunkThroughTheStage(dir.resolve("store" + stores.incrementAndGet()), n, c));
    drivers.put("two legs through the gate", (n, c) -> twoLegs(n, c));
    drivers.put("block by block through the gate", (n, c) -> blockByBlock(n, c));
    drivers.put("the single-block judgement", (n, c) -> singleBlockJudgement(n, c));

    byte[] expected = null;
    for (Map.Entry<String, Driver> driver : drivers.entrySet()) {
      Node node = new Node();
      assertEquals(
          -1, driver.getValue().drive(node, good), driver.getKey() + ": the chain is valid");
      assertEquals(4, node.tracker.currentEpoch());
      assertEquals(0, node.state.rewardBalanceOf(K), "K withdrew everything it was paid");
      if (expected == null) {
        expected = node.checkpoint();
      }
      assertArrayEquals(expected, node.checkpoint(), driver.getKey() + ": the same final state");

      Node refusing = new Node();
      assertEquals(
          2,
          driver.getValue().drive(refusing, bad),
          driver.getKey()
              + ": the first block of the new epoch is refused, the two before it kept");
      assertEquals(3, refusing.tracker.currentEpoch(), "the refused block was not folded");
    }
  }

  @Test
  void aDirectJudgementOfAChunkThatCrossesStillStopsAtTheBoundary() {
    // The blocks after the boundary need the transition applied to the state the blocks before
    // them LEAVE, and a direct caller folds nothing in between (FS-J1). Unchanged by FS-J2.
    long paid = afterBoundary().k() - K_BEFORE;
    Node enforcing = new Node();
    Verdict refused =
        enforcing.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE).validate(true, crossing(paid));
    assertTrue(refused.refuse());
    assertEquals(Decision.STATE_UNAVAILABLE, refused.decision());

    Node monitoring = new Node();
    MultiPeerBranchLedgerGate monitor = monitoring.gate(MultiPeerBranchLedgerGate.Mode.MONITOR);
    assertEquals(Decision.VALID, monitor.validate(true, crossing(paid)).decision());
    assertEquals(2, monitor.boundaryUnjudged());
    assertEquals(0, monitor.divergentBranches());
  }

  // ── (5) the fold is the same with and without a judge before it ──────────────────────────────

  @Test
  void theFoldGivesTheSameStateWhetherOrNotTheJudgeRanFirst() {
    AfterBoundary after = afterBoundary();
    ReorgCoordinator.ForkBlock first = new Chain().next(400, withdraw(K_SEED, 0, after.k()));

    Node judged = new Node();
    AtomicInteger hooks = new AtomicInteger();
    judged.tracker.setAfterEpochTick(e -> hooks.incrementAndGet());
    assertAccepted(judge(judged, List.of(first)));
    assertEquals(0, hooks.get(), "the judge runs no boundary hook of the live tracker");
    judged.fold(first);
    assertEquals(1, hooks.get(), "the fold runs it once");

    Node plain = new Node();
    plain.fold(first);

    assertArrayEquals(plain.checkpoint(), judged.checkpoint());
    assertEquals(plain.tracker.appliedPoint(), judged.tracker.appliedPoint());
    assertEquals(0, judged.state.rewardBalanceOf(K));
  }

  // ── (6) what the boundary's governance outcome can still move is not judged ──────────────────

  /** A node whose tracker is told what the boundary enacts, as a node with a RATIFY monitor is. */
  private static Node withGovernance(Credential proposalReturnsTo) {
    Node node = new Node();
    node.tracker.setEnactedIdsForEpoch(e -> List.of());
    // A14: and, as GovernanceBoot wires it beside those sources, the same answer asked without
    // changing the monitor: the boundary enacts nothing.
    node.tracker.setBoundaryGovernance(
        e -> Optional.of(LedgerStateTracker.BoundaryGovernance.NONE));
    // The governance tracker's state, as the boot wires it beside a RATIFY monitor. It tables no
    // treasury withdrawal here.
    node.validator.setGovStateSource(() -> GovState.EMPTY);
    if (proposalReturnsTo != null) {
      Governance.GovActionId id =
          new Governance.GovActionId(SyntheticConwayChain.filled(32, 0x77), 0);
      node.state.seedProposalDeposits(
          Map.of(
              id,
              new Governance.ProposalProcedure(
                  PROPOSAL_DEPOSIT,
                  rewardAccount(proposalReturnsTo),
                  new Governance.GovAction.InfoAction(),
                  Optional.empty())),
          Map.of(id, 50L)); // far from expiring: only an enactment could return it now
    }
    return node;
  }

  @Test
  void aWithdrawalFromAnAccountAnEnactmentCanStillCreditIsNotJudgedAndIsCounted() {
    AfterBoundary after = afterBoundary();
    // K is the deposit-return account of a pending proposal. If the boundary enacts it, K holds
    // the deposit as well; the view of the judge cannot say, so it rules on neither amount.
    for (long amount : List.of(after.k(), after.k() + PROPOSAL_DEPOSIT)) {
      Node node = withGovernance(K);
      MultiPeerBranchLedgerGate gate = node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
      Verdict verdict =
          gate.validate(true, List.of(new Chain().next(400, withdraw(K_SEED, 0, amount))));
      assertFalse(verdict.refuse(), verdict.detail());
      assertEquals(1, gate.boundaryAbstained(), "one withdrawal amount was left unjudged");
      assertEquals(1, node.validator.boundaryAbstained());
    }
    // An account no proposal returns to is judged exactly, on the same node.
    Node node = withGovernance(K);
    assertRefused(
        judge(node, List.of(new Chain().next(400, withdraw(R_SEED, 0, after.r() + 1)))),
        "IncompleteWithdrawals");
    assertAccepted(
        judge(withGovernance(K), List.of(new Chain().next(400, withdraw(R_SEED, 0, after.r())))));
  }

  /**
   * Q6 (default off): the view of the judge was run with the boundary's governance outcome (A14),
   * so the balance of an account a pending proposal returns to is final and its withdrawal amount
   * is judged exactly instead of abstained on. The default (flag off) is the test above.
   */
  @Test
  void withTheCreditedAccountsFlagAWithdrawalFromAPendingReturnAccountIsJudgedExactly() {
    AfterBoundary after = afterBoundary();
    Node right = withGovernance(K);
    right.validator.setJudgeGovernanceCreditedAccounts(true);
    MultiPeerBranchLedgerGate gate = right.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    Verdict verdict =
        gate.validate(true, List.of(new Chain().next(400, withdraw(K_SEED, 0, after.k()))));
    assertFalse(verdict.refuse(), verdict.detail());
    assertEquals(0, gate.boundaryAbstained(), "nothing is left unjudged");
    assertEquals(1, right.validator.governanceCreditedJudged());

    // (-) the boundary enacts nothing, so K does not hold the proposal deposit: refused, where the
    // abstaining default lets it through.
    Node wrong = withGovernance(K);
    wrong.validator.setJudgeGovernanceCreditedAccounts(true);
    assertRefused(
        judge(wrong, List.of(new Chain().next(400, withdraw(K_SEED, 0, after.k() + PROPOSAL_DEPOSIT)))),
        "IncompleteWithdrawals");

    // (-) with no answer for the boundary's outcome the flag changes nothing: still abstained.
    Node unanswered = withGovernance(K);
    unanswered.validator.setJudgeGovernanceCreditedAccounts(true);
    unanswered.tracker.setBoundaryGovernance(null);
    MultiPeerBranchLedgerGate g2 = unanswered.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    assertFalse(
        g2.validate(true, List.of(new Chain().next(400, withdraw(K_SEED, 0, after.k() + PROPOSAL_DEPOSIT))))
            .refuse());
    assertEquals(1, g2.boundaryAbstained());
    assertEquals(0, unanswered.validator.governanceCreditedJudged());
  }

  @Test
  void theTreasuryIsJudgedWhileAProposalIsPendingAndWhenNoneIs() {
    // A14: the view is run with the boundary's governance outcome, so a pending proposal no longer
    // keeps the treasury from being judged.
    AfterBoundary after = afterBoundary();
    Node pending = withGovernance(K);
    assertRefused(
        judge(pending, List.of(new Chain().next(400, declareTreasury(R_SEED, 0, TREASURY_BEFORE)))),
        "ConwayTreasuryValueMismatch");
    assertTrue(pending.validator.monitoredJudged(MonitoredRule.TREASURY_VALUE) > 0);
    Node pendingRight = withGovernance(K);
    assertAccepted(
        judge(
            pendingRight,
            List.of(new Chain().next(400, declareTreasury(R_SEED, 0, after.treasury())))));
    assertEquals(0, pendingRight.validator.boundaryAbstained());

    // Without that answer (a tracker whose RATIFY source cannot be asked without changing it), the
    // treasury is still not judged while a proposal is pending, and that is counted.
    Node unanswered = withGovernance(K);
    unanswered.tracker.setBoundaryGovernance(null);
    assertAccepted(
        judge(
            unanswered,
            List.of(new Chain().next(400, declareTreasury(R_SEED, 0, TREASURY_BEFORE)))));
    assertEquals(0, unanswered.validator.monitoredJudged(MonitoredRule.TREASURY_VALUE));
    assertTrue(unanswered.validator.boundaryAbstained() > 0);

    Node none = withGovernance(null);
    assertAccepted(
        judge(none, List.of(new Chain().next(400, declareTreasury(R_SEED, 0, after.treasury())))));
    assertTrue(none.validator.monitoredJudged(MonitoredRule.TREASURY_VALUE) > 0);
    assertEquals(0, none.validator.boundaryAbstained());
    assertRefused(
        judge(
            withGovernance(null),
            List.of(new Chain().next(400, declareTreasury(R_SEED, 0, TREASURY_BEFORE)))),
        "ConwayTreasuryValueMismatch");
  }

  @Test
  void withoutAGovernanceStateToReadTheTargetsFromNoWithdrawalAmountIsJudged() {
    // The fold takes a governance outcome, and the judge cannot read which accounts a tabled
    // treasury withdrawal pays: any account may be one. Not a production wiring; fail-safe.
    AfterBoundary after = afterBoundary();
    Node node = new Node();
    node.tracker.setEnactedIdsForEpoch(e -> List.of());
    MultiPeerBranchLedgerGate gate = node.gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    Verdict verdict =
        gate.validate(true, List.of(new Chain().next(400, withdraw(R_SEED, 0, after.r() + 1))));
    assertFalse(verdict.refuse(), verdict.detail());
    assertEquals(1, gate.boundaryAbstained());
  }

  // ── (7) the MONITOR worker judges after the fold and cannot be shown the transition ──────────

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

  @Test
  void theMonitorWorkerReportsNoFalseDivergenceForTheFirstBlockOfAnEpoch() throws Exception {
    AfterBoundary after = afterBoundary();
    Node node = new Node();
    Monitored judged = monitorJudges(node, withdraw(K_SEED, 0, after.k()));
    assertEquals(1, judged.judged());
    assertEquals(0, judged.unjudged());
    assertEquals(1, judged.verdicts().size());
    assertEquals(
        Decision.VALID, judged.verdicts().get(0).decision(), judged.verdicts().get(0).detail());
    assertEquals(
        0,
        judged.abstained(),
        "D12: the worker is handed the tracker's own view of the transition, so the amount is"
            + " judged (the abstain path without a handle: Regression_d12_boundary_view_handle)");
    assertEquals(
        1,
        node.validator.boundaryViewJudged(),
        "the one withdrawn account was judged against the handed view");
  }

  @Test
  void theMonitorWorkerStillReportsAWithdrawalFromAnAccountThatDoesNotExist() throws Exception {
    // Registration is not changed by an epoch transition, so the worker still judges it.
    Monitored judged = monitorJudges(new Node(), withdraw(U_SEED, 0, 0));
    assertEquals(1, judged.verdicts().size());
    Verdict verdict = judged.verdicts().get(0);
    assertEquals(Decision.INVALID, verdict.decision());
    assertTrue(verdict.detail().contains("WithdrawalsMissingAccounts"), verdict.detail());
  }

  @Test
  void twoPartialWithdrawalsFromOneAccountAreNotAFalseDivergenceUnderDijkstrasRule()
      throws Exception {
    // Dijkstra's rule (prototype-2026w36): a withdrawal takes at most the balance, and the account
    // keeps the rest, so one account can be withdrawn from twice in one block. The worker does not
    // know the balance after the payout; whatever stands in for it must pass both withdrawals. The
    // first declared amount alone would leave the second judged against zero.
    LeiosPrototype.arm(LeiosPrototype.W42);
    AfterBoundary after = afterBoundary();
    long first = 1_000_000L;
    long second = 2_000_000L;
    assertTrue(first + second < after.k(), "both are partial withdrawals of what K holds");

    Node node = new Node();
    Monitored judged =
        monitorJudges(node, withdraw(K_SEED, 0, first), withdraw(K_SEED, 1, second));

    assertEquals(1, judged.verdicts().size());
    assertEquals(
        Decision.VALID, judged.verdicts().get(0).decision(), judged.verdicts().get(0).detail());
    assertEquals(0, judged.abstained(), "D12: the handed view settles the balance: judged");
    assertEquals(
        1,
        node.validator.boundaryViewJudged(),
        "the one withdrawn account was judged against the handed view");
  }

  // ── (8) the pools the boundary retires ───────────────────────────────────────────────────────

  private static ProtocolParams withPoolDeposit() {
    // Only poolDeposit is set: a parameter of zero leaves its rule inert.
    return new ProtocolParams(0, 0, 0, POOL_DEPOSIT_PARAM, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0);
  }

  @Test
  void aPoolRetiredAtTheBoundaryRegistersAsANewPoolInTheFirstBlockOfTheEpoch() {
    // The boundary into epoch 4 reaps pool B. Its registration in the first block of epoch 4 is a
    // first registration again and locks a deposit. Before FS-J2 the judge still read B as
    // registered, expected no deposit, and refused the transaction the chain accepts.
    assertAccepted(
        judge(
            new Node(withPoolDeposit()),
            List.of(new Chain().next(400, registerPoolB(K_SEED, 0, POOL_DEPOSIT_PARAM)))));
    assertRefused(
        judge(
            new Node(withPoolDeposit()),
            List.of(new Chain().next(400, registerPoolB(K_SEED, 0, 0)))),
        "value not conserved");
    // One slot earlier, in epoch 3, pool B is registered and the same certificate is a
    // re-registration, which locks nothing: the view is taken only past a boundary.
    assertAccepted(
        judge(
            new Node(withPoolDeposit()),
            List.of(new Chain().next(399, registerPoolB(K_SEED, 0, 0)))));
  }

  @Test
  void theMonitorWorkerDoesNotJudgeALegThatRegistersAPoolTheBoundaryRetires() throws Exception {
    // The worker's pinned certificate state still holds pool B, and the worker cannot be shown the
    // state after the transition. Judged against the pin, the registration below (it pays the
    // deposit, as the chain requires) would be a false "value not conserved". The validator
    // cannot leave one transaction's conservation out, so the leg is not judged, and counted.
    Monitored judged =
        monitorJudges(new Node(withPoolDeposit()), registerPoolB(K_SEED, 0, POOL_DEPOSIT_PARAM));
    assertEquals(List.of(), judged.verdicts(), "no verdict, least of all a divergence");
    assertEquals(0, judged.judged());
    assertEquals(1, judged.unjudged(), "the block is counted as not judged");
  }
}
