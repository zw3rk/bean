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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.leios.LeiosCertEmbed.Mode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Canary gate, end to end: a REAL {@link ForgeLoop} consults {@code certifySource(poolHex)} in full
 * mode; the forged CertRB is folded through {@link EbFoldingBlockSink} with the REAL {@link
 * LeiosLedgerCertVerifier} under cert.enforce and cert.structural.enforce, and the closure is
 * applied. The delegate is a recording {@link BlockSink}: it sees exactly what the ledger tracker
 * is handed (the EB's txs through {@code applyCertifiedBlock}).
 */
final class LeiosCertEmbedEndToEndTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);
  private static final long PARENT_SLOT = 1000;
  private static final long CERT_SLOT = 1011;

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 5 + i + 1);
    }
    return b;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static final byte[] P0 = pool(0);
  private static final byte[] P1 = pool(1);
  private static final String P0_HEX = HexFormat.of().formatHex(P0);

  /** Records what the sink hands the ledger. */
  private static final class Recording implements BlockSink {
    final List<LedgerPoint> plain = new ArrayList<>();
    final List<LedgerPoint> certified = new ArrayList<>();
    final List<List<byte[]>> closures = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      plain.add(point);
    }

    @Override
    public void applyCertifiedBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      certified.add(point);
      closures.add(closure);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    com.zw3rk.bean.storage.ChainDb chainDb =
        new com.zw3rk.bean.storage.ChainDb(
            new com.zw3rk.bean.storage.ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop l = new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, 129_600, 12, 0);
    l.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return l;
  }

  private record Outcome(
      ForgeLoop.Forged parent,
      ForgeLoop.Forged child,
      Recording ledger,
      EbFoldingBlockSink sink,
      LeiosProducerService svc,
      List<byte[]> closure) {}

  /**
   * Forge the announcing parent, build the producer state, forge at the certify slot, then fold
   * both through the real sink.
   *
   * @param ledgerDist what the REAL ledger verifier judges against; the producer's own committee is
   *     {P0:100, P1:300}. A different one makes the full certificate INVALID.
   */
  private Outcome run(Path dir, LeiosBlsStakeDistribution ledgerDist) throws IOException {
    ForgeLoop loop = loop(dir);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(bytes(90, 32), 48)));
    byte[] announcement =
        new CborWriter().writeArrayHeader(2).writeBytes(eb.id()).writeUInt(48).toByteArray();
    loop.setLeiosAnnounceSource(
        slot -> slot == PARENT_SLOT ? Optional.of(announcement) : Optional.empty());
    ForgeLoop.Forged parent =
        loop.forgeSlot(PARENT_SLOT, bytes(7, 32), Ratio.ONE, Ratio.ONE).orElseThrow();

    LeiosBlsStakeDistribution dist =
        LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                dist,
                LeiosTestStake.operators(List.of(P0)),
                List.of(P0),
                PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    LeiosProducerService.CommitteeState own = svc.currentCommitteeState();
    svc.setSeatEvidenceSource((e, k) -> Optional.of(LeiosSeatEvidence.none(k))); // proven declines
    svc.setCertEmbed(new LeiosCertEmbed(Mode.FULL, P0_HEX, 2_000));

    LeiosProducerService.CommitteeState ledgerState =
        LeiosProducerService.buildCommitteeState(
                0, ledgerDist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
            .orElseThrow();
    LeiosLedgerCertVerifier ledger =
        new LeiosLedgerCertVerifier(
            LeiosTestStake.DEVNET_EPOCHS,
            e ->
                Optional.of(
                    new LeiosLedgerCertVerifier.EpochCommittee(
                        ledgerState.committee(), ledgerState.committeeKeys(), 3, 4)));
    svc.setFullCertVerifier(
        new EbFoldingBlockSink.CertVerifier() {
          @Override
          public CertVerdict verify(byte[] c, byte[] p) {
            return CertVerdict.UNVERIFIABLE;
          }

          @Override
          public CertVerdict verify(byte[] c, byte[] p, long s) {
            return ledger.verifyShadow(c, p, s);
          }
        });

    byte[] parentHash = parent.hash();
    svc.onRbAnnouncement(parentHash, PARENT_SLOT, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(PARENT_SLOT, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(P1), LeiosVoteTally.preimage(parentHash));
    svc.onDemoVotes(
        List.of(
            new DemoLeiosNotify.Vote(parentHash, own.committee().voterId(P1).orElseThrow(), sig)));

    loop.setLeiosCertifySource(svc.certifySource(P0_HEX));
    ForgeLoop.Forged child =
        loop.forgeSlot(CERT_SLOT, bytes(7, 32), Ratio.ONE, Ratio.ONE).orElseThrow();

    List<byte[]> closure = List.of(new CborWriter().writeMapHeader(0).toByteArray());
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, hash) -> Optional.of(closure), ledger);
    sink.setCertEnforce(true);
    sink.setCertStructuralEnforce(true);
    sink.applyBlock(new LedgerPoint(PARENT_SLOT, parentHash), parent.block());
    sink.applyBlock(new LedgerPoint(CERT_SLOT, child.hash()), child.block());
    return new Outcome(parent, child, rec, sink, svc, closure);
  }

  @Test
  void aVerifiedFullVoteCertRbIsForgedAndFoldsUnderEnforce(@TempDir Path dir) throws IOException {
    LeiosBlsStakeDistribution same =
        LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
    Outcome o = run(dir, same);

    PraosHeader h = PraosHeader.decode(o.child().header());
    assertTrue(h.leiosCertified(), "leios_certified");
    assertTrue(h.leiosAnnouncement().isEmpty(), "a CertRB announces nothing");
    assertEquals(1, o.svc().certEmbed().fullEmbeddedCount());

    assertEquals(1, o.ledger().certified.size(), "the CertRB folded as a certified block");
    assertEquals(CERT_SLOT, o.ledger().certified.get(0).slot());
    assertEquals(1, o.ledger().closures.get(0).size(), "the EB's txs are applied");
    assertEquals(o.closure().get(0).length, o.ledger().closures.get(0).get(0).length);
    assertEquals(1, o.ledger().plain.size(), "only the announcing parent folded body-only");
    assertEquals(
        0, o.sink().certObservation().malformedCount(), o.sink().certObservation().statusLine());
  }

  @Test
  void anInvalidFullCertNeverReachesABlockAndThePlainRbFoldsCleanly(@TempDir Path dir)
      throws IOException {
    LeiosBlsStakeDistribution other =
        LeiosTestStake.keyed(
            List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(pool(2), 900)));
    Outcome o = run(dir, other);

    PraosHeader h = PraosHeader.decode(o.child().header());
    assertFalse(h.leiosCertified(), "no certificate in the forged block");
    assertEquals(0, o.svc().certEmbed().fullEmbeddedCount());
    assertEquals(1, o.svc().certEmbed().fallbackCount(LeiosCertEmbed.Fallback.INVALID));
    assertTrue(o.ledger().certified.isEmpty());
    assertEquals(2, o.ledger().plain.size(), "parent and the plain RB both fold body-only");
  }
}
