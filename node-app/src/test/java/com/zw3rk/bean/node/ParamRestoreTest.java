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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.checkpoint.ParamHistorySidecarStore;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.ParamScheduleAuthority.Decision;
import com.zw3rk.bean.node.ParamScheduleAuthority.Source;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.EnactedParamHistory;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PARAM-RESTORE (phase 2): {@link ParamRestore#apply} on a synthetic snapshot state, the sidecar
 * payload, the authority decision for the new sources, and the RATIFY monitor's rollback hook.
 */
final class ParamRestoreTest {

  private static final Ratio TAU = new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4));
  private static final LeiosGenesisParams GENESIS =
      new LeiosGenesisParams(1_000, 4_000, 40_000, 900, TAU, 40_000, 260_000, 1, 1, 4_000_000);

  private static LeiosParamsSchedule leios() {
    return new LeiosParamsSchedule(GENESIS, 1_000, 90_112);
  }

  private static RefScriptCapSchedule caps() {
    return new RefScriptCapSchedule(1_048_576, 204_800);
  }

  private static byte[] ebLimits(long refs, long txs) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(45)
        .writeUInt(refs)
        .writeUInt(46)
        .writeUInt(txs)
        .toByteArray();
  }

  // ----- a synthetic snapshot state ---------------------------------------------------------

  private static CborWriter ratio(CborWriter w, long n, long d) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(n).writeUInt(d);
  }

  /** The Conway 31 entries, as the snapshot fixture writes them, under an array of {@code len}. */
  private static CborWriter conwayEntries(CborWriter w, int len) {
    w.writeArrayHeader(len);
    w.writeUInt(44).writeUInt(155_381).writeUInt(90_112).writeUInt(16_384).writeUInt(1_100);
    w.writeUInt(2_000_000).writeUInt(500_000_000).writeUInt(18).writeUInt(500); // 5..8
    ratio(w, 3, 10); // 9 a0
    ratio(w, 3, 1000); // 10 rho
    ratio(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170).writeUInt(4_310); // 13, 14
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2);
    ratio(w, 577, 10_000);
    ratio(w, 721, 10_000_000); // 16 prices
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18
    w.writeUInt(5_000).writeUInt(150).writeUInt(3); // 19, 20, 21
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0);
    }
    w.writeUInt(100_000_000_000L).writeUInt(500_000_000).writeUInt(20); // 27, 28, 29
    ratio(w, 15, 1); // 30
    return w;
  }

  /** A 46-entry Dijkstra array: ref-script caps at 31-32, Leios keys 40-48 at 37-45. */
  private static byte[] dijkstraArray(long refs, long txs) {
    return dijkstraArray(refs, txs, 900);
  }

  private static byte[] dijkstraArray(long refs, long txs, long committee) {
    CborWriter w = conwayEntries(new CborWriter(), 46);
    w.writeUInt(2_000_000).writeUInt(300_000); // 31 perBlock, 32 perTx
    w.writeUInt(25_600); // 33 stride
    ratio(w, 12, 10); // 34 multiplier
    w.writeUInt(0).writeUInt(0); // 35, 36
    w.writeUInt(1_000).writeUInt(4_000).writeUInt(40_000).writeUInt(committee); // 37..40
    ratio(w, 3, 4); // 41
    w.writeUInt(refs).writeUInt(txs); // 42, 43
    w.writeArrayHeader(2).writeUInt(1).writeUInt(1); // 44
    w.writeUInt(4_000_000); // 45
    return w.toByteArray();
  }

  private static byte[] conwayArray() {
    return conwayEntries(new CborWriter(), 31).toByteArray();
  }

  /** The state nesting {@code SnapshotLoader.rawProtocolParams} walks, around {@code pparams}. */
  private static byte[] stateAround(byte[] pparams) {
    return stateAround(pparams, null);
  }

  /** As above, with {@code prev} as cgsPrevPParams (field 4) when it is not null. */
  private static byte[] stateAround(byte[] pparams, byte[] prev) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(prev == null ? 4 : 5)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(pparams);
    if (prev != null) {
      w.writeEncoded(prev);
    }
    return w.toByteArray();
  }

  private static String captureOut(Runnable body) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream saved = System.out;
    try {
      System.setOut(new PrintStream(out, true));
      body.run();
    } finally {
      System.setOut(saved);
    }
    return out.toString();
  }

  // ----- row 3 at the apply level ----------------------------------------------------------

  @Test
  void aSnapshotBootSeedsBothSchedulesFromTheArray(@TempDir Path dir) {
    LeiosParamsSchedule l = leios();
    RefScriptCapSchedule c = caps();
    ParamRestore.Seeded seeded =
        ParamRestore.apply(l, c, stateAround(dijkstraArray(308_000, 2_000_000)), 24, dir, null);

    assertTrue(seeded.arrayCarriedLeiosKeys());
    assertFalse(seeded.historyRestored());
    assertEquals(308_000, l.paramsFor(24).sizeEb());
    assertEquals(2_000_000, l.paramsFor(24).sizeEbTx());
    assertTrue(c.describe().contains("snapshot@24: perBlock=2000000,perTx=300000"), c.describe());
  }

  @Test
  void aConwayLengthArrayKeepsTheGenesisAndSaysSo(@TempDir Path dir) {
    LeiosParamsSchedule l = leios();
    String[] out = new String[1];
    ParamRestore.Seeded[] seeded = new ParamRestore.Seeded[1];
    out[0] =
        captureOut(
            () ->
                seeded[0] = ParamRestore.apply(l, null, stateAround(conwayArray()), 24, dir, null));
    assertFalse(seeded[0].arrayCarriedLeiosKeys());
    assertEquals(40_000, l.paramsFor(24).sizeEb(), "genesis values");
    assertTrue(out[0].contains("no Leios keys"), out[0]);
  }

  @Test
  void anArrayAboveTheW42LimitRefusesTheBoot(@TempDir Path dir) {
    // With no history and no previous array under the ceiling the last valid limits cannot be
    // established, so the boot is refused (the history-backed cases are in
    // LeiosParamsKeepOldTest).
    LeiosParamsSchedule l = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    assertThrows(
        RuntimeException.class,
        () ->
            ParamRestore.apply(
                l, null, stateAround(dijkstraArray(600_001, 2_000_000)), 24, dir, null));
    assertEquals(40_000, l.paramsFor(24).sizeEb(), "the schedule is as it was");
  }

  @Test
  void aFromGenesisBootIsLeftToTheRefold(@TempDir Path dir) {
    LeiosParamsSchedule l = leios();
    assertEquals(ParamRestore.Seeded.NONE, ParamRestore.apply(l, caps(), null, 0, dir, null));
    assertEquals(40_000, l.paramsFor(24).sizeEb());
  }

  // ----- row 4 at the apply level: the TRUST resume ----------------------------------------

  /**
   * A TRUST resume after an F4-style enactment: the snapshot array carries the refused 769,231, and
   * the sidecar carries the history that explains it. The restarted node must run the limits it ran
   * before the restart (308,000 / 2,000,000), not the genesis ones.
   */
  @Test
  void aTrustResumeAboveTheCeilingRunsTheSameLimitsAsBeforeTheRestart(@TempDir Path dir)
      throws Exception {
    LeiosParamsSchedule before =
        new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    before.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    before.enact(26, List.of(ebLimits(769_231, 5_000_000)));
    before.enact(28, List.of(ebLimits(480_000, 5_000_000)));
    byte[] payload = ParamRestore.encodePayload(before, null, 30);
    Point settled = Point.at(1_000, new byte[32]);
    ParamHistorySidecarStore.write(dir, settled, payload);

    LeiosParamsSchedule l = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    ParamRestore.Seeded seeded =
        ParamRestore.apply(
            l,
            null,
            stateAround(dijkstraArray(769_231, 5_000_000)),
            27,
            dir,
            new LedgerPoint(1_000, new byte[32]));
    assertTrue(seeded.arrayCarriedLeiosKeys());
    assertTrue(seeded.historyRestored());
    for (long epoch = 27; epoch <= 35; epoch++) {
      assertEquals(
          before.paramsFor(epoch).sizeEb(), l.paramsFor(epoch).sizeEb(), "S_EB, epoch " + epoch);
      assertEquals(
          before.paramsFor(epoch).sizeEbTx(),
          l.paramsFor(epoch).sizeEbTx(),
          "S_EB-tx, epoch " + epoch);
      assertEquals(
          before.paramsFor(epoch).enactedSizeEb(),
          l.paramsFor(epoch).enactedSizeEb(),
          "enacted, epoch " + epoch);
    }
    assertEquals(308_000, l.paramsFor(27).sizeEb());
    assertEquals(480_000, l.paramsFor(28).sizeEb());
  }

  /**
   * The history starts where the writer's fold started. A node booted from a Haskell snapshot at
   * epoch 27 (already on 308,000 / 2,000,000, no history) enacts F4 live at 32 and keeps those
   * limits. Its sidecar holds {32: F4} AND the origin (27, 308,000 / 2,000,000); a resume folds
   * from that origin, not from the genesis file, so the limits are the same after the restart.
   */
  @Test
  void aSnapshotBootedWritersHistoryResumesOnTheLimitsItRanBefore(@TempDir Path dir)
      throws Exception {
    LeiosParamsSchedule writer =
        new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    ParamRestore.apply(
        writer, null, stateAround(dijkstraArray(308_000, 2_000_000)), 27, dir.resolve("w"), null);
    writer.enact(32, List.of(ebLimits(769_231, 5_000_000)));
    assertEquals(308_000, writer.paramsFor(33).sizeEb(), "kept before the restart");
    assertEquals(27, writer.origin().epoch());

    Point settled = Point.at(2_000, new byte[32]);
    ParamHistorySidecarStore.write(dir, settled, ParamRestore.encodePayload(writer, null, 40));

    LeiosParamsSchedule resumed =
        new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    // validate's payload check accepts it (and it names no genesis fold)
    assertEquals(
        null,
        ParamRestore.payloadCheck(resumed, null)
            .problem(ParamRestore.encodePayload(writer, null, 40)));
    ParamRestore.apply(
        resumed,
        null,
        stateAround(dijkstraArray(769_231, 5_000_000)),
        40,
        dir,
        new LedgerPoint(2_000, new byte[32]));
    for (long epoch = 27; epoch <= 47; epoch++) {
      assertEquals(
          writer.paramsFor(epoch).sizeEb(), resumed.paramsFor(epoch).sizeEb(), "S_EB " + epoch);
      assertEquals(
          writer.paramsFor(epoch).sizeEbTx(),
          resumed.paramsFor(epoch).sizeEbTx(),
          "S_EB-tx " + epoch);
    }
    for (long epoch = 40; epoch <= 47; epoch++) { // the enacted view below the base is the base's
      assertEquals(
          writer.paramsFor(epoch).enactedSizeEb(),
          resumed.paramsFor(epoch).enactedSizeEb(),
          "enacted " + epoch);
    }
    assertEquals(308_000, resumed.paramsFor(40).sizeEb());
    assertEquals(2_000_000, resumed.paramsFor(40).sizeEbTx());
    assertEquals(27, resumed.origin().epoch(), "the chained resume keeps the writer's origin");
    // and a second generation of the same chain resumes the same way
    byte[] again = ParamRestore.encodePayload(resumed, null, 41);
    assertEquals(
        null,
        ParamRestore.payloadCheck(
                new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42), null)
            .problem(again));
  }

  /**
   * W43 nit 1 (Opus review): a sidecar whose origin is ahead of the snapshot base aborts the seed
   * with a message that names the file and the way out, not a bare schedule error.
   */
  @Test
  void aSidecarOriginAheadOfTheSnapshotBaseAbortsNamingTheFile(@TempDir Path dir)
      throws Exception {
    LeiosParamsSchedule writer =
        new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    ParamRestore.apply(
        writer, null, stateAround(dijkstraArray(308_000, 2_000_000)), 27, dir.resolve("w"), null);
    Point settled = Point.at(2_000, new byte[32]);
    ParamHistorySidecarStore.write(dir, settled, ParamRestore.encodePayload(writer, null, 40));

    LeiosParamsSchedule resumed =
        new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                ParamRestore.apply(
                    resumed,
                    null,
                    stateAround(dijkstraArray(308_000, 2_000_000)),
                    20, // the snapshot is at epoch 20, the sidecar's origin at 27
                    dir,
                    new LedgerPoint(2_000, new byte[32])));
    assertTrue(e.getMessage().contains("ledger-checkpoint"), e.getMessage());
    assertTrue(e.getMessage().contains("ahead of the base"), e.getMessage());
  }

  /** A v1 payload has no origin: it is refused by the payload check that validate runs. */
  @Test
  void aV1PayloadIsRefusedByThePayloadCheck() {
    LeiosParamsSchedule l = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    byte[] v1 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(EnactedParamHistory.EMPTY.encode())
            .writeNull()
            .toByteArray();
    String problem = ParamRestore.payloadCheck(l, null).problem(v1);
    assertTrue(problem != null && problem.contains("cannot be applied"), problem);
    assertTrue(problem.contains("v1") && problem.contains("origin"), problem);
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> ParamRestore.restore(l, null, v1));
  }

  @Test
  void aTrustResumeRestoresTheHistoryOntoTheSnapshotBase(@TempDir Path dir) throws Exception {
    LeiosParamsSchedule before = leios();
    RefScriptCapSchedule beforeCaps = caps();
    before.seedBase(
        24,
        ParamRestore.toGenesisParams(
            SnapshotLoader.leiosParamsOf(dijkstraArray(308_000, 2_000_000)).orElseThrow()));
    before.enact(26, List.of(ebLimits(500_000, 3_000_000)));
    before.enact(29, List.of(ebLimits(600_000, 3_500_000)));
    byte[] payload = ParamRestore.encodePayload(before, beforeCaps, 27);
    Point settled = Point.at(1_000, new byte[32]);
    ParamHistorySidecarStore.write(dir, settled, payload);

    LeiosParamsSchedule l = leios();
    RefScriptCapSchedule c = caps();
    ParamRestore.Seeded seeded =
        ParamRestore.apply(
            l,
            c,
            stateAround(dijkstraArray(308_000, 2_000_000)),
            24,
            dir,
            new LedgerPoint(1_000, new byte[32]));

    assertTrue(seeded.arrayCarriedLeiosKeys());
    assertTrue(seeded.historyRestored());
    assertEquals(308_000, l.paramsFor(25).sizeEb());
    assertEquals(500_000, l.paramsFor(27).sizeEb(), "epoch 26 is settled and restored");
    assertEquals(500_000, l.paramsFor(40).sizeEb(), "epoch 29 was past the settled epoch 27");
  }

  @Test
  void aPayloadThatIsNotOursStopsTheBootInsteadOfRunningOnWrongLimits(@TempDir Path dir)
      throws Exception {
    Point settled = Point.at(1_000, new byte[32]);
    ParamHistorySidecarStore.write(dir, settled, new byte[] {1, 2, 3});
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                ParamRestore.apply(
                    leios(),
                    null,
                    stateAround(dijkstraArray(308_000, 2_000_000)),
                    24,
                    dir,
                    new LedgerPoint(1_000, new byte[32])));
    // The message names the file and the remedy (finding 3).
    assertTrue(e.getMessage().contains("ledger-checkpoint.params"), e.getMessage());
    assertTrue(e.getMessage().contains("Delete that file"), e.getMessage());
  }

  // ----- the payload check validate runs before the overlay is kept -------------------------

  @Test
  void thePayloadCheckAcceptsOurPayloadAndNamesWhyItRefusesOthers() {
    LeiosParamsSchedule live = leios();
    live.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    byte[] good = ParamRestore.encodePayload(live, caps(), 30);
    var check = ParamRestore.payloadCheck(leios(), caps());

    assertEquals(null, check.problem(good), "our own payload is usable");
    assertTrue(check.problem(new byte[] {1, 2, 3}).contains("cannot be applied"));
    assertTrue(check.problem(new byte[0]).contains("cannot be applied"));

    // a well-formed payload whose update does not convert (a 0 ms announcement period)
    EnactedParamHistory zero =
        EnactedParamHistory.EMPTY.plus(
            26,
            List.of(new CborWriter().writeMapHeader(1).writeUInt(40).writeUInt(0).toByteArray()));
    byte[] badUpdate = v2Payload(zero);
    assertTrue(check.problem(badUpdate).contains("cannot be applied"));

    // and a history past the W42 limit, for a W42 schedule: since the owner's Q4 decision
    // (2026-10-26) it is usable, and restores the keep-old outcome (LeiosParamsKeepOldTest)
    LeiosParamsSchedule w42 = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    byte[] tooBig = v2Payload(EnactedParamHistory.EMPTY.plus(26, List.of(ebLimits(600_001, 1))));
    assertEquals(null, ParamRestore.payloadCheck(w42, null).problem(tooBig));
    assertEquals(null, ParamRestore.payloadCheck(w42, null).problem(good));
  }

  /** A v2 payload of {@code history}, folded from the genesis file ({@link #GENESIS}). */
  private static byte[] v2Payload(EnactedParamHistory history) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(15)
        .writeBytes(history.encode())
        .writeUInt(0) // origin epoch + 1: the genesis file
        .writeUInt(GENESIS.announcementPeriodMs())
        .writeUInt(GENESIS.votePeriodMs())
        .writeUInt(GENESIS.diffusionPeriodMs())
        .writeUInt(GENESIS.committeeSize())
        .writeUInt(GENESIS.quorumThreshold().numerator().longValueExact())
        .writeUInt(GENESIS.quorumThreshold().denominator().longValueExact())
        .writeUInt(GENESIS.maxEndorserBlockReferencesSize())
        .writeUInt(GENESIS.maxEndorserBlockTxsSize())
        .writeUInt(GENESIS.maxEndorserBlockExecutionUnitsMemory())
        .writeUInt(GENESIS.maxEndorserBlockExecutionUnitsSteps())
        .writeUInt(GENESIS.maxRefScriptSizePerEndorserBlock())
        .writeUInt(GENESIS.maxEndorserBlockReferencesSize())
        .writeUInt(GENESIS.maxEndorserBlockTxsSize())
        .writeNull()
        .toByteArray();
  }

  @Test
  void thePayloadCheckChangesNothing() {
    LeiosParamsSchedule l = leios();
    RefScriptCapSchedule c = caps();
    LeiosParamsSchedule live = leios();
    live.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    assertEquals(
        null, ParamRestore.payloadCheck(l, c).problem(ParamRestore.encodePayload(live, c, 30)));
    assertEquals(40_000, l.paramsFor(30).sizeEb(), "a dry run: nothing was restored");
    assertTrue(l.changeEpochs().isEmpty());
  }

  // ----- finding 2: the previous array answers below the snapshot's epoch --------------------

  @Test
  void aCommitteeSizeChangeIntoTheSnapshotEpochSeatsItWithThePreviousSize(@TempDir Path dir) {
    LeiosParamsSchedule l = leios();
    byte[] state =
        stateAround(dijkstraArray(308_000, 2_000_000, 500), dijkstraArray(308_000, 2_000_000, 900));
    ParamRestore.apply(l, null, state, 24, dir, null);

    assertEquals(500, l.paramsFor(24).committeeSize(), "the current array is epoch 24's");
    assertEquals(900, l.paramsFor(23).committeeSize(), "the previous array answers below it");
    assertEquals(
        900,
        com.zw3rk.bean.node.leios.LeiosProducerService.seatingParamsFor(l::paramsFor, 24)
            .committeeSize(),
        "epoch 24 is seated from the size in force in epoch 23");
    assertFalse(l.describe().contains("no previous array"), l.describe());
  }

  /**
   * C5 nit 1: a previous array that is mistyped (not an array) is corrupt, like a current array
   * with malformed Leios entries: the boot aborts instead of a WARNING and a silent fallback.
   */
  @Test
  void aMistypedPreviousArrayAbortsTheSeedLikeAMalformedCurrentOne(@TempDir Path dir) {
    LeiosParamsSchedule l = leios();
    String before = l.describe();
    byte[] mistyped = new CborWriter().writeUInt(5).toByteArray();
    byte[] state = stateAround(dijkstraArray(308_000, 2_000_000, 500), mistyped);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> ParamRestore.apply(l, null, state, 24, dir, null));
    assertTrue(e.getMessage().contains("previous"), e.getMessage());
    assertEquals(before, l.describe(), "the schedule keeps what it had (the genesis base)");
  }

  @Test
  void withoutAPreviousArrayTheCurrentOneAnswersBelowAndTheLineSaysSo(@TempDir Path dir) {
    LeiosParamsSchedule l = leios();
    ParamRestore.apply(l, null, stateAround(dijkstraArray(308_000, 2_000_000, 500)), 24, dir, null);
    assertEquals(500, l.paramsFor(23).committeeSize(), "today's behaviour");
    assertTrue(l.describe().contains("no previous array"), l.describe());

    // a previous array too short to carry the keys is the same
    LeiosParamsSchedule short1 = leios();
    ParamRestore.apply(
        short1,
        null,
        stateAround(dijkstraArray(308_000, 2_000_000, 500), conwayArray()),
        24,
        dir,
        null);
    assertEquals(500, short1.paramsFor(23).committeeSize());
    assertTrue(short1.describe().contains("no previous array"), short1.describe());
  }

  // ----- finding 1: no sidecar once the candidate has failed ---------------------------------

  private static RatifyMonitor throwingMonitor() {
    return new RatifyMonitor(
        EpochSchedule.forNetwork("preview"),
        1000,
        GovRelation.ROOT,
        () -> {
          throw new IllegalStateException("boom");
        },
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> new byte[0],
        epoch -> null);
  }

  @Test
  void theSidecarIsWithheldOnceTheCandidateHasFailedAndTheReasonIsLoggedOnce() {
    LeiosParamsSchedule l = leios();
    l.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    RatifyMonitor m = throwingMonitor();
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    var source = ValidationStage.paramHistorySource(l, null, epochs, m);
    Point p = Point.at(epochs.firstSlotOf(1030) + 5, new byte[32]);

    assertTrue(source.apply(p).isPresent(), "no failure so far: the history is written");

    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      m.enactedIdsForEpoch(1001); // the candidate fails: that boundary is missing from l
      assertTrue(source.apply(p).isEmpty(), "history known to be incomplete is not persisted");
      assertTrue(source.apply(p).isEmpty());
    } finally {
      System.setErr(saved);
    }
    String log = err.toString();
    assertEquals(1, log.split("ledger-checkpoint.params is NOT written", -1).length - 1, log);
  }

  @Test
  void withNoMonitorTheSourceAlwaysWrites() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    var source = ValidationStage.paramHistorySource(leios(), null, epochs, null);
    assertTrue(source.apply(Point.at(epochs.firstSlotOf(1030), new byte[32])).isPresent());
  }

  // ----- finding 4: the gauge follows the live failure count -------------------------------

  @Test
  void theGaugeTurnsZeroWhenACandidateFailsAfterTheBootDecision() {
    RatifyMonitor m = throwingMonitor();
    Decision boot =
        ParamScheduleAuthority.decide(
            true, true, false, 0, 0, new ParamRestore.Seeded(true, false));
    assertTrue(boot.authoritative());
    String before = ParamScheduleAuthority.prometheus(leios(), null, boot, m);
    assertTrue(before.contains("source=\"snapshot-array\"} 1"), before);

    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      m.enactedIdsForEpoch(1001); // the boot replay (or a live boundary) fails
    } finally {
      System.setErr(saved);
    }
    String after = ParamScheduleAuthority.prometheus(leios(), null, boot, m);
    assertTrue(after.contains("source=\"snapshot-array\"} 0"), after);
    assertTrue(after.contains("bean_ratify_enact_candidate_failed_total 1"), after);
  }

  @Test
  void aSinkFailureAlsoTurnsTheGaugeZeroAndWithholdsTheSidecar() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m = monitor(epochs);
    LeiosParamsSchedule l = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    RefScriptCapSchedule c = caps();
    m.setEnactedParameterUpdatesSink(ValidationStage.enactedUpdatesSink(l, c, null, null));
    Decision boot =
        ParamScheduleAuthority.decide(
            true, true, false, 0, 0, new ParamRestore.Seeded(true, false));
    var source = ValidationStage.paramHistorySource(l, c, epochs, m);
    Point p = Point.at(epochs.firstSlotOf(1030) + 5, new byte[32]);
    assertTrue(source.apply(p).isPresent());

    // Force the sink itself to fail (an update LeiosParamsSchedule cannot convert: a 0 ms
    // announcement period) while still delivering to the reference-script cap schedule. This was a
    // key 45 of 600,001 until the owner's Q4 decision (2026-10-26): that one is now kept out of the
    // schedule without a failure (LeiosParamsKeepOldTest).
    byte[] badLeiosAndValidCap =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(35)
            .writeUInt(300_000)
            .writeUInt(40)
            .writeUInt(0)
            .toByteArray();
    var combinedSink =
        ValidationStage.enactedUpdatesSink(
            l,
            c,
            new com.zw3rk.bean.ledger.conway.Mempool(
                new java.util.HashMap<>(),
                new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0),
                -1,
                1 << 20),
            new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0));
    assertThrows(
        RuntimeException.class, () -> combinedSink.accept(1001L, List.of(badLeiosAndValidCap)));
    assertEquals(
        List.of(1001L),
        c.changeEpochs(),
        "a LeiosParamsSchedule failure must not skip RefScriptCapSchedule delivery");

    m.setEnactedParameterUpdatesSink(
        (epoch, updates) -> l.enact(epoch, List.of(badLeiosAndValidCap)));
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      m.enactedIdsForEpoch(1001);
      assertTrue(source.apply(p).isEmpty(), "sidecar withheld after sink failure");
    } finally {
      System.setErr(saved);
    }
    String after = ParamScheduleAuthority.prometheus(l, c, boot, m);
    assertTrue(after.contains("source=\"snapshot-array\"} 0"), after);
    assertTrue(after.contains("bean_ratify_enact_candidate_failed_total 1"), after);
  }

  @Test
  void thePayloadRoundTripsForEitherScheduleAbsent() {
    LeiosParamsSchedule l = leios();
    l.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    byte[] leiosOnly = ParamRestore.encodePayload(l, null, 30);
    LeiosParamsSchedule back = leios();
    ParamRestore.restore(back, caps(), leiosOnly);
    assertEquals(l.describe(), back.describe());
    assertArrayEquals(leiosOnly, ParamRestore.encodePayload(back, null, 30));
    assertThrows(
        IllegalArgumentException.class, () -> ParamRestore.restore(leios(), null, new byte[] {0}));
  }

  // ----- the decision for the new sources --------------------------------------------------

  @Test
  void aSnapshotBootIsAuthoritativeOnlyWhenTheArrayCarriedTheLeiosKeys() {
    Decision array =
        ParamScheduleAuthority.decide(
            true, true, false, 0, 0, new ParamRestore.Seeded(true, false));
    assertEquals(Source.SNAPSHOT_ARRAY, array.source());
    assertTrue(array.authoritative());

    Decision trust =
        ParamScheduleAuthority.decide(true, true, false, 0, 0, new ParamRestore.Seeded(true, true));
    assertEquals(Source.CHECKPOINT_SIDECAR, trust.source());
    assertTrue(trust.authoritative());

    Decision conway =
        ParamScheduleAuthority.decide(
            true, true, false, 0, 0, new ParamRestore.Seeded(false, false));
    assertEquals(Source.SNAPSHOT_GENESIS_BASE, conway.source());
    assertFalse(conway.authoritative());
    Decision conwayTrust =
        ParamScheduleAuthority.decide(
            true, true, false, 0, 0, new ParamRestore.Seeded(false, true));
    assertFalse(conwayTrust.authoritative(), "a Conway-length base stays non-authoritative");
  }

  @Test
  void aCandidateFailureAfterASnapshotSeedMakesItNonAuthoritativeAndIsCarried() {
    Decision d =
        ParamScheduleAuthority.decide(true, true, false, 0, 3, new ParamRestore.Seeded(true, true));
    assertFalse(d.authoritative());
    assertEquals(Source.CHECKPOINT_SIDECAR, d.source());
    assertEquals(3L, d.candidateFailures());
    assertTrue(d.reason().contains("may be missing"), d.reason());
  }

  @Test
  void theDecisionCarriesTheFailureCountTheLineWillPrint() {
    Decision refold = ParamScheduleAuthority.decide(false, true, true, 500, 2);
    assertEquals(2L, refold.candidateFailures());
    assertTrue(refold.reason().contains("may be missing"), refold.reason());
    assertEquals(0L, ParamScheduleAuthority.decide(false, true, true, 500, 0).candidateFailures());
  }

  @Test
  void theCapsGaugeIsAbsentOnEverySnapshotSource() {
    for (Source source : List.of(Source.SNAPSHOT_ARRAY, Source.CHECKPOINT_SIDECAR)) {
      String text =
          ParamScheduleAuthority.prometheus(leios(), caps(), new Decision(source, true, ""), null);
      assertTrue(text.contains("schedule=\"leios\",source=\"" + source.label() + "\"} 1"), text);
      assertFalse(text.contains("ref_script_caps"), text);
    }
  }

  // ----- the rollback hook ----------------------------------------------------------------

  private static RatifyMonitor monitor(EpochSchedule epochs) {
    return new RatifyMonitor(
        epochs,
        1000,
        GovRelation.ROOT,
        () -> GovState.EMPTY,
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> new byte[0],
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(List.of(), Ratio.ZERO, false, false),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY));
  }

  @Test
  void aRollbackTellsTheSinkTheEpochOfThePointAndASinkFailureIsLoggedNotThrown() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m = monitor(epochs);
    List<Long> told = new ArrayList<>();
    m.setRolledBackToEpochSink(told::add);
    m.rollbackTo(new LedgerPoint(epochs.firstSlotOf(1005) + 5, new byte[32]));
    assertEquals(List.of(1005L), told);

    m.setRolledBackToEpochSink(
        epoch -> {
          throw new IllegalStateException("boom");
        });
    m.rollbackTo(new LedgerPoint(epochs.firstSlotOf(1004) + 1, new byte[32])); // does not throw
    m.setRolledBackToEpochSink(null);
    m.rollbackTo(new LedgerPoint(epochs.firstSlotOf(1003) + 1, new byte[32]));
    assertEquals(List.of(1005L), told, "a cleared sink is not called");
  }

  /**
   * AD30 (-): a rollback older than the oldest remembered boundary is refused (SEC-F-2) BEFORE the
   * governed-schedule hook runs, so the schedules are not mutated by a refused rollback. (+,
   * regression): a rollback within memory still tells the sink.
   */
  @Test
  void ad30ARefusedRollbackNeverFiresTheScheduleHook() throws Exception {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m = monitor(epochs);
    List<Long> told = new ArrayList<>();
    m.setRolledBackToEpochSink(told::add);
    long evicted = epochs.firstSlotOf(1005);
    var field = RatifyMonitor.class.getDeclaredField("evictedBoundarySlot");
    field.setAccessible(true);
    field.setLong(m, evicted); // four boundaries were remembered; older ones were evicted
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class,
        () -> m.rollbackTo(new LedgerPoint(epochs.firstSlotOf(1003) + 1, new byte[32])));
    assertEquals(List.of(), told, "AD30: the refused rollback left the schedules untouched");
    m.rollbackTo(new LedgerPoint(evicted + 5, new byte[32])); // inside the remembered window
    assertEquals(List.of(1005L), told, "a rollback within memory still tells the sink");
  }

  @Test
  void theStageSinkDropsLaterEntriesFromBothSchedules() {
    LeiosParamsSchedule l = leios();
    RefScriptCapSchedule c = caps();
    l.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    c.enact(
        24,
        List.of(new CborWriter().writeMapHeader(1).writeUInt(35).writeUInt(300_000).toByteArray()));
    ValidationStage.rolledBackSink(l, c).accept(23L);
    assertTrue(l.changeEpochs().isEmpty());
    assertTrue(c.changeEpochs().isEmpty());
    assertEquals(null, ValidationStage.rolledBackSink(null, null));
  }
}
