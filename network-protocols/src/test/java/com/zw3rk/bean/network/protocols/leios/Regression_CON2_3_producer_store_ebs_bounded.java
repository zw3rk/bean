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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (CON2-3, Round 2 audit) — {@link LeiosProducerStore#ebs} was an unbounded {@code
 * ConcurrentHashMap} into which {@code publishEb} inserted every forged Endorser Block together
 * with cloned transaction bodies, with no eviction. A long-running CIP-wire producer retained every
 * EB and all of its embedded transaction bytes in heap forever. The fix bounds the map with FIFO
 * (publication-order) eviction.
 *
 * <p>The cap (8,192 entries) is asserted literally here so this test compiles and fails against the
 * unfixed code too (which has no bound constant at all); it mirrors {@code
 * LeiosProducerStore.MAX_RETAINED_EBS}.
 */
final class Regression_CON2_3_producer_store_ebs_bounded {

  /** Mirrors {@code LeiosProducerStore.MAX_RETAINED_EBS} (see class javadoc). */
  private static final int BOUND = 8_192;

  private static byte[] tx(int seed, int len) {
    // The seed is embedded big-endian in the first four bytes so all 8,208 bodies are pairwise
    // distinct (a (seed*7+i) fill collides mod 256 and would publish the same EB twice, which the
    // store correctly dedups instead of evicting).
    byte[] b = new byte[len];
    b[0] = (byte) (seed >>> 24);
    b[1] = (byte) (seed >>> 16);
    b[2] = (byte) (seed >>> 8);
    b[3] = (byte) seed;
    for (int i = 4; i < len; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  private static EndorserBlock ebFor(List<byte[]> txs) {
    List<EndorserBlock.TxRef> refs = new ArrayList<>();
    for (byte[] t : txs) {
      refs.add(new EndorserBlock.TxRef(Blake2b.hash256(t), t.length));
    }
    return new EndorserBlock(refs);
  }

  @Test
  void ebsEvictsOldestBeyondTheCap() {
    LeiosProducerStore store = new LeiosProducerStore();
    int total = BOUND + 16;
    List<byte[]> ids = new ArrayList<>(total);
    List<EndorserBlock> ebs = new ArrayList<>(total);
    for (int i = 0; i < total; i++) {
      byte[] body = tx(1_000_000 + i, 8);
      EndorserBlock eb = ebFor(List.of(body));
      store.publishEb(i, eb, List.of(body));
      ids.add(eb.id());
      ebs.add(eb);
    }

    // ADVERSARIAL: the earliest forged EBs must have been evicted (unfixed: all retained).
    assertTrue(
        store.block(ids.get(0)).isEmpty(), "the oldest EB is evicted once the cap is exceeded");
    assertTrue(
        store.txs(ids.get(0), List.of(0)).isEmpty(),
        "an evicted EB serves no transaction bodies either");

    // POSITIVE CONTROL: the newest EB is still served byte-identically …
    int last = total - 1;
    assertTrue(store.block(ids.get(last)).isPresent(), "the newest EB is still served");
    assertArrayEquals(
        ebs.get(last).encode(),
        store.block(ids.get(last)).orElseThrow().eb().encode(),
        "the retained EB body is byte-identical");
    // … the retained window holds exactly the cap …
    long present = ids.stream().filter(id -> store.block(id).isPresent()).count();
    assertEquals(BOUND, present, "exactly the cap-many newest EBs are retained");
    // … and their offers were still announced in order (bounded: only the retained window).
    List<LeiosBlockNotify> polled = store.poll(total);
    assertEquals(BOUND, polled.size(), "the retained window's offers were still announced");
    assertArrayEquals(
        ids.get(total - BOUND),
        ((LeiosBlockNotify.BlockOffer) polled.get(0)).ebHash(),
        "the oldest retained offer is in order");
  }
}
