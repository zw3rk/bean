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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.HeaderValidator.LeiosHeaderFailure;
import com.zw3rk.bean.consensus.HeaderValidator.LeiosHeaderVerdict;
import com.zw3rk.bean.consensus.HeaderValidator.LeiosPredecessor;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 6): the three Leios header checks of {@code rc-2026w41}. Upstream runs them in
 * {@code updateChainDepState} before the KES and VRF checks, for {@code Praos2} (Dijkstra) headers
 * only (ouroboros-consensus {@code 5cc95f4c} {@code
 * ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/PolyPraos.hs:608-615}):
 *
 * <ul>
 *   <li>{@code LeiosEbTooBig} ({@code PolyPraos.hs:684-703}, {@code leiosContextFreeHeaderChecks}):
 *       an announcement whose size is strictly above {@code maxEndorserBlockReferencesSize} of the
 *       ledger view forecast for the header's slot ({@code Praos2.hs:153-154}).
 *   <li>{@code LeiosCertWithoutAnnouncement} ({@code PolyPraos.hs:741-762}): the cert bit is set
 *       and the predecessor's state holds no announcement, or is at Origin.
 *   <li>{@code LeiosCertTooYoung} ({@code PolyPraos.hs:743-757}): the cert bit is set and the slot
 *       is below {@code minCertificationSlot} = announcing slot + {@code ceil((3·announcement +
 *       vote + diffusion) / slotLength)} ({@code
 *       ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:292-310});
 *       the equal slot is accepted.
 * </ul>
 *
 * The state they read is the last applied header's slot and announcement; every applied header
 * replaces it and a header without an announcement clears it ({@code PolyPraos.hs:657-660}); the
 * crossing from Conway starts it empty ({@code Praos2.hs:189-200}). None of this exists at the pin
 * (cardano-ledger {@code a8202cd7f3}) or in the relays' tree ({@code
 * cardano-ledger-conway-1.22.1.0}): the checks are consensus rules, new at {@code 5cc95f4c}, and
 * only a TODO at {@code cbd10033} ({@code Protocol/Praos.hs:527-536}). They run only under the
 * rc-2026w41 rules.
 *
 * <p>Inputs are hand-built headers; no cryptography is involved in these checks.
 */
final class Regression_lf4_w41_leios_header_checks {

  /** 1 s slots; 3·1500 + 4000 + 2600 = 11 100 ms, so the gap is ceil(11.1) = 12 slots. */
  private static final long SLOT_MS = 1000;

  private static final long MAX_EB_REFERENCES_SIZE = 1000;

  private static final LeiosParams PARAMS =
      LeiosParams.fromDijkstraGenesis(
          1500, 4000, 2600, 400, 3, 4, MAX_EB_REFERENCES_SIZE, 12_500_000, 90_112, SLOT_MS);

  /** Computed here from the upstream formula, independently of {@link LeiosParams}. */
  private static final long GAP = (3 * 1500 + 4000 + 2600 + SLOT_MS - 1) / SLOT_MS;

  private static final LongFunction<LeiosParams> ANY_SLOT = slot -> PARAMS;

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec.usePqHeaders(false);
    com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.resetForTesting();
  }

  private static void useW41() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A 12-field Dijkstra header: {@code certified} is field 11, {@code announcedSize} the size of
   * field 12's announcement ({@code null} writes nil).
   */
  static byte[] dijkstraHeaderBytes(long slot, boolean certified, Long announcedSize) {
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
    return w.toByteArray();
  }

  /** A 10-field Conway header. */
  static byte[] conwayHeaderBytes(long slot) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(10);
    praosFields(w, slot, 10);
    w.writeBytes(filled(448, 0x88));
    return w.toByteArray();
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

  private static BlockHeader dijkstra(long slot, boolean certified, Long announcedSize) {
    return BlockHeader.decodeDijkstra(dijkstraHeaderBytes(slot, certified, announcedSize));
  }

  private static BlockHeader conway(long slot) {
    return BlockHeader.decodeConway(conwayHeaderBytes(slot));
  }

  /**
   * A PQ-form Dijkstra header (10-field body, CIP-0206 variable-length objects — the shape a Dingo
   * PQ producer forges). The classical w41 reader refuses it at the field-count check, so without
   * PQ dispatch the Leios verdict is MALFORMED and every Dingo block is refused; with the gate
   * armed the same bytes judge as an uncertified, unannouncing header and pass.
   */
  private static BlockHeader pqDijkstra(long slot) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(10);
    w.writeUInt(slot);
    w.writeUInt(slot);
    w.writeNull();
    w.writeBytes(filled(901, 0x11));
    w.writeBytes(filled(6144, 0x22));
    w.writeArrayHeader(2).writeBytes(filled(32, 0x33)).writeBytes(filled(6144, 0x44));
    w.writeUInt(4);
    w.writeBytes(filled(32, 0x55));
    w.writeArrayHeader(4).writeBytes(filled(32, 0x66)).writeUInt(0).writeUInt(0);
    w.writeBytes(filled(2420, 0x77));
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0);
    w.writeBytes(filled(2780, 0x88));
    return new BlockHeader(
        BlockHeader.DIJKSTRA_ERA,
        slot,
        slot,
        new byte[0],
        filled(28, 0x11),
        filled(32, 0x33),
        4,
        filled(32, 0x55),
        0,
        12,
        0,
        w.toByteArray());
  }

  @Test
  void aPqFormDijkstraHeaderPassesTheLeiosChecksWhenPqDispatchIsArmed() {
    useW41();
    BlockHeader h = pqDijkstra(100);
    LeiosHeaderVerdict refused = check(h, LeiosPredecessor.after(99, false));
    assertEquals(LeiosHeaderFailure.MALFORMED, refused.failure(), refused.detail());
    com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec.usePqHeaders(true);
    LeiosHeaderVerdict v = check(h, LeiosPredecessor.after(99, false));
    assertNull(v.failure(), v.detail());
    assertEquals(LeiosPredecessor.after(100, false), v.next());
    LeiosHeaderVerdict blockPath =
        HeaderValidator.leiosBlockPathChecks(
            h, null, LeiosPredecessor.after(99, false), ANY_SLOT, null, null);
    assertNull(blockPath.failure(), blockPath.detail());
  }

  private static LeiosHeaderVerdict check(BlockHeader h, LeiosPredecessor predecessor) {
    return HeaderValidator.leiosHeaderChecks(h, predecessor, ANY_SLOT);
  }

  /** The state after applying {@code headers} in order from {@code from}, each one passing. */
  private static LeiosPredecessor apply(LeiosPredecessor from, BlockHeader... headers) {
    LeiosPredecessor s = from;
    for (BlockHeader h : headers) {
      LeiosHeaderVerdict v = check(h, s);
      assertFalse(v.refused(), "slot " + h.slot() + ": " + v.failure() + " " + v.detail());
      s = v.next();
    }
    return s;
  }

  // ─────────────────────────────── LeiosEbTooBig ───────────────────────────────

  @Test
  void anAnnouncementAboveTheParameterIsLeiosEbTooBig() {
    useW41();
    LeiosHeaderVerdict v =
        check(dijkstra(100, false, MAX_EB_REFERENCES_SIZE + 1), LeiosPredecessor.after(99, false));
    assertEquals(LeiosHeaderFailure.EB_TOO_BIG, v.failure(), v.detail());
  }

  @Test
  void anAnnouncementAtTheParameterIsAccepted() {
    // `when (announced > maxEbBodySize)`: strict, so the parameter itself is allowed.
    useW41();
    LeiosHeaderVerdict v =
        check(dijkstra(100, false, MAX_EB_REFERENCES_SIZE), LeiosPredecessor.after(99, false));
    assertNull(v.failure(), v.detail());
    assertEquals(LeiosPredecessor.after(100, true), v.next());
  }

  @Test
  void theSizeIsJudgedAgainstTheParametersOfTheHeadersOwnSlot() {
    useW41();
    List<Long> asked = new ArrayList<>();
    LongFunction<LeiosParams> perSlot =
        slot -> {
          asked.add(slot);
          return PARAMS;
        };
    HeaderValidator.leiosHeaderChecks(
        dijkstra(4242, false, 10L), LeiosPredecessor.after(4000, false), perSlot);
    assertEquals(List.of(4242L), asked);
  }

  // ───────────────────────── LeiosCertWithoutAnnouncement ─────────────────────────

  @Test
  void aCertifyingHeaderWhosePredecessorAnnouncedNothingIsRefused() {
    useW41();
    LeiosHeaderVerdict v = check(dijkstra(200, true, null), LeiosPredecessor.after(100, false));
    assertEquals(LeiosHeaderFailure.CERT_WITHOUT_ANNOUNCEMENT, v.failure(), v.detail());
  }

  @Test
  void aCertifyingHeaderWhosePredecessorAnnouncedIsAccepted() {
    useW41();
    LeiosPredecessor announcing =
        apply(LeiosPredecessor.after(90, false), dijkstra(100, false, 7L));
    assertEquals(LeiosPredecessor.after(100, true), announcing);
    LeiosHeaderVerdict v = check(dijkstra(200, true, null), announcing);
    assertNull(v.failure(), v.detail());
  }

  @Test
  void aHeaderWithoutAnAnnouncementClearsIt() {
    // Each applied header replaces the announcement; one without an announcement clears it, so the
    // certificate must ride on the announcing block's direct child.
    useW41();
    LeiosPredecessor cleared =
        apply(
            LeiosPredecessor.after(90, false),
            dijkstra(100, false, 7L), // announces
            dijkstra(105, false, null)); // announces nothing
    assertEquals(LeiosPredecessor.after(105, false), cleared);
    LeiosHeaderVerdict v = check(dijkstra(200, true, null), cleared);
    assertEquals(LeiosHeaderFailure.CERT_WITHOUT_ANNOUNCEMENT, v.failure(), v.detail());
  }

  @Test
  void aConwayHeaderIsNotJudgedAndLeavesNoAnnouncement() {
    // Conway runs Praos, not Praos2: no Leios check, whatever the parameters (none here), and the
    // crossing into Dijkstra starts with no announcement.
    useW41();
    LeiosHeaderVerdict conway =
        HeaderValidator.leiosHeaderChecks(conway(100), LeiosPredecessor.UNKNOWN, slot -> null);
    assertNull(conway.failure(), conway.detail());
    assertEquals(LeiosPredecessor.after(100, false), conway.next());
    LeiosHeaderVerdict first = check(dijkstra(200, true, null), conway.next());
    assertEquals(LeiosHeaderFailure.CERT_WITHOUT_ANNOUNCEMENT, first.failure(), first.detail());
  }

  // ─────────────────────────────── LeiosCertTooYoung ───────────────────────────────

  @Test
  void theGapIsOneCeilingOverTheTotalMilliseconds() {
    assertEquals(12, GAP);
    assertEquals(GAP, PARAMS.minCertificationGap());
  }

  @Test
  void aCertificateAtTheMinimumCertificationSlotIsAccepted() {
    useW41();
    LeiosHeaderVerdict v =
        check(dijkstra(100 + GAP, true, null), LeiosPredecessor.after(100, true));
    assertNull(v.failure(), v.detail());
  }

  @Test
  void aCertificateOneSlotBeforeTheMinimumCertificationSlotIsLeiosCertTooYoung() {
    useW41();
    LeiosHeaderVerdict v =
        check(dijkstra(100 + GAP - 1, true, null), LeiosPredecessor.after(100, true));
    assertEquals(LeiosHeaderFailure.CERT_TOO_YOUNG, v.failure(), v.detail());
  }

  @Test
  void aHeaderThatCertifiesAndAnnouncesIsAnnouncingForItsChild() {
    useW41();
    LeiosHeaderVerdict v = check(dijkstra(112, true, 9L), LeiosPredecessor.after(100, true));
    assertNull(v.failure(), v.detail());
    assertEquals(LeiosPredecessor.after(112, true), v.next());
  }

  // ─────────────────────────── order, parameters, generations ───────────────────────────

  @Test
  void theSizeCheckRunsBeforeTheCertificateChecks() {
    // leiosHeaderChecks runs leiosContextFreeHeaderChecks first.
    useW41();
    LeiosHeaderVerdict v =
        check(dijkstra(101, true, MAX_EB_REFERENCES_SIZE + 1), LeiosPredecessor.after(100, false));
    assertEquals(LeiosHeaderFailure.EB_TOO_BIG, v.failure(), v.detail());
  }

  @Test
  void unknownParametersRefuseADijkstraHeaderUnderW41() {
    useW41();
    LeiosHeaderVerdict v =
        HeaderValidator.leiosHeaderChecks(
            dijkstra(100, false, null), LeiosPredecessor.after(99, false), slot -> null);
    assertEquals(LeiosHeaderFailure.PARAMETERS_UNKNOWN, v.failure(), v.detail());
  }

  @Test
  void anUnknownPredecessorDoesNotJudgeTheCertBit() {
    // The first header after a seed: bean's seed carries no announcement, so its cert bit is not
    // judged (the size still is).
    useW41();
    assertNull(check(dijkstra(100, true, null), LeiosPredecessor.UNKNOWN).failure());
    assertEquals(
        LeiosHeaderFailure.EB_TOO_BIG,
        check(dijkstra(100, true, MAX_EB_REFERENCES_SIZE + 1), LeiosPredecessor.UNKNOWN).failure());
  }

  @Test
  void underW36NoLeiosHeaderCheckRuns() {
    // The w36 consensus (cbd10033) has these checks only as a TODO: the same headers pass, and the
    // parameters are never asked for.
    List<Long> asked = new ArrayList<>();
    LongFunction<LeiosParams> perSlot =
        slot -> {
          asked.add(slot);
          return PARAMS;
        };
    for (BlockHeader h :
        List.of(
            dijkstra(100, false, MAX_EB_REFERENCES_SIZE + 1),
            dijkstra(200, true, null),
            dijkstra(101, true, null))) {
      LeiosHeaderVerdict v =
          HeaderValidator.leiosHeaderChecks(h, LeiosPredecessor.after(100, false), perSlot);
      assertFalse(v.refused(), "slot " + h.slot() + ": " + v.failure());
    }
    assertTrue(asked.isEmpty(), "w36 reads no Leios parameter for a header");
  }

  // ───────── W43 correction: keep-old leaves the header check on the ENACTED size ─────────

  /**
   * Under keep-old (a schedule keeps an enacted key 45 above the wire ceiling out) {@code sizeEb}
   * is the kept value and {@code enactedSizeEb} the network's. Upstream's {@code LeiosEbTooBig}
   * reads the enacted pparam, so a header between the two is accepted and counted, and one above
   * the enacted value is refused.
   */
  @Test
  void underKeepOldTheHeaderCheckReadsTheEnactedSizeAndCountsTheGap() {
    useW41();
    com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.resetForTesting();
    LeiosParams kept = PARAMS.withEnactedSizeEb(MAX_EB_REFERENCES_SIZE + 500);
    assertEquals(MAX_EB_REFERENCES_SIZE, kept.sizeEb());
    LongFunction<LeiosParams> keptOld = slot -> kept;

    // at or under the kept limit: accepted, not counted
    assertNull(
        HeaderValidator.leiosHeaderChecks(
                dijkstra(100, false, MAX_EB_REFERENCES_SIZE),
                LeiosPredecessor.after(99, false),
                keptOld)
            .failure());
    assertEquals(0, com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.count());

    // between the kept and the enacted value: accepted, as upstream accepts it, and counted
    LeiosHeaderVerdict between =
        HeaderValidator.leiosHeaderChecks(
            dijkstra(101, false, MAX_EB_REFERENCES_SIZE + 400),
            LeiosPredecessor.after(100, false),
            keptOld);
    assertNull(between.failure(), between.detail());
    assertEquals(1, com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.count());

    // above the enacted value: refused
    LeiosHeaderVerdict above =
        HeaderValidator.leiosHeaderChecks(
            dijkstra(102, false, MAX_EB_REFERENCES_SIZE + 501),
            LeiosPredecessor.after(101, false),
            keptOld);
    assertEquals(LeiosHeaderFailure.EB_TOO_BIG, above.failure(), above.detail());
    assertEquals(1, com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.count());
    com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.resetForTesting();
  }
}
