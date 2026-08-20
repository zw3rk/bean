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
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link LeiosProducerService} committee lifecycle (#116): the committee is <b>not</b> frozen at
 * the stake distribution it was built from. As the live tracker advances across epochs — on a
 * from-genesis node it boots at epoch 0 with only the bootstrap pool — {@link
 * LeiosProducerService#refreshCommittee} re-selects the committee + this bean's committee pools
 * from the new distribution, so the committee reflects the live tip stake instead of "size 1, 0
 * local pool(s)" forever. Also covers the pure {@code EndorserBlock → DemoLeiosFetch.Block}
 * conversion the demo-wire mirror uses.
 */
final class LeiosProducerServiceTest {

  // σ_c = 1/1 ⇒ the committee covers every pool with stake; τ = 3/4 quorum (devnet params).
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** A distinct 28-byte pool id seeded by {@code n}. */
  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /**
   * The boot-epoch-0 freeze fix: a producer built from a 1-pool (bootstrap) distribution starts
   * with a size-1 committee and no local committee pool; once the tracker reaches the tip
   * distribution and {@code refreshCommittee} runs, the committee grows to the real set and this
   * bean's pools join it.
   */
  @Test
  void committeeRefreshesAsTheStakeDistributionAdvances() {
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    byte[] p2 = pool(80);

    // Boot: only the bootstrap pool p0 has stake (the from-genesis epoch-0 case). p1/p2 are this
    // bean's other pools, not yet on the committee.
    List<PoolStake> boot = List.of(new PoolStake(p0, 100));
    List<byte[]> localPoolIds = List.of(p0, p1, p2);

    Optional<LeiosProducerService> built =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(boot),
                  LeiosTestStake.operators(localPoolIds),
                  localPoolIds,
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore());
    assertTrue(built.isPresent(), "a 1-pool bootstrap distribution still builds a producer");
    LeiosProducerService svc = built.get();

    assertEquals(1, svc.committeeSize(), "boot committee = the bootstrap pool only");
    assertEquals(1, svc.localCommitteeCount(), "only p0 sits on the boot committee");
    assertTrue(svc.committeeContains(p0));
    assertFalse(svc.committeeContains(p1), "p1 is not yet on the committee");

    // The tracker catches up to the tip: all three pools now carry stake.
    List<PoolStake> tip =
        List.of(new PoolStake(p0, 100), new PoolStake(p1, 200), new PoolStake(p2, 300));
    assertTrue(svc.refreshCommittee(0, LeiosTestStake.keyed(tip)), "the committee changed, so the refresh swapped it in");

    assertEquals(3, svc.committeeSize(), "committee now reflects the live tip stake");
    assertEquals(3, svc.localCommitteeCount(), "all three local pools are now committee members");
    assertTrue(svc.committeeContains(p1), "p1 joined the committee after the refresh");
    assertTrue(svc.committeeContains(p2));
  }

  /**
   * A refresh that yields the identical committee is a no-op (no churn from a per-epoch re-poll).
   */
  @Test
  void refreshWithTheSameDistributionIsANoOp() {
    byte[] p0 = pool(0);
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(pool(40), 200));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
            .orElseThrow();
    assertEquals(2, svc.committeeSize());

    assertFalse(svc.refreshCommittee(0, LeiosTestStake.keyed(dist)), "re-observing the same stake must not churn");
    assertEquals(2, svc.committeeSize(), "committee unchanged");
  }

  /**
   * A refresh with an empty distribution keeps the current committee — never wipes it — but FAILS
   * CLOSED: it stops voting rather than carrying on under a seat table it cannot re-derive.
   *
   * <p>The "keeps it" half is unchanged. The "stops voting" half is new, and is the point: under
   * w32-only semantics an empty distribution is no longer "no stake yet", because {@code build}
   * refuses to construct a producer from one and {@code LeiosBlsStakeLoader.join} emits one entry
   * per pool. An empty list therefore means the join failed. Previously this returned a quiet {@code
   * false} that a caller could read as a benign "nothing changed" — and the epoch refresher did
   * exactly that, marking the epoch handled and resuming voting (BEAN-ADR-20260817-10).
   */
  @Test
  void refreshWithEmptyDistributionKeepsTheCommitteeButStopsVoting() {
    byte[] p0 = pool(0);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
            .orElseThrow();

    assertFalse(
        svc.refreshCommittee(0, LeiosTestStake.keyed(List.of())), "nothing was swapped in");
    assertEquals(1, svc.committeeSize(), "the committee is preserved, not wiped");
    assertTrue(svc.committeeContains(p0));
    assertTrue(
        svc.votingSuspended(),
        "but the seat table could not be re-derived, so voting must STOP rather than continue"
            + " silently under it");
  }

  /**
   * The demo-wire mirror's {@code EndorserBlock → DemoLeiosFetch.Block} conversion preserves the
   * ordered {@code tx_hash → tx_size} references; the demo block hashes over the prototype's
   * fixed-width eb-body bytes (distinct from the CIP {@link EndorserBlock#id()}).
   */
  @Test
  void convertsAnEndorserBlockToTheDemoWireBlock() {
    EndorserBlock eb =
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(pool(1), 3),
                new EndorserBlock.TxRef(pool(2), 70_000))); // a size needing the full 4-byte word32

    DemoLeiosFetch.Block demo = LeiosProducerService.toDemoBlock(eb);

    assertEquals(2, demo.references().size());
    assertArrayEquals(eb.references().get(0).txHash(), demo.references().get(0).txHash());
    assertEquals(eb.references().get(0).txSize(), demo.references().get(0).txSize());
    assertEquals(eb.references().get(1).txSize(), demo.references().get(1).txSize());
    // The demo eb-hash is over the reconstructed fixed-width body — equal to encoding the same
    // refs.
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>();
    for (EndorserBlock.TxRef r : eb.references()) {
      refs.add(new DemoLeiosFetch.TxRef(r.txHash(), r.txSize()));
    }
    assertArrayEquals(new DemoLeiosFetch.Block(refs).computeEbHash(), demo.computeEbHash());
  }
}
