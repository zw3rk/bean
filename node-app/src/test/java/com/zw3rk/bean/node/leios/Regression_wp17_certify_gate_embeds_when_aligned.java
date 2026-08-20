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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (WP17) — the last cert arm: {@link LeiosProducerService#certifyFor} (the {@code
 * ForgeLoop.LeiosCertifySource} the v2 forge consults) embeds bean's assembled quorum certificate
 * <b>iff</b> the four-gate triple aligns: the parent bean extends IS an announcing RB it observed,
 * {@code slot − parentSlot > minCertificationGap(10)}, the announced EB's closure is held, and a
 * ≥τ=3/4 cert is assembled for it. The existing {@code Regression_respin_one_shot_certify_forge}
 * proves the ForgeLoop wraps a returned cert into the block (empty txs + {@code
 * leios_certified=true} + cert body element 3); this pins the REAL producer-service GATE that
 * feeds it, and that the embedded cert VERIFIES against the committee — so once the (rare,
 * by-construction) alignment occurs live, the on-chain embed is byte-valid.
 *
 * <p>Committee: local p0 (stake 100) + remote p1 (stake 300); σ_c=1/1, τ=3/4. Ascending-by-stake
 * seating puts p0 at seat 0, p1 at seat 1. p1 alone is 300/400 = exactly 3/4 → quorum.
 */
final class Regression_wp17_certify_gate_embeds_when_aligned {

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

  private LeiosProducerService service() {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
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

  /** Register the announcer + hold its EB closure (the sink retention the vote/certify gate reads). */
  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  private DemoLeiosNotify.Vote p1Vote(byte[] rbHash) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
    // w32 seats by DESCENDING σ, so p1 (300) is seat 0 and p0 (100) is seat 1.
    return new DemoLeiosNotify.Vote(rbHash, 0, sig);
  }

  /** The committee + voter-indexed keys, from the same construction production uses. */
  private LeiosProducerService.CommitteeState state() {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    return LeiosProducerService.buildCommitteeState(
                0,
            LeiosTestStake.keyed(dist), LeiosTestStake.operators(List.of(p0)), List.of(p0))
        .orElseThrow();
  }

  private LeiosCommittee committee() {
    return state().committee();
  }

  private List<byte[]> keys(LeiosCommittee c) {
    return state().committeeKeys();
  }

  @Test
  void certifyForEmbedsAndTheCertVerifiesWhenAllFourGatesAlign() {
    LeiosProducerService svc = service();
    byte[] rbHash = rb(1);
    long announceSlot = 1000;
    announceWithClosure(svc, rbHash, announceSlot);

    // Before any vote: announcer ✓, closure ✓, gap ✓, but NO cert assembled ⇒ skip.
    assertFalse(
        svc.certifyFor(announceSlot + 15, rbHash, announceSlot).isPresent(),
        "no cert assembled yet ⇒ certify skips (no-cert-ready)");

    // Feed p1's vote → 300/400 = 3/4 ⇒ quorum ⇒ ctx.certificate published.
    svc.onDemoVotes(List.of(p1Vote(rbHash)));

    // Gate (b): gap must EXCEED 10 — a child <=10 slots after the announcer never certifies.
    assertFalse(
        svc.certifyFor(announceSlot + 10, rbHash, announceSlot).isPresent(),
        "gap = 10 (not > 10) ⇒ skip");
    assertTrue(
        svc.certifyFor(announceSlot + 11, rbHash, announceSlot).isPresent(), "gap = 11 > 10 ⇒ ok");

    // Gate (a): the parent must be an announcer bean observed.
    assertFalse(
        svc.certifyFor(announceSlot + 15, rb(99), announceSlot).isPresent(),
        "an unobserved parent ⇒ skip (parent-not-announcer)");

    // All four gates aligned ⇒ EMBED: the encoded [bitfield, aggregate] cert is returned.
    Optional<byte[]> embedded = svc.certifyFor(announceSlot + 15, rbHash, announceSlot);
    assertTrue(embedded.isPresent(), "aligned ⇒ certifyFor returns the cert to embed");

    // THE PROOF the embed is byte-valid: the returned cert verifies against the committee.
    LeiosCommittee c = committee();
    LeiosCert cert = LeiosCert.decode(embedded.get());
    assertTrue(
        LeiosVoteTally.verify(c, keys(c), rbHash, cert, 3, 4),
        "the embedded cert verifies against the committee (network-valid)");
  }

  @Test
  void certifyForSkipsWithoutTheEbClosure() {
    LeiosProducerService svc = service();
    byte[] rbHash = rb(2);
    long announceSlot = 2000;
    // Announce + assemble a cert, but do NOT deliver the EB closure (no sink.ebFetched).
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(91), 48)));
    svc.onRbAnnouncement(rbHash, announceSlot, eb.id());
    svc.onDemoVotes(List.of(p1Vote(rbHash)));
    assertFalse(
        svc.certifyFor(announceSlot + 15, rbHash, announceSlot).isPresent(),
        "cert assembled + gap ok, but closure not held ⇒ skip (no-closure)");
  }
}
