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
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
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
 * W42-DEV-2. A missing Leios schedule is this node's configuration. Under the W41 header rules the
 * follow refuses to dial, and a header that still reaches a validator is refused without a {@code
 * HEADER_CRYPTO} record. {@code LeiosEbTooBig} stays a peer violation. {@code UP_TO_W36} does not
 * judge these checks, so the live W36 producer is unchanged.
 */
final class W42Dev2MissingLeiosScheduleTest {

  /** 1 s slots. {@code sizeEb} is 1000, so an announcement of 1001 is {@code LeiosEbTooBig}. */
  private static final LeiosParams PARAMS =
      LeiosParams.fromDijkstraGenesis(1500, 4000, 2600, 400, 3, 4, 1000, 12_500_000, 90_112, 1000);

  private static final EpochSchedule EPOCHS = new EpochSchedule(1000, 0, 0, 1000);

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @Test
  void w41FollowRefusesToDialWithoutAScheduleAndW36DoesNot() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    MultiPeerFollowBoot.requireLeiosScheduleWhenW41HeadersAreJudged(null);

    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    MultiPeerFollowBoot.requireLeiosScheduleWhenW41HeadersAreJudged(epoch -> PARAMS);
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> MultiPeerFollowBoot.requireLeiosScheduleWhenW41HeadersAreJudged(null));
    assertTrue(refused.getMessage().contains("Refusing to dial"), refused.getMessage());
    assertTrue(refused.getMessage().contains("not a peer's header"), refused.getMessage());
  }

  @Test
  void missingScheduleIsRefusedAndNotRecordedAsHeaderCrypto() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(seen);
    BlockHeader header = dijkstra(100, false, null);
    assertFalse(v.verify(header));
    assertFalse(v.verify(header), "a second header stays refused");
    assertEquals(0, seen.size(), seen.toString());
  }

  @Test
  void anOversizedAnnouncementIsStillHeaderCrypto() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(seen);
    v.setLeiosParams(epoch -> PARAMS);
    assertFalse(v.verify(dijkstra(100, false, 1001L)));
    assertEquals(1, seen.size(), seen.toString());
    assertEquals(ProtocolViolationType.HEADER_CRYPTO, seen.get(0).type());
    assertTrue(seen.get(0).detail().contains("LeiosEbTooBig"), seen.get(0).detail());
  }

  @Test
  void w36DoesNotJudgeAMissingSchedule() {
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(seen);
    assertTrue(v.verify(dijkstra(100, false, 1001L)));
    assertEquals(0, seen.size(), seen.toString());
  }

  @Test
  void monitorDoesNotCountAMissingScheduleAsADivergence() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    HeaderMonitor monitor = monitor();
    BlockHeader header = dijkstra(200, false, null);
    assertFalse(monitor.check(header));
    assertEquals(0, monitor.leiosHeaderViolationCount());
    assertFalse(monitor.headerDiverged(header.headerHash()));

    HeaderMonitor enforcing = monitor();
    enforcing.setEnforce(true);
    HeaderValidationException halted =
        assertThrows(HeaderValidationException.class, () -> enforcing.check(header));
    assertTrue(halted.getMessage().contains("bean's schedule is missing"), halted.getMessage());
    assertEquals(0, enforcing.leiosHeaderViolationCount());

    HeaderMonitor wired = monitor();
    wired.setLeiosParams(epoch -> PARAMS);
    BlockHeader oversized = dijkstra(300, false, 1001L);
    assertFalse(wired.check(oversized));
    assertEquals(1, wired.leiosHeaderViolationCount());
    assertTrue(wired.headerDiverged(oversized.headerHash()));
  }

  private static final class CountingCrypto implements PeerHeaderValidator.HeaderCrypto {
    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      return true;
    }
  }

  private static PeerHeaderValidator peer(List<ProtocolViolation> seen) {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            seed(), 0L, new HashMap<>(), -1L, Map.of(), EPOCHS, 2L, new CountingCrypto(), 100);
    v.setViolationLog(ProtocolViolationLog.counting(seen::add));
    return v;
  }

  private static final class CountingCheck implements HeaderMonitor.HeaderCheck {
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
      return true;
    }
  }

  private static HeaderMonitor monitor() {
    return new HeaderMonitor(
        seed(), 0, EPOCHS, new PoolDistribution(List.of(), 0), Map.of(), Ratio.of(1, 20), 800,
        129_600, 62, new CountingCheck());
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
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
