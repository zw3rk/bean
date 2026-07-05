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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T2.6 (the T2 gate, forge half) — a forged Dijkstra ranking block embeds a quorum {@link
 * LeiosCertificate} in body segment 4 ({@code leios_cert}) when one is supplied, the body hash
 * binds it, and {@link EbCertVerifier} accepts it; an absent cert ⇒ the canonical dijkstra.cddl
 * {@code leios_certificate/ nil} form, CBOR {@code nil} ({@code 0xf6}), which decodes as "no cert"
 * (#158; the {@code []} empty-array was the superseded play.dev form of #125).
 */
final class LeiosForgeCertTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static ForgeLoop dijkstraLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb,
        vrf,
        coldVkey,
        opcert,
        kes,
        SLOTS_PER_KES_PERIOD,
        Era.DIJKSTRA.protocolMajorLow(),
        0);
  }

  /** A real quorum certificate over a 3-equal-pool committee (τ = 3/4 ⇒ all 3 must sign). */
  private record CertBundle(
      LeiosCertificate cert, LeiosCommittee committee, List<byte[]> keys, byte[] eb, byte[] eid) {}

  private static CertBundle quorumCert() {
    List<PoolStake> dist = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      dist.add(new PoolStake(pid(i), 100));
    }
    LeiosCommittee committee = LeiosCommittee.select(dist, 1, 1);
    List<byte[]> keys = new ArrayList<>();
    List<BigInteger> sks = new ArrayList<>();
    for (LeiosCommittee.Member m : committee.members()) {
      BigInteger sk = BlsVote.secretKeyFromSeed(m.poolId());
      sks.add(sk);
      keys.add(BlsVote.publicKey(sk));
    }
    byte[] eb = bytes(9, 32);
    byte[] eid = bytes(5, 8);
    EbCertifier certifier = new EbCertifier(committee, keys, eid, eb, 3, 4);
    for (int v = 0; v < 3; v++) {
      byte[] poolId = committee.member(v).orElseThrow().poolId();
      certifier.addVote(LeiosVoter.vote(committee, poolId, sks.get(v), eid, eb).orElseThrow());
    }
    return new CertBundle(certifier.certificate().orElseThrow(), committee, keys, eb, eid);
  }

  @Test
  void forgedDijkstraBlockCarriesAVerifiableLeiosCert(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    CertBundle bundle = quorumCert();

    // Wire the cert source: this slot certifies the EB (within its deadline).
    loop.setLeiosCertSource(slot -> Optional.of(bundle.cert().encode()));

    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged forged = loop.forgeSlot(100, bytes(4, 32), one, one).orElseThrow();

    DijkstraBlock rb = DijkstraBlock.decode(forged.block());
    assertTrue(rb.bodyHashValid(), "the body hash binds the embedded leios_cert");
    assertTrue(rb.carriesLeiosCert(), "the RB carries a leios_cert segment");
    assertFalse(rb.carriesPerasCert(), "no peras_cert");

    LeiosCertificate decoded = LeiosCertificate.decode(rb.leiosCert().orElseThrow());
    assertArrayEquals(bundle.cert().encode(), decoded.encode(), "cert spliced byte-identically");
    EbCertVerifier.Result r =
        EbCertVerifier.verify(
            bundle.committee(), bundle.keys(), decoded, bundle.eb(), bundle.eid(), 3, 4);
    assertTrue(r.valid(), "the on-chain cert verifies: " + r.reason());
  }

  @Test
  void absentCertForgesANilPlaceholderSegment(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    // No cert source wired (default absent) ⇒ leios_cert is the canonical dijkstra.cddl
    // `leios_certificate/ nil` no-cert form, CBOR nil (0xf6), which means "no cert" (#158).
    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged forged = loop.forgeSlot(100, bytes(4, 32), one, one).orElseThrow();
    DijkstraBlock rb = DijkstraBlock.decode(forged.block());
    assertTrue(rb.bodyHashValid(), "body hash binds the nil placeholder segments");
    assertFalse(rb.carriesLeiosCert(), "absent cert ⇒ nil leios_cert segment");
    assertEquals(0, rb.transactionCount());
  }

  @Test
  void expiredCertForgesANilPlaceholderSegment(@TempDir Path dir) throws IOException {
    ForgeLoop loop = dijkstraLoop(dir);
    CertBundle bundle = quorumCert();
    // The source returns empty (past the inclusion deadline) ⇒ the canonical nil (0xf6) no-cert
    // form, even though a cert exists. This is the deadline-gating the producer applies before
    // supplying the segment.
    loop.setLeiosCertSource(slot -> Optional.empty());
    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged forged = loop.forgeSlot(100, bytes(4, 32), one, one).orElseThrow();
    DijkstraBlock rb = DijkstraBlock.decode(forged.block());
    assertTrue(rb.bodyHashValid());
    assertFalse(rb.carriesLeiosCert(), "expired/withheld cert ⇒ nil leios_cert segment");
  }
}
