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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The egress instrumentation: what it counts, where, and that it reports marginal rates. */
final class EgressMeterTest {

  /** A bearer that drops every write. */
  private static final class SinkBearer implements MuxBearer {
    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {}
  }

  @Test
  void lanesFollowUpstreamsLaneRule() {
    // cardano-diffusion Configuration.hs:59-60: tx-submission initiator -> Slice, else
    // initiator -> Direct, responder -> Scheduled; the handshake never meets the scheduler.
    assertEquals(EgressLane.SLICE, EgressLane.of(4, false));
    assertEquals(EgressLane.SCHEDULED, EgressLane.of(4, true));
    assertEquals(EgressLane.DIRECT, EgressLane.of(2, false));
    assertEquals(EgressLane.SCHEDULED, EgressLane.of(2, true));
    assertEquals(EgressLane.SCHEDULED, EgressLane.of(19, true));
    assertEquals(EgressLane.SCHEDULED, EgressLane.of(18, true));
    assertEquals(EgressLane.UNSCHEDULED, EgressLane.of(0, true));
    assertEquals(EgressLane.UNSCHEDULED, EgressLane.of(0, false));
  }

  @Test
  void tierOrderAndNamesMirrorUpstream() {
    // Types.hs:343 data Tier = LocalRootTier | PartnerTier | PoolTier | StrangerTier | RestTier
    assertEquals(0, EgressTier.LOCAL_ROOT.number());
    assertEquals(1, EgressTier.PARTNER.number());
    assertEquals(2, EgressTier.POOL.number());
    assertEquals(3, EgressTier.STRANGER.number());
    assertEquals(4, EgressTier.REST.number());
    assertEquals("localRoot", EgressTier.labelOf(0));
    assertEquals("rest", EgressTier.labelOf(4));
    assertEquals("unranked", EgressTier.labelOf(EgressTier.UNRANKED_NUMBER));
    assertNull(EgressTier.ofNumber(EgressTier.UNRANKED_NUMBER));
  }

  @Test
  void recordsBytesByTierLaneAndProtocolAndReportsTheIntervalOnly() {
    EgressMeter m = new EgressMeter();
    m.record(EgressTier.LOCAL_ROOT.number(), EgressLane.SCHEDULED, 3, 1000, 0, 0, true);
    EgressMeter.Snapshot a = m.snapshot(0);
    m.record(EgressTier.LOCAL_ROOT.number(), EgressLane.SCHEDULED, 3, 500, 2_000_000, 0, true);
    m.record(EgressTier.LOCAL_ROOT.number(), EgressLane.SCHEDULED, 3, 0, 0, 40_000_000, false);
    m.record(EgressTier.UNRANKED_NUMBER, EgressLane.DIRECT, 2, 100, 0, 0, false);
    EgressMeter.Snapshot b = m.snapshot(TimeUnit.SECONDS.toNanos(10));
    assertEquals(1600, b.totalBytes());
    assertEquals(1500, b.tierBytes(EgressTier.LOCAL_ROOT.number()));
    assertEquals(100, b.tierBytes(EgressTier.UNRANKED_NUMBER));
    assertEquals(1500, b.protocolBytes(3));
    assertEquals(100, b.laneBytes(EgressLane.DIRECT));
    // 600 B in 10 s against a 100 B/s reference = 60 %: the interval, not the cumulative 1600.
    String line = EgressMeter.describe(a, b, 100);
    assertTrue(line.contains("bytes=600"), line);
    assertTrue(line.contains("util=60.0%"), line);
    // whole messages and SDU chunks are reported apart: their waits are not comparable
    assertTrue(line.contains("localRoot={b=500 msg{n=1 gate=2.00ms budget=0.00ms"), line);
    assertTrue(line.contains("over[1ms:1,10ms:0"), line);
    assertTrue(line.contains("sdu{n=1 gate=0.00ms budget=40.00ms over[1ms:1,10ms:1,100ms:0"), line);
    assertTrue(line.contains("unranked={b=100"), line);
    assertTrue(line.contains("bf:500"), line);
  }

  @Test
  void muxWritesAreMeteredWithHeadersAndTheConnectionsTier() {
    EgressMeter meter = new EgressMeter();
    Mux mux = new Mux(new SinkBearer());
    mux.egressMeter(meter).egressTier(EgressTier.LOCAL_ROOT::number);
    // a BlockFetch reply (responder, atomic path) of two SDUs, and a tx-submission request
    // (initiator, yielding path) of one
    mux.writeSdu(3, true, new byte[Mux.MAX_SDU_PAYLOAD + 10], 0, Mux.MAX_SDU_PAYLOAD + 10);
    mux.writeSdu(4, false, new byte[20], 0, 20);
    EgressMeter.Snapshot s = meter.snapshot(1);
    assertEquals(Mux.MAX_SDU_PAYLOAD + 10 + 2 * SduHeader.SIZE, s.protocolBytes(3));
    assertEquals(Mux.MAX_SDU_PAYLOAD + 10 + 2 * SduHeader.SIZE, s.laneBytes(EgressLane.SCHEDULED));
    assertEquals(20 + SduHeader.SIZE, s.laneBytes(EgressLane.SLICE));
    assertEquals(s.totalBytes(), s.tierBytes(EgressTier.LOCAL_ROOT.number()));
    mux.close();
  }

  @Test
  void anUnmeteredMuxCountsNothing() {
    EgressMeter meter = new EgressMeter();
    Mux mux = new Mux(new SinkBearer());
    mux.writeSdu(3, true, new byte[10], 0, 10);
    assertEquals(0, meter.snapshot(1).totalBytes());
    mux.close();
  }

  @Test
  void partnerNeedsTenureHotUpstreamAndHotRemote() {
    Mux mux = new Mux(new SinkBearer());
    long tenure = EgressPolicy.DEFAULT_TENURE_NANOS;
    long now = System.nanoTime();
    assertFalse(mux.partnerAt(now, tenure), "never hot");
    // hot upstream for the tenure and the peer following us: a partner
    mux.hotHistoryForTest(now - tenure - 1, now - 1, now - 1);
    assertTrue(mux.partnerAt(now, tenure));
    // one second short of the tenure: not yet
    mux.hotHistoryForTest(now - tenure + TimeUnit.SECONDS.toNanos(1), now - 1, now - 1);
    assertFalse(mux.partnerAt(now, tenure));
    // the peer stopped following us (not hot the other way): not a partner
    mux.hotHistoryForTest(now - tenure - 1, now - 1, now - Mux.HOT_GAP_NANOS - 1);
    assertFalse(mux.partnerAt(now, tenure));
    // our client stopped (gap): not hot upstream any more
    mux.hotHistoryForTest(now - tenure - 1, now - Mux.HOT_GAP_NANOS - 1, now - 1);
    assertFalse(mux.partnerAt(now, tenure));
    mux.close();
  }

  @Test
  void ourChainSyncSendsStartTheHotClock() {
    Mux mux = new Mux(new SinkBearer());
    long before = System.nanoTime();
    mux.writeSdu(MiniProtocolId.CHAIN_SYNC.number(), false, new byte[4], 0, 4);
    // hot upstream since now, but never followed by the peer: not a partner at any tenure
    assertFalse(mux.partnerAt(System.nanoTime(), 0));
    mux.hotHistoryForTest(before, System.nanoTime(), System.nanoTime());
    assertTrue(mux.partnerAt(System.nanoTime(), 0));
    mux.close();
  }

  @Test
  void policyClassifiesLocalRootsByIpOrDialledName() throws Exception {
    InetAddress relay = InetAddress.getByName("192.0.2.7");
    InetAddress other = InetAddress.getByName("198.51.100.9");
    EgressPolicy p =
        new EgressPolicy(
            new EgressMeter(),
            Set.of(relay),
            Set.of("Upstream.Example"),
            EgressPolicy.DEFAULT_TENURE_NANOS,
            System::nanoTime);
    assertTrue(p.isLocalRoot(relay, null), "inbound from a local root's IP, any port");
    assertTrue(p.isLocalRoot(other, "upstream.example"), "dialled by a configured name");
    assertFalse(p.isLocalRoot(other, null));
    assertFalse(p.isLocalRoot(other, "elsewhere.example"));
    EgressPolicy prev = EgressPolicy.install(p);
    try {
      Mux in = new Mux(new SinkBearer()).attachEgress(relay, null);
      Mux out = new Mux(new SinkBearer()).attachEgress(other, null);
      in.writeSdu(3, true, new byte[10], 0, 10);
      out.writeSdu(3, true, new byte[10], 0, 10);
      EgressMeter.Snapshot s = p.meter().snapshot(1);
      assertEquals(10 + SduHeader.SIZE, s.tierBytes(EgressTier.LOCAL_ROOT.number()));
      assertEquals(10 + SduHeader.SIZE, s.tierBytes(EgressTier.UNRANKED_NUMBER));
      in.close();
      out.close();
    } finally {
      EgressPolicy.install(prev);
    }
  }
}
