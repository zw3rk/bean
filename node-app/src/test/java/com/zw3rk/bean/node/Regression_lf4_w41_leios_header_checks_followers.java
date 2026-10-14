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
 * LF4 (w41 step 6): the rc-2026w41 Leios header checks in the two follow-path validators, {@link
 * PeerHeaderValidator} (multi-peer, per candidate) and {@link HeaderMonitor} (single-peer).
 * Upstream runs {@code leiosHeaderChecks} in {@code updateChainDepState} before the KES and VRF
 * checks (ouroboros-consensus {@code 5cc95f4c} {@code
 * ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs:608-615}),
 * against the state the predecessor left: its slot and its announcement, replaced by every applied
 * header and cleared by one without an announcement ({@code PolyPraos.hs:657-660, 722-762}); the
 * certification bound is {@code minCertificationSlot} ({@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:292-310}), the
 * size bound {@code maxEndorserBlockReferencesSize} ({@code PolyPraos.hs:684-703}). The pin
 * (cardano-ledger {@code a8202cd7f3}) and the relays' tree carry no such check: it is a consensus
 * rule, new at {@code 5cc95f4c}, for Dijkstra headers only.
 *
 * <p>What these validators add to the rule: they keep that state across their own rollback (undo
 * journal, checkpoints), a refusal comes before the injected crypto chain is asked, and outside
 * rc-2026w41 nothing changes.
 */
final class Regression_lf4_w41_leios_header_checks_followers {

  /** 1 s slots; 3·1500 + 4000 + 2600 = 11 100 ms, so a certificate needs 12 slots. */
  private static final LeiosParams PARAMS =
      LeiosParams.fromDijkstraGenesis(1500, 4000, 2600, 400, 3, 4, 1000, 12_500_000, 90_112, 1000);

  private static final long GAP = 12;
  private static final EpochSchedule EPOCHS = new EpochSchedule(1000, 0, 0, 1000);

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  private static void useW41() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static void praosFields(CborWriter w, long slot, long major) {
    w.writeUInt(slot); // block_number
    w.writeUInt(slot);
    w.writeNull(); // prev_hash
    w.writeBytes(filled(32, 0x11)); // issuer_vkey
    w.writeBytes(filled(32, 0x22)); // vrf_vkey
    w.writeArrayHeader(2).writeBytes(filled(64, 0x33)).writeBytes(filled(80, 0x44));
    w.writeUInt(4); // block_body_size
    w.writeBytes(filled(32, 0x55)); // block_body_hash
    w.writeArrayHeader(4).writeBytes(filled(32, 0x66)).writeUInt(0).writeUInt(0);
    w.writeBytes(filled(64, 0x77)); // operational_cert
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
  }

  /** A 12-field Dijkstra header; {@code announcedSize == null} writes a nil announcement. */
  private static BlockHeader dijkstra(long slot, boolean certified, Long announcedSize) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(12);
    praosFields(w, slot, 12);
    w.writeBool(certified);
    if (announcedSize == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeBytes(filled(32, 0x99)).writeUInt(announcedSize);
    }
    w.writeBytes(filled(448, 0x88));
    return BlockHeader.decodeDijkstra(w.toByteArray());
  }

  private static BlockHeader conway(long slot) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(10);
    praosFields(w, slot, 10);
    w.writeBytes(filled(448, 0x88));
    return BlockHeader.decodeConway(w.toByteArray());
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  // ─────────────────────────────── PeerHeaderValidator ───────────────────────────────

  /** The crypto chain: always passes, counts how often it is asked. */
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

  private static PeerHeaderValidator peer(CountingCrypto crypto, List<ProtocolViolation> seen) {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            seed(), 0L, new HashMap<>(), -1L, Map.of(), EPOCHS, 2L, crypto, 100);
    v.setViolationLog(ProtocolViolationLog.counting(seen::add));
    return v;
  }

  @Test
  void peerRefusesACertificateTooYoungBeforeTheCryptoChain() {
    useW41();
    CountingCrypto crypto = new CountingCrypto();
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(crypto, seen);
    v.setLeiosParams(epoch -> PARAMS);
    v.fastForwardThrough(List.of(dijkstra(100, false, 7L))); // the trusted announcing block
    assertFalse(v.verify(dijkstra(100 + GAP - 1, true, null)), "LeiosCertTooYoung");
    assertEquals(0, crypto.calls, "refused before the KES/VRF chain is asked");
    assertEquals(1, seen.size());
    assertTrue(seen.get(0).detail().contains("LeiosCertTooYoung"), seen.get(0).detail());
    assertTrue(v.verify(dijkstra(100 + GAP, true, null)), "slot == minCertificationSlot");
    assertEquals(1, crypto.calls);
  }

  @Test
  void peerRefusesACertificateAfterAHeaderThatClearedTheAnnouncement() {
    useW41();
    List<ProtocolViolation> seen = new ArrayList<>();
    PeerHeaderValidator v = peer(new CountingCrypto(), seen);
    v.setLeiosParams(epoch -> PARAMS);
    assertTrue(v.verify(dijkstra(100, false, 7L)));
    assertTrue(v.verify(dijkstra(105, false, null)));
    assertFalse(v.verify(dijkstra(200, true, null)), "LeiosCertWithoutAnnouncement");
    assertTrue(seen.get(0).detail().contains("LeiosCertWithoutAnnouncement"), seen.get(0).detail());
  }

  @Test
  void peerRollbackRestoresThePredecessorsAnnouncement() {
    useW41();
    PeerHeaderValidator v = peer(new CountingCrypto(), new ArrayList<>());
    v.setLeiosParams(epoch -> PARAMS);
    assertTrue(v.verify(dijkstra(100, false, 7L)));
    assertTrue(v.verify(dijkstra(105, false, null)));
    assertTrue(v.rollbackTo(100));
    assertTrue(v.verify(dijkstra(100 + GAP, true, null)), "the child of the announcing block");
  }

  @Test
  void peerRefusesAnOversizedAnnouncementAndUnwiredParameters() {
    useW41();
    PeerHeaderValidator v = peer(new CountingCrypto(), new ArrayList<>());
    assertFalse(v.verify(dijkstra(100, false, null)), "no Leios parameters wired under w41");
    v.setLeiosParams(epoch -> PARAMS);
    assertFalse(v.verify(dijkstra(100, false, 1001L)), "LeiosEbTooBig");
    assertTrue(v.verify(dijkstra(100, false, 1000L)), "at the parameter");
  }

  @Test
  void peerDoesNotJudgeConwayHeadersOrW36Headers() {
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator w36 = peer(crypto, new ArrayList<>());
    // No parameters, an oversized announcement, certificates without (or too soon after) an
    // announcement: the w36 rules have none of these checks.
    assertTrue(w36.verify(dijkstra(100, false, 1001L)));
    assertTrue(w36.verify(dijkstra(101, true, null)));
    assertTrue(w36.verify(dijkstra(102, true, null)));
    assertEquals(3, crypto.calls);

    useW41();
    PeerHeaderValidator conway = peer(new CountingCrypto(), new ArrayList<>());
    assertTrue(conway.verify(conway(100)), "a Conway header runs Praos, not Praos2");
  }

  // ─────────────────────────────────── HeaderMonitor ───────────────────────────────────

  /** The crypto chain: always passes, counts how often it is asked. */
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

  private static HeaderMonitor monitor(CountingCheck check) {
    return new HeaderMonitor(
        seed(),
        0,
        EPOCHS,
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        800, // k = 10
        129_600,
        62,
        check);
  }

  private static LedgerPoint point(BlockHeader h) {
    return new LedgerPoint(h.slot(), h.headerHash());
  }

  @Test
  void monitorEnforceRefusesACertificateTooYoungBeforeTheCryptoChain() {
    useW41();
    CountingCheck check = new CountingCheck();
    HeaderMonitor m = monitor(check);
    m.setLeiosParams(epoch -> PARAMS);
    m.setEnforce(true);
    assertTrue(m.check(dijkstra(100, false, 7L)));
    HeaderValidationException refused =
        assertThrows(
            HeaderValidationException.class, () -> m.check(dijkstra(100 + GAP - 1, true, null)));
    assertEquals(100 + GAP - 1, refused.slot());
    assertEquals(1, check.calls, "refused before the KES/VRF chain is asked");
    assertTrue(m.check(dijkstra(100 + GAP, true, null)), "slot == minCertificationSlot");
  }

  @Test
  void monitorModeReportsFlagsAndFollowsTheAdoptedChain() {
    useW41();
    HeaderMonitor m = monitor(new CountingCheck());
    m.setLeiosParams(epoch -> PARAMS);
    BlockHeader tooYoung = dijkstra(100 + GAP - 1, true, null);
    assertTrue(m.check(dijkstra(100, false, 7L)));
    assertFalse(m.check(tooYoung), "reported, not thrown");
    assertEquals(1, m.leiosHeaderViolationCount());
    assertTrue(m.headerDiverged(tooYoung.headerHash()), "the producer must not build on it");
    // The monitor follows the adopted chain: the refused header announced nothing, so a
    // certificate on its child has no announcement to certify.
    assertFalse(m.check(dijkstra(200, true, null)));
    assertEquals(2, m.leiosHeaderViolationCount());
  }

  @Test
  void monitorCandidateBranchesAndRollbacksStartFromTheAnchorsState() {
    useW41();
    HeaderMonitor m = monitor(new CountingCheck());
    m.setLeiosParams(epoch -> PARAMS);
    BlockHeader announcing = dijkstra(100, false, 7L);
    assertTrue(m.check(announcing));
    assertTrue(
        m.validateCandidate(point(announcing), List.of(dijkstra(100 + GAP - 1, true, null)))
            .isEmpty(),
        "a branch with a too-young certificate is refused");
    assertTrue(
        m.validateCandidate(point(announcing), List.of(dijkstra(100 + GAP, true, null)))
            .isPresent());

    assertTrue(m.check(dijkstra(105, false, null))); // clears the announcement
    assertTrue(m.rollbackTo(point(announcing)));
    assertTrue(m.check(dijkstra(100 + GAP, true, null)), "the announcement is back");
  }

  @Test
  void monitorDoesNotJudgeConwayHeadersOrW36Headers() {
    HeaderMonitor w36 = monitor(new CountingCheck());
    assertTrue(w36.check(dijkstra(100, false, 1001L)));
    assertTrue(w36.check(dijkstra(101, true, null)));
    assertEquals(0, w36.leiosHeaderViolationCount());

    useW41();
    HeaderMonitor unwired = monitor(new CountingCheck());
    assertTrue(unwired.check(conway(100)), "a Conway header runs Praos, not Praos2");
    assertFalse(unwired.check(dijkstra(200, false, null)), "no Leios parameters wired under w41");
  }
}
