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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W42-4b-R1. D2 counts a cross-epoch certificate unless {@code
 * cardano.bean.leiosCertCrossEpoch.blockEnforce=true}. Epoch length 5, as in {@code
 * prop_crossingEpochMakesAnnouncementUncertifiable}. Gap 1, so slot 4 to slot 5 is old enough and
 * the only new fact is the epoch.
 */
final class W42CrossEpochCertMonitoredTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 1, 1);
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(5);

  @AfterEach
  void restore() {
    System.clearProperty(MonitoredRule.LEIOS_CERT_CROSS_EPOCH.property());
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @Test
  void peerCountsACrossEpochCertificateAndStillAcceptsIt() {
    armW42();
    CountingCrypto crypto = new CountingCrypto();
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(crypto, seen);
    assertTrue(v.verify(dijkstra(4, false, 7L)));
    assertTrue(v.verify(dijkstra(5, true, null)), "count mode keeps the W41 acceptance");
    assertEquals(1, v.leiosCertCrossEpochCount());
    assertEquals(0, seen.size());
    assertEquals(2, crypto.calls);
  }

  @Test
  void peerRefusesACrossEpochCertificateWhenThePropertyIsTrue() {
    armW42();
    System.setProperty(MonitoredRule.LEIOS_CERT_CROSS_EPOCH.property(), "true");
    CountingCrypto crypto = new CountingCrypto();
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(crypto, seen);
    assertTrue(v.verify(dijkstra(4, false, 7L)));
    assertFalse(v.verify(dijkstra(5, true, null)));
    assertEquals(0, v.leiosCertCrossEpochCount());
    assertEquals(1, crypto.calls, "refused before the KES/VRF chain");
    assertEquals(1, seen.size());
    assertTrue(seen.get(0).detail().contains("LeiosCertWithoutAnnouncement"), seen.get(0).detail());
    assertTrue(seen.get(0).detail().contains("epoch 0"), seen.get(0).detail());
    assertTrue(seen.get(0).detail().contains("epoch 1"), seen.get(0).detail());
  }

  @Test
  void peerDoesNotCountWhenW42IsUnarmed() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator v = peer(crypto, new ArrayList<>());
    assertTrue(v.verify(dijkstra(4, false, 7L)));
    assertTrue(v.verify(dijkstra(5, true, null)));
    assertEquals(0, v.leiosCertCrossEpochCount());
    assertEquals(2, crypto.calls);
  }

  @Test
  void peerDoesNotCountASameEpochCertificate() {
    armW42();
    PeerHeaderValidator v = peer(new CountingCrypto(), new ArrayList<>());
    assertTrue(v.verify(dijkstra(3, false, 7L)));
    assertTrue(v.verify(dijkstra(4, true, null)));
    assertEquals(0, v.leiosCertCrossEpochCount());
  }

  @Test
  void monitorCountsACrossEpochCertificateAndStillAcceptsIt() {
    armW42();
    CountingCheck check = new CountingCheck();
    HeaderMonitor m = monitor(check);
    BlockHeader announcing = dijkstra(4, false, 7L);
    assertTrue(m.check(announcing));
    assertTrue(m.check(dijkstra(5, true, null)));
    assertEquals(1, m.leiosCertCrossEpochCount());
    assertEquals(0, m.leiosHeaderViolationCount());
    assertEquals(2, check.calls);
    assertTrue(
        m.validateCandidate(point(announcing), List.of(dijkstra(5, true, null))).isPresent(),
        "count mode does not refuse the branch");
  }

  @Test
  void monitorRefusesACrossEpochCertificateWhenThePropertyIsTrue() {
    armW42();
    System.setProperty(MonitoredRule.LEIOS_CERT_CROSS_EPOCH.property(), "true");
    HeaderMonitor m = monitor(new CountingCheck());
    BlockHeader announcing = dijkstra(4, false, 7L);
    BlockHeader crossing = dijkstra(5, true, null);
    assertTrue(m.check(announcing));
    assertFalse(m.check(crossing), "monitor mode reports the refusal");
    assertEquals(0, m.leiosCertCrossEpochCount());
    assertEquals(1, m.leiosHeaderViolationCount());
    assertTrue(m.headerDiverged(crossing.headerHash()));
    assertTrue(m.validateCandidate(point(announcing), List.of(crossing)).isEmpty());

    HeaderMonitor enforcing = monitor(new CountingCheck());
    enforcing.setEnforce(true);
    assertTrue(enforcing.check(dijkstra(4, false, 7L)));
    assertThrows(
        HeaderValidationException.class,
        () -> enforcing.check(dijkstra(5, true, null)),
        "enforce refuses before the header is folded");
    assertEquals(0, enforcing.leiosCertCrossEpochCount());
  }

  @Test
  void monitorDoesNotCountWhenW42IsUnarmed() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    HeaderMonitor m = monitor(new CountingCheck());
    assertTrue(m.check(dijkstra(4, false, 7L)));
    assertTrue(m.check(dijkstra(5, true, null)));
    assertEquals(0, m.leiosCertCrossEpochCount());
    assertEquals(0, m.leiosHeaderViolationCount());
  }

  private static void armW42() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
  }

  private static final class CountingCrypto implements PeerHeaderValidator.HeaderCrypto {
    int calls;

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      calls++;
      return true;
    }
  }

  private static final class CountingCheck implements HeaderMonitor.HeaderCheck {
    int calls;

    @Override
    public boolean verify(
        byte[] raw,
        byte[] epochNonce,
        Ratio sigma,
        Ratio activeSlotCoeff,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      calls++;
      return true;
    }
  }

  private static PeerHeaderValidator peer(CountingCrypto crypto, List<ProtocolViolation> seen) {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            seed(), 0L, new HashMap<>(), -1L, Map.of(), EPOCHS, 2L, crypto, 100);
    v.setViolationLog(ProtocolViolationLog.counting(seen::add));
    v.setLeiosParams(epoch -> PARAMS);
    return v;
  }

  private static HeaderMonitor monitor(CountingCheck check) {
    HeaderMonitor m =
        new HeaderMonitor(
            seed(),
            0,
            EPOCHS,
            new PoolDistribution(List.of(), 0),
            Map.of(),
            Ratio.of(1, 20),
            800,
            129_600,
            62,
            check);
    m.setLeiosParams(epoch -> PARAMS);
    return m;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static LedgerPoint point(BlockHeader header) {
    return new LedgerPoint(header.slot(), header.headerHash());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static void praosFields(CborWriter w, long slot) {
    w.writeUInt(slot);
    w.writeUInt(slot);
    w.writeNull();
    w.writeBytes(filled(32, 0x11));
    w.writeBytes(filled(32, 0x22));
    w.writeArrayHeader(2).writeBytes(filled(64, 0x33)).writeBytes(filled(80, 0x44));
    w.writeUInt(4);
    w.writeBytes(filled(32, 0x55));
    w.writeArrayHeader(4).writeBytes(filled(32, 0x66)).writeUInt(0).writeUInt(0);
    w.writeBytes(filled(64, 0x77));
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0);
  }

  /** A 12-field Dijkstra header. {@code announcedSize == null} writes a nil announcement. */
  private static BlockHeader dijkstra(long slot, boolean certified, Long announcedSize) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(12);
    praosFields(w, slot);
    w.writeBool(certified);
    if (announcedSize == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeBytes(filled(32, 0x99)).writeUInt(announcedSize);
    }
    w.writeBytes(filled(448, 0x88));
    return BlockHeader.decodeDijkstra(w.toByteArray());
  }
}
