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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** H-01: the non-linking single-peer path validates exact candidate state before switching. */
final class SinglePeerValidationWindowTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  @Test
  void invalidCandidateLeavesChainSinkAndHeaderStateUntouched(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      HeaderMonitor expected = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);
      adoptHeaders(expected, b0, b1, own2);

      BuiltBlock invalid = blockWithTx(2, 300, b1.hash(), 9, missingInputTx());
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0, true),
                  null,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(invalid.forkBlock(), invalid.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash(), "canonical tip is untouched");
      assertEquals(own2.point(), sink.appliedPoint().orElseThrow(), "sink is untouched");
      assertEquals(expected.nonces(), monitor.nonces(), "speculative nonce fold was discarded");
    }
  }

  // ---- R3 C-1: pre-commit branch-scoped Peras cert monotonicity in the validation window ------

  private static final com.zw3rk.bean.consensus.peras.PerasParams PERAS_PARAMS =
      new com.zw3rk.bean.consensus.peras.PerasParams(
          2,
          3,
          90,
          487,
          30,
          new com.zw3rk.bean.consensus.peras.PerasWeight(15),
          com.zw3rk.bean.consensus.peras.PerasRational.of(3, 4),
          com.zw3rk.bean.consensus.peras.PerasRational.of(2, 100),
          5);

  private static com.zw3rk.bean.consensus.peras.PerasCommittee perasCommittee() {
    Nonce nonce = new Nonce(SyntheticConwayChain.filled(32, 0x5A));
    java.util.List<com.zw3rk.bean.consensus.peras.PerasWfa.Entry> entries = new java.util.ArrayList<>();
    long[] stakes = {400, 350, 150, 60, 40};
    for (int i = 0; i < stakes.length; i++) {
      byte[] pool = new byte[28];
      java.util.Arrays.fill(pool, (byte) (i + 1));
      entries.add(
          new com.zw3rk.bean.consensus.peras.PerasWfa.Entry(
              pool,
              java.math.BigInteger.valueOf(stakes[i]),
              com.zw3rk.bean.crypto.BlsVote.publicKey(perasSecret(i))));
    }
    return com.zw3rk.bean.consensus.peras.PerasCommittee.of(0, nonce, entries, 5);
  }

  private static java.math.BigInteger perasSecret(int i) {
    return com.zw3rk.bean.crypto.BlsVote.secretKeyFromSeed(
        ("peras-window-key-" + i).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  /** A cryptographically valid cert for {@code round} (seats 0,1,2 = 90% quorum, Origin boosted). */
  private static com.zw3rk.bean.consensus.peras.PerasCert validPerasCert(long round) {
    var committee = perasCommittee();
    java.util.List<com.zw3rk.bean.consensus.peras.PerasVote> votes = new java.util.ArrayList<>();
    for (int pool : new int[] {0, 1, 2}) {
      votes.add(
          com.zw3rk.bean.consensus.peras.PerasVoteVerifier.forgeVoteIfEligible(
                  committee,
                  pool,
                  perasSecret(pool),
                  new com.zw3rk.bean.consensus.peras.PerasRoundNo(round),
                  com.zw3rk.bean.consensus.peras.PerasBoostedBlock.origin())
              .orElseThrow());
    }
    var cert = com.zw3rk.bean.consensus.peras.PerasCertVerifier.forgeCert(votes);
    assertTrue(new com.zw3rk.bean.consensus.peras.PerasCertVerifier(PERAS_PARAMS)
        .verify(committee, cert)
        .valid());
    return cert;
  }

  /** A Dijkstra block wrapped in this suite's BuiltBlock shape (stored header rebuilt from fields). */
  private static BuiltBlock dijkstraBlock(
      long blockNo, long slot, byte[] prevHash, long certRound, boolean carriesCert) {
    byte[] segment =
        carriesCert
            ? new CborWriter().writeBytes(validPerasCert(certRound).encode()).toByteArray()
            : null;
    var built =
        SyntheticLeiosBlocks.v2Block(blockNo, slot, prevHash, null, false, null, List.of(), segment);
    return built(new byte[0], built.block());
  }

  @Test
  void regressingPerasForkIsRejectedPreCommitLeavingCanonicalChainIntact(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      HeaderMonitor expected = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      // Canonical chain: b0(1900) -> A1(2000, cert 20) -> A2(2100, cert 22). Rounds sit inside
      // the BBODY expiry window of their slots (90-slot rounds, certMaxRounds 5), so only the
      // branch-monotonicity gate can reject the adversarial fork below.
      BuiltBlock b0 = emptyBlock(0, 1900, new byte[0], 1);
      BuiltBlock a1 = emptyBlock(1, 2000, b0.hash(), 2);
      BuiltBlock a2 = emptyBlock(2, 2100, a1.hash(), 3);
      adopt(db, sink, monitor, b0, a1, a2);
      adoptHeaders(expected, b0, a1, a2);

      var tracker =
          new LedgerStateTracker(
              new com.zw3rk.bean.ledger.conway.LedgerState(), EpochSchedule.forNetwork("preview"));
      tracker.setPerasTrackingEnabled(true);
      tracker.recordPerasCertOnChain(a1.point(), new com.zw3rk.bean.consensus.peras.PerasRoundNo(20));
      tracker.recordPerasCertOnChain(a2.point(), new com.zw3rk.bean.consensus.peras.PerasRoundNo(22));

      var validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
      var resolver =
          new com.zw3rk.bean.consensus.peras.PerasEpochContextResolver(
              new com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext(
                  0,
                  com.zw3rk.bean.consensus.peras.PerasRoundNo.ZERO,
                  new com.zw3rk.bean.consensus.peras.PerasRoundNo(100_000),
                  perasCommittee(),
                  0L,
                  90L));
      validator.setPerasCertEnforcement(
          true, resolver, new com.zw3rk.bean.consensus.peras.PerasCertVerifier(PERAS_PARAMS));
      var window =
          new SinglePeerValidationWindow(monitor, sink, validator, tracker, null);

      // Adversarial fork anchored at A1 (branch latest 20): B1 cert 22 passes the anchor, B2
      // cert 21 regresses against B1 — the whole branch must be refused pre-commit.
      BuiltBlock fb1 = dijkstraBlock(2, 2050, a1.hash(), 22, true);
      BuiltBlock fb2 = dijkstraBlock(3, 2150, fb1.hash(), 21, true);
      BuiltBlock fb3 = dijkstraBlock(4, 2200, fb2.hash(), 0, false);
      var prepared =
          window.prepare(
              a1.point(),
              a1.header().blockNo(),
              List.of(
                  new SinglePeerValidationWindow.CandidateBlock(fb1.forkBlock(), fb1.header()),
                  new SinglePeerValidationWindow.CandidateBlock(fb2.forkBlock(), fb2.header()),
                  new SinglePeerValidationWindow.CandidateBlock(fb3.forkBlock(), fb3.header())));
      assertEquals(
          SinglePeerValidationWindow.Verdict.INVALID,
          prepared.verdict(),
          "regressing in-branch cert (21 <= 22) is refused before any commit");
      assertArrayEquals(a2.hash(), db.tip().orElseThrow().hash(), "canonical tip is untouched");
      assertEquals(a2.point(), sink.appliedPoint().orElseThrow(), "sink applied point untouched");
      assertEquals(expected.nonces(), monitor.nonces(), "HeaderMonitor live state untouched");

      // Contrast: a fork whose certs strictly increase from the ANCHOR (21 > 20, even though
      // 21 <= adopted tip A2's 22) passes the pre-commit monotonicity gate — branch-scoped,
      // never judged against the live tip.
      BuiltBlock fc1 = dijkstraBlock(2, 2050, a1.hash(), 21, true);
      var validPrepared =
          window.prepare(
              a1.point(),
              a1.header().blockNo(),
              List.of(new SinglePeerValidationWindow.CandidateBlock(fc1.forkBlock(), fc1.header())));
      assertEquals(
          SinglePeerValidationWindow.Verdict.VALID,
          validPrepared.verdict(),
          "cert 21 anchored at A1 (latest 20) is branch-valid though below the tip's 22");
    }
  }

  @Test
  void validBoundedBranchSwitchesAndNextHeaderUsesCandidateNonce(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      HeaderMonitor expected = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      BuiltBlock own3 = emptyBlock(3, 400, own2.hash(), 4);
      adopt(db, sink, monitor, b0, b1, own2, own3);

      byte[] spendSeed = SyntheticConwayChain.filled(32, 0x33);
      byte[] spendVkey = Ed25519.derivePublicKey(spendSeed);
      byte[] spentId = SyntheticConwayChain.filled(32, 0x6A);
      settled.put(spentId, 0, keyTxOut(Blake2b.hash224(spendVkey), 1_000), 0);
      byte[] spendingBody = spendingTx(spentId, 0, 1_000);
      BuiltBlock candidate2 =
          blockWithTx(
              2,
              300,
              b1.hash(),
              12,
              spendingBody,
              vkeyWitness(spendVkey, Ed25519.sign(spendSeed, ConwayTx.txId(spendingBody))));
      BuiltBlock candidate3 = emptyBlock(3, 400, candidate2.hash(), 13);
      adoptHeaders(expected, b0, b1, candidate2, candidate3);
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
                  null,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          reorg.offer(candidate2.forkBlock(), candidate2.header()));
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(candidate3.forkBlock(), candidate3.header()));
      assertArrayEquals(candidate3.hash(), db.tip().orElseThrow().hash());
      assertEquals(candidate3.point(), sink.appliedPoint().orElseThrow());
      assertEquals(
          Optional.empty(), sink.selectedHandle().get(spentId, 0), "the valid spend was applied");
      assertEquals(
          true,
          sink.selectedHandle().get(ConwayTx.txId(spendingBody), 0).isPresent(),
          "the valid spend's output was created");
      assertEquals(expected.nonces(), monitor.nonces(), "candidate nonce became the live nonce");

      BuiltBlock next = emptyBlock(4, 500, candidate3.hash(), 14);
      expected.check(next.header());
      monitor.check(next.header());
      assertEquals(
          expected.nonces(), monitor.nonces(), "the first post-switch header continues exactly");
    }
  }

  @Test
  void validPoolRegistrationUsesExactAncestorMembershipAndRemainsLive(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      LedgerStateTracker ledger =
          new LedgerStateTracker(
              new com.zw3rk.bean.ledger.conway.LedgerState(),
              EpochSchedule.forNetwork("preview"));
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      byte[] poolSeed = SyntheticConwayChain.filled(32, 0x4A);
      byte[] poolVkey = Ed25519.derivePublicKey(poolSeed);
      byte[] poolId = Blake2b.hash224(poolVkey);
      byte[] canonicalSpentId = SyntheticConwayChain.filled(32, 0x59);
      settled.put(canonicalSpentId, 0, keyTxOut(poolId, 1_000), 0);
      byte[] canonicalRegistrationBody = poolRegistrationTx(canonicalSpentId, poolId, 1_000);
      BuiltBlock own2 =
          blockWithTx(
              2,
              300,
              b1.hash(),
              3,
              canonicalRegistrationBody,
              vkeyWitness(
                  poolVkey, Ed25519.sign(poolSeed, ConwayTx.txId(canonicalRegistrationBody))));
      adopt(db, sink, monitor, b0, b1, own2);
      ledger.applyBlock(b0.point(), b0.raw());
      ledger.applyBlock(b1.point(), b1.raw());
      ledger.applyBlock(own2.point(), own2.raw());

      byte[] spentId = SyntheticConwayChain.filled(32, 0x5A);
      settled.put(spentId, 0, keyTxOut(poolId, 1_000), 0);
      byte[] registrationBody = poolRegistrationTx(spentId, poolId, 900);
      BuiltBlock registration =
          blockWithTx(
              2,
              300,
              b1.hash(),
              10,
              registrationBody,
              vkeyWitness(poolVkey, Ed25519.sign(poolSeed, ConwayTx.txId(registrationBody))));
      BlockValidator candidateValidator =
          new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0, 0, 100), 0);
      candidateValidator.requireValidationCertState();
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(monitor, sink, candidateValidator, ledger, null));

      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(registration.forkBlock(), registration.header()));
      assertArrayEquals(registration.hash(), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void candidateForkRetainsRequiredCertificateStateAndRejectsAnUnpaidPoolDeposit(
      @TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      LedgerStateTracker ledger =
          new LedgerStateTracker(
              new com.zw3rk.bean.ledger.conway.LedgerState(),
              EpochSchedule.forNetwork("preview"));
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);
      ledger.applyBlock(b0.point(), b0.raw());
      ledger.applyBlock(b1.point(), b1.raw());
      ledger.applyBlock(own2.point(), own2.raw());

      byte[] poolSeed = SyntheticConwayChain.filled(32, 0x4B);
      byte[] poolVkey = Ed25519.derivePublicKey(poolSeed);
      byte[] poolId = Blake2b.hash224(poolVkey);
      byte[] spentId = SyntheticConwayChain.filled(32, 0x5B);
      settled.put(spentId, 0, keyTxOut(poolId, 1_000), 0);
      byte[] unpaidBody = poolRegistrationTx(spentId, poolId, 1_000);
      BuiltBlock unpaid =
          blockWithTx(
              2,
              300,
              b1.hash(),
              10,
              unpaidBody,
              vkeyWitness(poolVkey, Ed25519.sign(poolSeed, ConwayTx.txId(unpaidBody))));
      BlockValidator candidateValidator =
          new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0, 0, 100), 0, true);
      candidateValidator.requireValidationCertState();
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(monitor, sink, candidateValidator, ledger, null));

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(unpaid.forkBlock(), unpaid.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void inflatedCandidateBlockNumberIsRejectedBeforeForkChoice(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MultiForkUtxoSink sink = sink(new MemorySettled(), null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);

      BuiltBlock inflated = emptyBlock(99, 301, b1.hash(), 9);
      SinglePeerForkReorg reorg = validatingReorg(db, sink, monitor);

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(inflated.forkBlock(), inflated.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash());
      assertEquals(own2.point(), sink.appliedPoint().orElseThrow());
    }
  }

  @Test
  void speculativeHeaderRejectsSkippedOcertCounterWhileLiveMonitorStaysMonitorOnly(
      @TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitorWithOcertBaseline(0L);
      MultiForkUtxoSink sink = sink(new MemorySettled(), null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);

      BuiltBlock skipped = emptyBlockWithOcert(2, 301, b1.hash(), 9, 2);
      SinglePeerForkReorg reorg = validatingReorg(db, sink, monitor);

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(skipped.forkBlock(), skipped.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void laggingOrHashMismatchedUtxoAnchorFailsClosed(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MultiForkUtxoSink sink = sink(new MemorySettled(), null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      db.addBlock(b0.stored());
      sink.applyBlock(b0.point(), b0.raw());
      assertTrue(sink.handleAt(b0.point()).isPresent(), "the exact applied point is retained");
      assertEquals(
          Optional.empty(),
          sink.handleAt(new LedgerPoint(b0.point().slot(), SyntheticConwayChain.filled(32, 0x7F))),
          "a same-slot different hash is not an ancestor handle");
      monitor.check(b0.header());
      db.addBlock(b1.stored());
      monitor.check(b1.header());
      db.addBlock(own2.stored());
      monitor.check(own2.header());

      BuiltBlock candidate2 = emptyBlock(2, 301, b1.hash(), 9);
      SinglePeerForkReorg reorg = validatingReorg(db, sink, monitor);

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_STATE_UNAVAILABLE,
          reorg.offer(candidate2.forkBlock(), candidate2.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash());
      assertEquals(b0.point(), sink.appliedPoint().orElseThrow());
    }
  }

  @Test
  void honestBranchAcrossProtocolParameterEpochSwitchesAndContinues(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);

      BuiltBlock nextEpoch = emptyBlock(2, 86_400, b1.hash(), 9);
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
                  null,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(nextEpoch.forkBlock(), nextEpoch.header()));
      assertArrayEquals(nextEpoch.hash(), db.tip().orElseThrow().hash());
      assertEquals(nextEpoch.point(), sink.appliedPoint().orElseThrow());

      BuiltBlock continued = emptyBlock(3, 86_500, nextEpoch.hash(), 10);
      monitor.check(continued.header());
      assertEquals(1L, monitor.currentEpoch());
    }
  }

  @Test
  void crossEpochBranchUsesTheParametersEffectiveForEachBlock(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      LedgerStateTracker ledger =
          new LedgerStateTracker(
              new com.zw3rk.bean.ledger.conway.LedgerState(),
              EpochSchedule.forNetwork("preview"));
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      BuiltBlock own3 = emptyBlock(3, 400, own2.hash(), 4);
      adopt(db, sink, monitor, b0, b1, own2, own3);
      ledger.applyBlock(b0.point(), b0.raw());
      ledger.applyBlock(b1.point(), b1.raw());

      byte[] seedA = SyntheticConwayChain.filled(32, 0x31);
      byte[] vkeyA = Ed25519.derivePublicKey(seedA);
      byte[] poolA = Blake2b.hash224(vkeyA);
      byte[] inputA = SyntheticConwayChain.filled(32, 0x71);
      settled.put(inputA, 0, keyTxOut(poolA, 1_000), 0);
      byte[] bodyA = poolRegistrationTx(inputA, poolA, 900); // epoch 0 deposit = 100
      BuiltBlock candidate2 =
          blockWithTx(
              2,
              300,
              b1.hash(),
              11,
              bodyA,
              vkeyWitness(vkeyA, Ed25519.sign(seedA, ConwayTx.txId(bodyA))));

      byte[] seedB = SyntheticConwayChain.filled(32, 0x32);
      byte[] vkeyB = Ed25519.derivePublicKey(seedB);
      byte[] poolB = Blake2b.hash224(vkeyB);
      byte[] inputB = SyntheticConwayChain.filled(32, 0x72);
      settled.put(inputB, 0, keyTxOut(poolB, 1_000), 0);
      byte[] bodyB = poolRegistrationTx(inputB, poolB, 800); // epoch 1 deposit = 200
      BuiltBlock candidate3 =
          blockWithTx(
              3,
              86_400,
              candidate2.hash(),
              12,
              bodyB,
              vkeyWitness(vkeyB, Ed25519.sign(seedB, ConwayTx.txId(bodyB))));

      BlockValidator validator =
          new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0, 0, 100), 0);
      validator.refreshProtocolParams(1, new ProtocolParams(0, 0, 0, 200));
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(monitor, sink, validator, ledger, null));

      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          reorg.offer(candidate2.forkBlock(), candidate2.header()));
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(candidate3.forkBlock(), candidate3.header()));
      assertArrayEquals(candidate3.hash(), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void candidateHeaderCommitsBeforeBatchReadinessAndRemainsCoherentIfCloseFails(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      HeaderMonitor candidateExpected = acceptingMonitor();
      MultiForkUtxoSink sink = sink(new MemorySettled(), null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);
      BuiltBlock candidate2 = emptyBlock(2, 301, b1.hash(), 9);
      adoptHeaders(candidateExpected, b0, b1, candidate2);

      BlockSink closeObserver =
          new ForwardingSink(sink) {
            @Override
            public void endReorgBatch() {
              assertEquals(
                  candidateExpected.nonces(),
                  monitor.nonces(),
                  "candidate header state must be live before exact-tip readiness can publish");
              throw new IllegalStateException("deterministic close failure");
            }
          };
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              closeObserver,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
                  null,
                  null));

      assertThrows(
          IllegalStateException.class,
          () -> reorg.offer(candidate2.forkBlock(), candidate2.header()));
      assertEquals(
          candidateExpected.nonces(),
          monitor.nonces(),
          "a failed close cannot leave old headers paired with the committed new ledger");
      assertArrayEquals(candidate2.hash(), db.tip().orElseThrow().hash());
      assertEquals(candidate2.point(), sink.appliedPoint().orElseThrow());
      assertFalse(
          reorg.forgeShouldDeferToNetworkBranch(),
          "the failed offer does not leave a stale buffered-branch forge signal");
    }
  }

  private static SinglePeerForkReorg validatingReorg(
      ChainDb db, MultiForkUtxoSink sink, HeaderMonitor monitor) {
    return new SinglePeerForkReorg(
        db,
        sink,
        true,
        new SinglePeerValidationWindow(
            monitor,
            sink,
            new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
            null,
            null));
  }

  private static MultiForkUtxoSink sink(MemorySettled settled, LedgerPoint base) {
    MultiForkUtxo forks = new MultiForkUtxo(settled, "main");
    return new MultiForkUtxoSink(forks, "main", null, base, 8, 8);
  }

  private static HeaderMonitor acceptingMonitor() {
    PraosNonces initial =
        new PraosNonces(
            new Nonce(SyntheticConwayChain.filled(32, 0x11)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    return new HeaderMonitor(
        initial,
        0,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(8),
        HeaderMonitor.SLOTS_PER_KES_PERIOD,
        HeaderMonitor.MAX_KES_EVOLUTIONS,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) -> true);
  }

  private static HeaderMonitor acceptingMonitorWithOcertBaseline(long counter) {
    PraosNonces initial =
        new PraosNonces(
            new Nonce(SyntheticConwayChain.filled(32, 0x11)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    return new HeaderMonitor(
        initial,
        0,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0),
        Map.of(HexFormat.of().formatHex(ISSUER), counter),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(8),
        HeaderMonitor.SLOTS_PER_KES_PERIOD,
        HeaderMonitor.MAX_KES_EVOLUTIONS,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) -> true);
  }

  private static void adopt(
      ChainDb db, MultiForkUtxoSink sink, HeaderMonitor monitor, BuiltBlock... blocks) {
    for (BuiltBlock block : blocks) {
      db.addBlock(block.stored());
      sink.applyBlock(block.point(), block.raw());
      monitor.check(block.header());
    }
  }

  private static void adoptHeaders(HeaderMonitor monitor, BuiltBlock... blocks) {
    for (BuiltBlock block : blocks) {
      monitor.check(block.header());
    }
  }

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    return built(header, emptyBodyBlock(header));
  }

  private static BuiltBlock emptyBlockWithOcert(
      long blockNo, long slot, byte[] prevHash, int vrfByte, long opcertCounter) {
    byte[] header =
        SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, opcertCounter);
    return built(header, emptyBodyBlock(header));
  }

  private static BuiltBlock blockWithTx(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    return blockWithTx(
        blockNo, slot, prevHash, vrfByte, txBody, new CborWriter().writeMapHeader(0).toByteArray());
  }

  private static BuiltBlock blockWithTx(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody, byte[] witnessSet) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(witnessSet)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return built(header, raw);
  }

  private static byte[] emptyBodyBlock(byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  private static byte[] missingInputTx() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(SyntheticConwayChain.filled(32, 0x7A))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(SyntheticConwayChain.filled(29, 0x61))
        .writeUInt(1)
        .writeUInt(1)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] spendingTx(byte[] txId, long index, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(coin))
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] poolRegistrationTx(byte[] spentId, byte[] poolId, long outputCoin) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spentId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(outputCoin))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(SyntheticConwayChain.filled(32, 0x22))
        .writeUInt(0)
        .writeUInt(0)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(SyntheticConwayChain.filled(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(SyntheticConwayChain.filled(29, 0x60))
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] keyTxOut(byte[] paymentKeyHash, long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(paymentKeyHash, 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] vkeyWitness(byte[] vkey, byte[] signature) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(signature)
        .toByteArray();
  }

  private static BuiltBlock built(byte[] rawHeader, byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    BlockHeader header = view.header();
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

  private abstract static class ForwardingSink implements BlockSink {
    private final BlockSink delegate;

    ForwardingSink(BlockSink delegate) {
      this.delegate = delegate;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      delegate.applyBlock(point, rawBlock);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      delegate.rollbackTo(point);
    }

    @Override
    public void beginReorgBatch() {
      delegate.beginReorgBatch();
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delegate.appliedPoint();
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
    public UtxoRun flush(long slot) throws IOException {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
