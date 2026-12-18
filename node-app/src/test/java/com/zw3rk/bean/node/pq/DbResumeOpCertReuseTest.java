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
package com.zw3rk.bean.node.pq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.PqHeaderValidator;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression test for the DB-resume OpCert-reuse seed bug: restarting a node on an existing PQ
 * {@code ChainDb} rebuilt the header validator's OpCert tracker empty, so the peer's next
 * reuse header was refused ({@code PQ_OPCERT_REUSE_NO_ANCESTOR} — surfaced live as {@code
 * HEADER_CRYPTO … failed KES/VRF/op-cert crypto chain}). Each test persists an introduction
 * block into a real {@code ChainDb}, validates the next reuse header against a fresh tracker
 * (refused — the bug), seeds the tracker from the stored headers, and validates again
 * (accepted). Covered for both profiles.
 */
final class DbResumeOpCertReuseTest {

  private static final byte[] EPOCH_NONCE = seed32((byte) 0x07);
  private static final long SLOTS_PER_KES_PERIOD = 3;
  private static final Ratio SIGMA = Ratio.of(1, 2);
  private static final byte[] BODY_HASH = Blake2b.hash256(new byte[] {9});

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

  private static void persistIntro(Path dbDir, byte[] bareHeader, long slot) throws Exception {
    // k = 0 settles the block into the immutable store, so it survives the close/reopen a
    // restart performs (a volatile-only fragment is not the resumed store's durable state).
    try (ChainDb db = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), 0)) {
      boolean linked =
          db.addBlock(
              new ChainDb.Block(
                  0, slot, Blake2b.hash256(bareHeader), new byte[0], ns8(bareHeader), new byte[] {1}));
      assertTrue(linked, "introduction block must link into the fresh ChainDb");
      db.awaitSettled();
    }
  }

  private static PqHeaderPipeline.Context ctx(PqOpCertTracker tracker, byte[] registeredVrfKeyHash) {
    return new PqHeaderPipeline.Context(
        EPOCH_NONCE,
        SLOTS_PER_KES_PERIOD,
        62,
        SIGMA,
        Ratio.ONE,
        registeredVrfKeyHash,
        tracker);
  }

  @Test
  void dingoReuseHeaderValidatesAfterDbResumeSeed(@TempDir Path dir) throws Exception {
    Path poolDir = Files.createDirectories(dir.resolve("pool"));
    byte[] paramsSeed = seed32((byte) 0x51);
    PqConfig config =
        new PqConfig(true, paramsSeed, PqAlgId.SUM6_KES_FN_DSA_512, true);
    PqNodeGate.install(new PqGenesis(config, null));
    PqHeaderCodec.usePqHeaders(true, PqProfile.DINGO);

    PqWalletKeys.writeLavKeyFiles(
        poolDir.resolve("vrf.skey"), poolDir.resolve("vrf.vkey"), seed32((byte) 0x33), paramsSeed);
    PqSum6Kes kes = PqWalletKeys.kesKey(PqAlgId.SUM6_KES_FN_DSA_512, seed32((byte) 0x22));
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
    schedule.compute(0, 3, EPOCH_NONCE, SIGMA, Ratio.ONE);
    PqOpCertTracker forgeTracker = new PqOpCertTracker();
    PqBlockForger forger =
        new PqBlockForger(config, keys, schedule, forgeTracker, SLOTS_PER_KES_PERIOD);

    PqBlockForger.Forged b1 = forger.forge(0, 1, null, 100, BODY_HASH, 10, 0, EPOCH_NONCE);
    assertTrue(b1.reuseIntroduced());
    PqBlockForger.Forged b2 =
        forger.forge(1, 2, Blake2b.hash256(b1.headerBytes()), 100, BODY_HASH, 10, 0, EPOCH_NONCE);
    assertTrue(b1.compact() && !b2.reuseIntroduced());

    persistIntro(dir.resolve("db"), b1.headerBytes(), 0);

    // Simulated restart: a fresh tracker knows no introductions.
    PqOpCertTracker resumed = new PqOpCertTracker();
    PqHeaderPipeline.Context resumedCtx =
        ctx(resumed, Blake2b.hash256(keys.lavVkeyObject()));
    assertTrue(
        PqHeaderPipeline.check(b1.headerBytes(), ctx(new PqOpCertTracker(), resumedCtx.registeredVrfKeyHash()), config)
            .accepted(),
        "the introduction itself is self-contained");
    PqHeaderValidator.Result refused = PqHeaderPipeline.check(b2.headerBytes(), resumedCtx, config);
    assertEquals(Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR), refused.refusal());

    // The DB-resume seed replays the stored introduction; the reuse header now validates.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("db").resolve("immutable")), 0)) {
      assertEquals(1, PqHeaderPipeline.seedTrackerFromChainDb(resumed, db, PqProfile.DINGO));
    }
    PqHeaderValidator.Result accepted = PqHeaderPipeline.check(b2.headerBytes(), resumedCtx, config);
    assertTrue(accepted.accepted(), accepted.detail());
  }

  @Test
  void iogReuseHeaderValidatesAfterDbResumeSeed(@TempDir Path dir) throws Exception {
    Path poolDir = Files.createDirectories(dir.resolve("pool"));
    PqConfig config = PqConfig.iogEnabled(seed32((byte) 0x51), 6000);
    PqNodeGate.install(new PqGenesis(config, null));
    PqHeaderCodec.usePqHeaders(true, PqProfile.IOG);

    IogMlDsaSum6Kes kes = IogMlDsaSum6Kes.keyGen(seed32((byte) 0x22));
    PqWalletKeys.writeIogKesKeyFiles(
        poolDir.resolve(PqPoolKeys.KES_SKEY), poolDir.resolve(PqPoolKeys.KES_VKEY), kes);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seed32((byte) 0x33));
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
    assertTrue(keys.isIog());

    PqOpCertTracker forgeTracker = new PqOpCertTracker();
    PqBlockForger forger =
        new PqBlockForger(config, keys, null, forgeTracker, SLOTS_PER_KES_PERIOD);
    assertTrue(forger.leadsIog(0, EPOCH_NONCE, SIGMA, Ratio.ONE));

    PqBlockForger.Forged b1 = forger.forge(0, 1, null, 100, BODY_HASH, 10, 0, EPOCH_NONCE);
    assertTrue(b1.reuseIntroduced());
    PqBlockForger.Forged b2 =
        forger.forge(1, 2, Blake2b.hash256(b1.headerBytes()), 100, BODY_HASH, 10, 0, EPOCH_NONCE);
    assertTrue(!b2.reuseIntroduced());

    persistIntro(dir.resolve("db"), b1.headerBytes(), 0);

    PqOpCertTracker resumed = new PqOpCertTracker();
    PqHeaderPipeline.Context resumedCtx = ctx(resumed, Blake2b.hash256(keys.vrfVkeyBytes()));
    assertTrue(
        PqHeaderPipeline.check(b1.headerBytes(), ctx(new PqOpCertTracker(), resumedCtx.registeredVrfKeyHash()), config)
            .accepted(),
        "the IOG introduction itself is self-contained");
    PqHeaderValidator.Result refused = PqHeaderPipeline.check(b2.headerBytes(), resumedCtx, config);
    assertEquals(Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR), refused.refusal());

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("db").resolve("immutable")), 0)) {
      assertEquals(1, PqHeaderPipeline.seedTrackerFromChainDb(resumed, db, PqProfile.IOG));
    }
    PqHeaderValidator.Result accepted = PqHeaderPipeline.check(b2.headerBytes(), resumedCtx, config);
    assertTrue(accepted.accepted(), accepted.detail());
  }

}
