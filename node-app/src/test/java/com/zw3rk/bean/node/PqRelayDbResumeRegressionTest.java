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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.node.pq.PqBlockForger;
import com.zw3rk.bean.node.pq.PqLeaderSchedule;
import com.zw3rk.bean.node.pq.PqNodeGate;
import com.zw3rk.bean.node.pq.PqOpCertTracker;
import com.zw3rk.bean.node.pq.PqPoolKeys;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end regression for the live quantum-dingo relay DB-resume wedge: a relay restarted on
 * its existing store rejected the peer's next OpCert-reuse header (slot 2163, tip at slot 1994)
 * with {@code HEADER_CRYPTO} plus the CN20 judged-and-refused counter, while a from-genesis sync
 * accepted every block. The cause was the per-peer validator's {@link PqOpCertTracker}: {@code
 * fastForwardToAnchor} never seeded it when the intersection anchor was the seed point itself
 * (the from-genesis fallback seeds at the volatile tip, so a resume intersects exactly there),
 * nor for introductions at or below a settled-checkpoint seed. These tests drive the actual
 * production wiring — {@code MultiPeerFollowBoot.validatorFactory} plus {@code
 * MultiPeerFollower.fastForwardToAnchor} — over a {@link ChainDb} closed and reopened from disk.
 */
final class PqRelayDbResumeRegressionTest {

  private static final byte[] EPOCH_NONCE = seed32((byte) 0x07);
  private static final byte[] BODY_HASH = Blake2b.hash256(new byte[] {9});
  private static final long SLOTS_PER_KES_PERIOD = 129_600L;
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400L);
  private static final PraosParams PRAOS =
      new PraosParams(432, Ratio.ONE, SLOTS_PER_KES_PERIOD, 62);

  @AfterEach
  void resetArming() {
    PqHeaderCodec.usePqHeaders(false);
    PqNodeGate.reset();
  }

  private static byte[] seed32(byte fill) {
    byte[] s = new byte[32];
    Arrays.fill(s, fill);
    return s;
  }

  /** The ns8 stored form the forge loop persists: {@code [eraIndex, #6.24(header)]}. */
  private static byte[] ns8(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeCborInCbor(bareHeader)
        .toByteArray();
  }

  /**
   * Volatile-recovery binding for this fixture: the production validator additionally runs
   * {@code FetchedBlockVerifier} over a real fetched body; these forged headers carry a synthetic
   * body, so the test binds identity (number/slot/hash/parent) exactly as production does and
   * leaves the body check to the fetch-path tests.
   */
  private static boolean validRecovered(ImmutableDb.StoredBlock block, byte[] expectedParentHash) {
    BlockHeader header = BlockHeader.decode(block.header());
    return header.isParsed()
        && header.blockNo() == block.blockNo()
        && header.slot() == block.slotNo()
        && Arrays.equals(header.headerHash(), block.hash())
        && Arrays.equals(header.prevHash(), expectedParentHash);
  }

  private static ChainDb open(Path dbDir, int k) {
    return new ChainDb(
        new ImmutableDb(dbDir.resolve("immutable")),
        k,
        dbDir.resolve("volatile-fragment"),
        PqRelayDbResumeRegressionTest::validRecovered);
  }

  private static ChainDb.Block stored(
      long blockNo, long slot, byte[] prevHash, byte[] bareHeader) {
    return new ChainDb.Block(
        blockNo, slot, Blake2b.hash256(bareHeader), prevHash, ns8(bareHeader), new byte[] {1});
  }

  private record Fixture(PqPoolKeys keys, PqBlockForger.Forged b1, PqBlockForger.Forged b2,
      PqBlockForger.Forged b3, byte[] registeredVrfHash) {}

  private static Fixture forgeChain(Path poolDir) throws Exception {
    byte[] paramsSeed = seed32((byte) 0x51);
    PqConfig config = new PqConfig(true, paramsSeed, PqAlgId.SUM6_KES_FN_DSA_512, true);
    PqNodeGate.install(new PqGenesis(config, null));
    PqHeaderCodec.usePqHeaders(true, PqProfile.DINGO);
    Files.createDirectories(poolDir);
    PqWalletKeys.writeLavKeyFiles(
        poolDir.resolve("vrf.skey"), poolDir.resolve("vrf.vkey"), seed32((byte) 0x33), paramsSeed);
    com.zw3rk.bean.crypto.pq.PqSum6Kes kes =
        PqWalletKeys.kesKey(PqAlgId.SUM6_KES_FN_DSA_512, seed32((byte) 0x22));
    PqWalletKeys.writeKesKeyFiles(
        poolDir.resolve(PqPoolKeys.KES_SKEY), poolDir.resolve(PqPoolKeys.KES_VKEY), kes);
    PqWalletKeys.SigSkey cold =
        PqWalletKeys.sigKey(PqAlgId.ML_DSA_65, PqWalletKeys.KIND_COLD, seed32((byte) 0x13));
    PqWalletKeys.OpCertIssued opcert = PqWalletKeys.issueOpCert(cold, kes.publicKey(), 0, 0);
    PqWalletKeys.writeEnvelope(
        poolDir.resolve(PqPoolKeys.OPCERT),
        "NodeOperationalCertificate",
        "Node Operational Certificate",
        opcert.certCbor());
    PqPoolKeys keys = PqPoolKeys.loadFrom(poolDir, config);
    PqLeaderSchedule schedule =
        new PqLeaderSchedule(config, keys.lavSigningSeed(), keys.lavVkeyObject());
    for (long slot : new long[] {100L, 1994L, 2163L}) {
      schedule.compute(slot, slot + 1, EPOCH_NONCE, Ratio.ONE, Ratio.ONE);
    }
    PqBlockForger forger =
        new PqBlockForger(config, keys, schedule, new PqOpCertTracker(), SLOTS_PER_KES_PERIOD);
    PqBlockForger.Forged b1 = forger.forge(100L, 0, null, 10, BODY_HASH, 10, 0, EPOCH_NONCE);
    PqBlockForger.Forged b2 =
        forger.forge(
            1994L, 1, Blake2b.hash256(b1.headerBytes()), 10, BODY_HASH, 10, 0, EPOCH_NONCE);
    PqBlockForger.Forged b3 =
        forger.forge(
            2163L, 2, Blake2b.hash256(b2.headerBytes()), 10, BODY_HASH, 10, 0, EPOCH_NONCE);
    assertTrue(b1.reuseIntroduced(), "block 1 introduces the OpCert");
    assertTrue(!b2.reuseIntroduced() && !b3.reuseIntroduced(), "blocks 2 and 3 reuse it");
    return new Fixture(keys, b1, b2, b3, Blake2b.hash256(keys.lavVkeyObject()));
  }

  private static Fixture forgeChainIog(Path poolDir) throws Exception {
    PqConfig config = PqConfig.iogEnabled(seed32((byte) 0x51), 6000);
    PqNodeGate.install(new PqGenesis(config, null));
    PqHeaderCodec.usePqHeaders(true, PqProfile.IOG);
    Files.createDirectories(poolDir);
    com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes kes =
        com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes.keyGen(seed32((byte) 0x22));
    PqWalletKeys.writeIogKesKeyFiles(
        poolDir.resolve(PqPoolKeys.KES_SKEY), poolDir.resolve(PqPoolKeys.KES_VKEY), kes);
    com.zw3rk.bean.crypto.Vrf.KeyPair vrf =
        com.zw3rk.bean.crypto.Vrf.keypairFromSeed(seed32((byte) 0x33));
    PqWalletKeys.writeKeyEnvelope(
        poolDir.resolve("vrf.skey"), "VRFSigningKey", "VRF Signing Key", vrf.secretKey());
    PqWalletKeys.SigSkey cold =
        PqWalletKeys.sigKey(PqAlgId.ML_DSA_44, PqWalletKeys.KIND_COLD, seed32((byte) 0x13));
    PqWalletKeys.OpCertIssued opcert = PqWalletKeys.issueOpCertIog(cold, kes.publicKey(), 0, 0);
    PqWalletKeys.writeEnvelope(
        poolDir.resolve(PqPoolKeys.OPCERT),
        "NodeOperationalCertificate",
        "Node Operational Certificate",
        opcert.certCbor());
    PqPoolKeys keys = PqPoolKeys.loadFrom(poolDir, config);
    PqBlockForger forger =
        new PqBlockForger(config, keys, null, new PqOpCertTracker(), SLOTS_PER_KES_PERIOD);
    PqBlockForger.Forged b1 = forger.forge(100L, 0, null, 10, BODY_HASH, 10, 0, EPOCH_NONCE);
    PqBlockForger.Forged b2 =
        forger.forge(
            1994L, 1, Blake2b.hash256(b1.headerBytes()), 10, BODY_HASH, 10, 0, EPOCH_NONCE);
    PqBlockForger.Forged b3 =
        forger.forge(
            2163L, 2, Blake2b.hash256(b2.headerBytes()), 10, BODY_HASH, 10, 0, EPOCH_NONCE);
    assertTrue(b1.reuseIntroduced(), "IOG block 1 introduces the OpCert");
    assertTrue(!b2.reuseIntroduced() && !b3.reuseIntroduced(), "IOG blocks 2 and 3 reuse it");
    return new Fixture(keys, b1, b2, b3, Blake2b.hash256(keys.vrfVkeyBytes()));
  }

  /** The production per-peer validator factory over a genesis-derived seed at the given point. */
  private static PeerHeaderValidator productionValidator(Fixture fx) {
    PoolDistribution distr =
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(
                    fx.keys().poolId(), fx.registeredVrfHash(), 1, 1, 1)),
            1);
    PraosNonces seed =
        new PraosNonces(
            new Nonce(EPOCH_NONCE), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return MultiPeerFollowBoot.validatorFactory(
            seed, 0L, Map.of(), 0L, distr, EPOCHS, PRAOS, null, null, null, null, null)
        .get();
  }

  private static void assertNextReuseAccepted(
      PeerHeaderValidator validator, PqBlockForger.Forged b3) {
    ProtocolViolationLog violations = ProtocolViolationLog.counting(v -> {});
    validator.setViolationLog(violations);
    long judgedBefore = PeerHeaderValidator.leadershipJudgedWouldReject();
    assertTrue(
        validator.verify(BlockHeader.decode(ns8(b3.headerBytes()))),
        "the reuse header after DB resume must pass KES/VRF/op-cert and CN20 leadership");
    assertEquals(0, violations.count(ProtocolViolationType.HEADER_CRYPTO));
    assertEquals(judgedBefore, PeerHeaderValidator.leadershipJudgedWouldReject());
  }

  @Test
  void volatileOnlyResumeAtTipSeedAcceptsNextReuseHeader(@TempDir Path dir) throws Exception {
    Fixture fx = forgeChain(dir.resolve("pool"));
    Path dbDir = dir.resolve("db");

    // k = 432 (the live genesis): neither block settles; both live only in the volatile fragment,
    // persisted to the sidecar on close exactly as the production store persists them.
    try (ChainDb db = open(dbDir, 432)) {
      assertTrue(db.addBlock(stored(0, 100, new byte[0], fx.b1().headerBytes())));
      assertTrue(
          db.addBlock(
              stored(1, 1994, Blake2b.hash256(fx.b1().headerBytes()), fx.b2().headerBytes())));
      db.awaitSettled();
      assertTrue(db.settledTip().isEmpty(), "empty settled store at the live tip shape");
      assertEquals(1994L, db.tip().orElseThrow().slotNo());
    }

    // Full restart: a brand-new ChainDb from disk resumes at the volatile tip (slot 1994).
    try (ChainDb db = open(dbDir, 432)) {
      assertTrue(db.settledTip().isEmpty(), "still nothing settled after reopen");
      assertEquals(1994L, db.tip().orElseThrow().slotNo(), "volatile tip recovered from disk");
      // The from-genesis fallback seed point is that volatile tip (MultiPeerFollowBoot), and the
      // peer intersects exactly there — the anchor==seed shape that skipped the tracker seed.
      PeerHeaderValidator validator = productionValidator(fx);
      Point seedPoint = Point.at(1994L, Blake2b.hash256(fx.b2().headerBytes()));
      assertTrue(
          MultiPeerFollower.fastForwardToAnchor(
              validator, db, seedPoint, Blake2b.hash256(fx.b2().headerBytes())),
          "production fast-forward to the tip anchor");
      assertNextReuseAccepted(validator, fx.b3());
    }
  }

  @Test
  void settledSeedResumeAcceptsNextReuseHeader(@TempDir Path dir) throws Exception {
    Fixture fx = forgeChain(dir.resolve("pool"));
    Path dbDir = dir.resolve("db");

    // k = 1: block 1 settles into the immutable store, block 2 stays volatile — the second shape.
    try (ChainDb db = open(dbDir, 1)) {
      assertTrue(db.addBlock(stored(0, 100, new byte[0], fx.b1().headerBytes())));
      assertTrue(
          db.addBlock(
              stored(1, 1994, Blake2b.hash256(fx.b1().headerBytes()), fx.b2().headerBytes())));
      db.awaitSettled();
      assertEquals(100L, db.settledTip().orElseThrow().slotNo(), "block 1 settled");
      assertEquals(1994L, db.tip().orElseThrow().slotNo(), "block 2 volatile tip");
    }

    try (ChainDb db = open(dbDir, 1)) {
      assertEquals(100L, db.settledTip().orElseThrow().slotNo());
      assertEquals(1994L, db.tip().orElseThrow().slotNo());
      // A settled nonce checkpoint seeds the validators at block 1; the peer anchors at the tip.
      // Folding block 2 alone never replays block 1's introduction.
      PeerHeaderValidator validator = productionValidator(fx);
      Point checkpointPoint = Point.at(100L, Blake2b.hash256(fx.b1().headerBytes()));
      assertTrue(
          MultiPeerFollower.fastForwardToAnchor(
              validator, db, checkpointPoint, Blake2b.hash256(fx.b2().headerBytes())),
          "production fast-forward from the settled seed");
      assertNextReuseAccepted(validator, fx.b3());
    }
  }

  @Test
  void iogVolatileOnlyResumeAtTipSeedAcceptsNextReuseHeader(@TempDir Path dir) throws Exception {
    Fixture fx = forgeChainIog(dir.resolve("pool"));
    Path dbDir = dir.resolve("db");
    try (ChainDb db = open(dbDir, 432)) {
      assertTrue(db.addBlock(stored(0, 100, new byte[0], fx.b1().headerBytes())));
      assertTrue(
          db.addBlock(
              stored(1, 1994, Blake2b.hash256(fx.b1().headerBytes()), fx.b2().headerBytes())));
      db.awaitSettled();
      assertTrue(db.settledTip().isEmpty(), "IOG: empty settled store at the live tip shape");
    }
    try (ChainDb db = open(dbDir, 432)) {
      assertEquals(1994L, db.tip().orElseThrow().slotNo(), "IOG: volatile tip recovered");
      PeerHeaderValidator validator = productionValidator(fx);
      Point seedPoint = Point.at(1994L, Blake2b.hash256(fx.b2().headerBytes()));
      assertTrue(
          MultiPeerFollower.fastForwardToAnchor(
              validator, db, seedPoint, Blake2b.hash256(fx.b2().headerBytes())),
          "IOG: production fast-forward to the tip anchor");
      assertNextReuseAccepted(validator, fx.b3());
    }
  }
}
