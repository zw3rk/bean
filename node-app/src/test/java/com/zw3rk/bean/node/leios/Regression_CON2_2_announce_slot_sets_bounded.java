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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Regression (CON2-2, Round 2 audit) — {@link LeiosProducerService#demoClosureCountedSlots} and
 * {@link LeiosProducerService#selfForgedAnnounceSlots} were {@code ConcurrentHashMap.newKeySet()}
 * instances with no eviction: every distinct announce slot ever seen stayed in heap for the life of
 * the process. The fix funnels both through a bounded record path that evicts the oldest (smallest)
 * slots first once the cap is exceeded.
 *
 * <p>The cap (8,192 slots) is asserted literally here so this test compiles and fails against the
 * unfixed code too (which has no bound constant at all); it mirrors {@code
 * LeiosProducerService.MAX_TRACKED_ANNOUNCE_SLOTS}.
 */
final class Regression_CON2_2_announce_slot_sets_bounded {

  /** Mirrors {@code LeiosProducerService.MAX_TRACKED_ANNOUNCE_SLOTS} (see class javadoc). */
  private static final int BOUND = 8_192;

  /** Distinct announce slots deposited — comfortably over the bound. */
  private static final int SLOTS = BOUND + 808;

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] hash32(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  private static LeiosProducerService service() {
    byte[] p0 = pool(0);
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(pool(40), 300));
    return LeiosProducerService.build(
            LeiosTestStake.DEVNET_EPOCHS.applyAsLong(1_240_486L),
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(dist),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            emptyMempool(),
            new LeiosProducerStore())
        .orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private static Set<Long> slotSet(LeiosProducerService svc, String field) throws Exception {
    Field f = LeiosProducerService.class.getDeclaredField(field);
    f.setAccessible(true);
    return (Set<Long>) f.get(svc);
  }

  private static long ebsReceived(LeiosProducerService svc) throws Exception {
    Field f = LeiosProducerService.class.getDeclaredField("ebsReceived");
    f.setAccessible(true);
    return ((AtomicLong) f.get(svc)).get();
  }

  @Test
  void demoClosureCountedSlotsStaysBounded() throws Exception {
    // ADVERSARIAL: 9,000 distinct announce-slot closures through the production demo-wire
    // deposit path must not all be retained.
    LeiosProducerService svc = service();
    LeiosRelayStore demo = svc.enableDemoWire();
    long base = 500_000L;
    for (long s = base; s < base + SLOTS; s++) {
      demo.putTxs(new DemoPoint(s, hash32((int) s)), List.of(new byte[16]));
    }
    Set<Long> counted = slotSet(svc, "demoClosureCountedSlots");
    assertTrue(
        counted.size() <= BOUND,
        "demoClosureCountedSlots must stay bounded, retained " + counted.size());

    // POSITIVE CONTROL: every distinct slot still counted exactly once into the gauge …
    assertEquals(SLOTS, ebsReceived(svc), "each distinct announce slot counts once");
    // … and re-depositing a retained (recent) slot does not double-count (dedup intact).
    long recent = base + SLOTS - 1;
    int before = counted.size();
    long gaugeBefore = ebsReceived(svc);
    demo.putTxs(new DemoPoint(recent, hash32((int) recent)), List.of(new byte[16]));
    assertEquals(before, counted.size(), "re-deposit of a retained slot adds nothing");
    assertEquals(gaugeBefore, ebsReceived(svc), "re-deposit of a counted slot is not re-counted");
  }

  @Test
  void selfForgedAnnounceSlotsStaysBounded() throws Exception {
    // ADVERSARIAL: 9,000 self-forged announce slots through the production forge-mirror path
    // must not all be retained.
    LeiosProducerService svc = service();
    svc.enableDemoWire();
    Method mirror =
        LeiosProducerService.class.getDeclaredMethod(
            "mirrorForgedEbToDemo", EndorserBlock.class, long.class);
    mirror.setAccessible(true);
    long base = 700_000L;
    for (long s = base; s < base + SLOTS; s++) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash32((int) s), 16)));
      mirror.invoke(svc, eb, s);
    }
    Set<Long> self = slotSet(svc, "selfForgedAnnounceSlots");
    assertTrue(
        self.size() <= BOUND, "selfForgedAnnounceSlots must stay bounded, retained " + self.size());

    // POSITIVE CONTROL: the self-forge exclusion still holds — a demo closure arriving for a
    // retained self-forged slot is not counted as "received".
    LeiosRelayStore demo = svc.enableDemoWire();
    long recent = base + SLOTS - 1;
    assertTrue(self.contains(recent), "the most recent self-forged slot is retained");
    long gaugeBefore = ebsReceived(svc);
    demo.putTxs(new DemoPoint(recent, hash32((int) recent)), List.of(new byte[16]));
    assertEquals(
        gaugeBefore, ebsReceived(svc), "a self-forged slot's mirror is not counted as received");
  }
}
