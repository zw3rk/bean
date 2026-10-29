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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The cert shadow: counts what a certificate over every collected vote would have been, verified
 * like a network certificate, and never changes the forge. Committee as in the WP17 regression:
 * local p0 (100) and remote p1 (300), tau 3/4, so p1 alone reaches quorum.
 */
final class LeiosCertShadowTest {

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private final byte[] p0 = pool(0);
  private final byte[] p1 = pool(40);
  private final List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));

  private LeiosProducerService service() {
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    return svc;
  }

  private LeiosProducerService.CommitteeState state() {
    return LeiosProducerService.buildCommitteeState(
            0, LeiosTestStake.keyed(dist), LeiosTestStake.operators(List.of(p0)), List.of(p0))
        .orElseThrow();
  }

  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  /** w32 seats by descending stake: p1 is seat 0, p0 seat 1. */
  private DemoLeiosNotify.Vote vote(byte[] rbHash, byte[] pool, int seat) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(pool), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  /** The verifier a node has: the ledger committee, here the producer's own committee. */
  private CertVerifier sameCommittee() {
    LeiosProducerService.CommitteeState st = state();
    return (cert, hash) ->
        LeiosVoteTally.verify(st.committee(), st.committeeKeys(), hash, LeiosCert.decode(cert), 3, 4)
            ? CertVerdict.VALID
            : CertVerdict.INVALID;
  }

  /** A committee whose seats are permuted: the wrong one. */
  private CertVerifier permutedCommittee() {
    LeiosProducerService.CommitteeState st = state();
    List<byte[]> swapped = new ArrayList<>(st.committeeKeys());
    Collections.reverse(swapped);
    return (cert, hash) ->
        LeiosVoteTally.verify(st.committee(), swapped, hash, LeiosCert.decode(cert), 3, 4)
            ? CertVerdict.VALID
            : CertVerdict.INVALID;
  }

  /** The proven-bit path declines: evidence about the committee, but no certificate proves a seat. */
  private static void declineProven(LeiosProducerService svc) {
    svc.setSeatEvidenceSource(
        (epoch, keys) ->
            Optional.of(LeiosSeatEvidence.none(keys, LeiosSeatEvidence.fingerprint(keys))));
  }

  private LeiosCertShadow attach(LeiosProducerService svc, CertVerifier v) {
    LeiosCertShadow shadow = new LeiosCertShadow(v);
    svc.setCertShadow(shadow);
    return shadow;
  }

  @Test
  void fullCertVerifiesWhileTheProvenPathDeclines() throws Exception {
    LeiosProducerService svc = service();
    declineProven(svc);
    LeiosCertShadow shadow = attach(svc, sameCommittee());
    byte[] rbHash = rb(1);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));

    assertFalse(svc.certifyFor(1015, rbHash, 1000).isPresent(), "proven bits decline");
    shadow.drain();

    assertEquals(1, shadow.evaluatedCount());
    assertEquals(1, shadow.fullVerifiedCount());
    assertEquals(0, shadow.fullInvalidCount());
    assertEquals(0, shadow.provenOkCount());
    assertTrue(shadow.summaryLine().contains("full-verified=1"), shadow.summaryLine());
    assertTrue(shadow.prometheus().contains("bean_leios_cert_shadow_full_verified_total 1"));
  }

  @Test
  void provenPathSuccessIsCountedToo() throws Exception {
    LeiosProducerService svc = service(); // no evidence source: bean-local certificate
    LeiosCertShadow shadow = attach(svc, sameCommittee());
    byte[] rbHash = rb(2);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));

    assertTrue(svc.certifyFor(1015, rbHash, 1000).isPresent());
    shadow.drain();

    assertEquals(1, shadow.fullVerifiedCount());
    assertEquals(1, shadow.provenOkCount());
  }

  @Test
  void wrongCommitteeIsFullInvalid() throws Exception {
    LeiosProducerService svc = service();
    declineProven(svc);
    LeiosCertShadow shadow = attach(svc, permutedCommittee());
    byte[] rbHash = rb(3);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));

    svc.certifyFor(1015, rbHash, 1000);
    shadow.drain();

    assertEquals(1, shadow.fullInvalidCount());
    assertEquals(0, shadow.fullVerifiedCount());
  }

  @Test
  void belowTauIsCountedAndNotVerified() throws Exception {
    LeiosProducerService svc = service();
    LeiosCertShadow shadow = attach(svc, sameCommittee());
    byte[] rbHash = rb(4);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p0, 1))); // 100 of 400

    assertFalse(svc.certifyFor(1015, rbHash, 1000).isPresent());
    shadow.drain();

    assertEquals(1, shadow.belowTauCount());
    assertEquals(0, shadow.fullVerifiedCount());
    assertEquals(0, shadow.fullInvalidCount());
  }

  @Test
  void noCommitteeIsCounted() throws Exception {
    LeiosProducerService svc = service();
    LeiosCertShadow shadow = attach(svc, (cert, hash) -> CertVerdict.UNVERIFIABLE);
    byte[] rbHash = rb(5);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));

    svc.certifyFor(1015, rbHash, 1000);
    shadow.drain();

    assertEquals(1, shadow.noCommitteeCount());
    assertEquals(1, shadow.evaluatedCount());
  }

  @Test
  void aReforgeOfTheSameSlotIsNotRecounted() throws Exception {
    LeiosProducerService svc = service();
    LeiosCertShadow shadow = attach(svc, sameCommittee());
    byte[] rbHash = rb(6);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));

    svc.certifyFor(1015, rbHash, 1000);
    svc.certifyFor(1015, rbHash, 1000);
    shadow.drain();

    assertEquals(1, shadow.evaluatedCount());
  }

  @Test
  void networkCertWithTheSameSeatsAgrees() throws Exception {
    LeiosProducerService svc = service();
    LeiosCertShadow shadow = attach(svc, sameCommittee());
    byte[] rbHash = rb(7);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));
    svc.certifyFor(1015, rbHash, 1000);
    shadow.drain();

    shadow.onNetworkCert(rbHash, List.of(0)); // ours: {0}
    shadow.onNetworkCert(rbHash, List.of(1)); // already compared: ignored
    shadow.onNetworkCert(rb(99), List.of(1)); // never evaluated: ignored

    assertEquals(1, shadow.networkAgreeCount());
    assertEquals(0, shadow.networkDisagreeCount());
  }

  @Test
  void networkCertNamingOtherSeatsDisagrees() throws Exception {
    LeiosProducerService svc = service();
    LeiosCertShadow shadow = attach(svc, sameCommittee());
    byte[] rbHash = rb(8);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));
    svc.certifyFor(1015, rbHash, 1000);
    shadow.drain();

    shadow.onNetworkCert(rbHash, List.of(1)); // ours {0}, theirs {1}: each holds a seat the other lacks

    assertEquals(0, shadow.networkAgreeCount());
    assertEquals(1, shadow.networkDisagreeCount());
  }

  @Test
  void theForgeResultIsUnchangedByTheShadow() throws Exception {
    byte[] rbHash = rb(9);
    Optional<byte[]> off;
    Optional<byte[]> on;
    Optional<byte[]> offDeclined;
    Optional<byte[]> onDeclined;
    {
      LeiosProducerService svc = service();
      announceWithClosure(svc, rbHash, 1000);
      svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));
      off = svc.certifyFor(1015, rbHash, 1000);
    }
    {
      LeiosProducerService svc = service();
      LeiosCertShadow shadow = attach(svc, sameCommittee());
      announceWithClosure(svc, rbHash, 1000);
      svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));
      on = svc.certifyFor(1015, rbHash, 1000);
      shadow.drain();
      assertEquals(1, shadow.evaluatedCount());
    }
    {
      LeiosProducerService svc = service();
      declineProven(svc);
      announceWithClosure(svc, rbHash, 1000);
      svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));
      offDeclined = svc.certifyFor(1015, rbHash, 1000);
    }
    {
      LeiosProducerService svc = service();
      declineProven(svc);
      LeiosCertShadow shadow = attach(svc, sameCommittee());
      announceWithClosure(svc, rbHash, 1000);
      svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));
      onDeclined = svc.certifyFor(1015, rbHash, 1000);
      shadow.drain();
    }
    assertTrue(off.isPresent());
    assertArrayEquals(off.get(), on.get(), "embedded certificate bytes identical");
    assertTrue(offDeclined.isEmpty() && onDeclined.isEmpty(), "declines identically");
  }

  @Test
  void aSlowVerifierDoesNotDelayTheForgeThread() throws Exception {
    LeiosProducerService svc = service();
    LeiosCertShadow shadow =
        attach(
            svc,
            (cert, hash) -> {
              try {
                Thread.sleep(500);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return CertVerdict.VALID;
            });
    byte[] rbHash = rb(10);
    announceWithClosure(svc, rbHash, 1000);
    svc.onDemoVotes(List.of(vote(rbHash, p1, 0)));

    long t0 = System.nanoTime();
    svc.certifyFor(1015, rbHash, 1000);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertTrue(ms < 400, "certifyFor returned in " + ms + " ms despite a 500 ms verifier");
    shadow.drain();
    assertEquals(1, shadow.fullVerifiedCount());
  }
}
