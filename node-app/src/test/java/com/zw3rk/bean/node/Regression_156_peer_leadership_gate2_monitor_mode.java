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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.PeerHeaderValidator.LeadershipMode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for #156 Gate 2 (lode/plan/leadership-enforcement-flip.md): the peer-header
 * leader-stake threshold's {@code off|monitor|enforce} rollout mode.
 *
 * <p><b>The gap this closes.</b> {@code ENFORCE_LEADERSHIP} was a boolean: {@code
 * -Dcardano.bean.peer.leadership.off=true} either asserts the threshold or skips it entirely,
 * with no way to gather live evidence that re-enabling it (after the σ-6 POOLREAP fix,
 * {@code LedgerState.clearDelegationsTo}) is safe — the only way to find out was to enforce it,
 * which is exactly how the live mainnet and preprod producers each froze for 8.9–9.5 days in
 * August. This adds {@link LeadershipMode#MONITOR}: evaluate the threshold, LOG a would-be reject
 * with the detail needed to attribute it, but ADMIT the header regardless.
 *
 * <p><b>What is pinned.</b> (a) {@link LeadershipMode#parse} reproduces today's two live
 * configurations exactly — unset ⇒ {@code ENFORCE} (the compiled default), {@code
 * -Dcardano.bean.peer.leadership.off=true} ⇒ {@code OFF} (mainnet/preprod's actual running
 * config) — and the legacy flag wins over the new property whenever both are set, so a deploy
 * transitioning between them can never accidentally flip early. (b) {@code ENFORCE} rejects a
 * header whose leadership check fails, exactly as before. (c) {@code MONITOR} admits that same
 * header but logs a {@code [peer-leadership monitor] WOULD-REJECT} line naming the slot, issuer,
 * exact σ (a {@code Ratio}, never a lossy {@code double}), leader value, the materialised
 * threshold, and the verdict, and counts it. (d) {@code OFF} never even evaluates leadership
 * (mirrors the live kill-switch). (e) the pre-existing 9-arg constructor — used by every other
 * {@code PeerHeaderValidator} test and by every production caller before this task — resolves to
 * {@code ENFORCE} when no {@code -D} flag is set in this JVM, i.e. unchanged from before this
 * change.
 */
final class Regression_156_peer_leadership_gate2_monitor_mode {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final Ratio F = Ratio.of(1, 20); // a representative active-slot coefficient

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long slot, byte[] issuer, int vrf) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) vrf, (byte) slot});
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static Map<String, PoolDistribution.PoolStake> stakeFor(byte[] issuer) {
    return Map.of(
        HexFormat.of().formatHex(issuer),
        new PoolDistribution.PoolStake(issuer, new byte[32], 1, 100, 1));
  }

  /**
   * A crypto stub that separates the σ-independent ocert/KES/VRF chain (steps 1-3, {@code
   * checkLeadership=false}) from the leader-stake threshold (step 4, {@code checkLeadership=true})
   * — exactly the split {@code HeaderValidator#verify} makes — so a test can force "steps 1-3
   * sound, leadership fails" (a false-reject-shaped input) independently of "real forgery" (steps
   * 1-3 already fail). Records every {@code checkLeadership} value it is called with.
   */
  private static final class RecordingCrypto implements PeerHeaderValidator.HeaderCrypto {
    final List<Boolean> leadershipSeen = new ArrayList<>();
    boolean stepsOneToThreeOk = true;
    boolean leadershipPasses = false; // only consulted when checkLeadership=true

    @Override
    public boolean verify(
        byte[] raw,
        byte[] nonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      leadershipSeen.add(checkLeadership);
      if (!stepsOneToThreeOk) {
        return false;
      }
      return !checkLeadership || leadershipPasses;
    }
  }

  private static PeerHeaderValidator validator(
      PeerHeaderValidator.HeaderCrypto crypto, LeadershipMode mode) {
    return new PeerHeaderValidator(
        seed(),
        0L,
        new HashMap<>(),
        0L, // snapshot epoch 0
        stakeFor(ISSUER_A),
        TEN_SLOT_EPOCHS,
        2L,
        crypto,
        100,
        mode,
        F);
  }

  /** Run {@code body} with {@code System.err} captured, restoring it afterwards. */
  private static String captureErr(Runnable body) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setErr(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  // ── (a) LeadershipMode.parse reproduces today's two live configurations exactly ──────────────

  @Test
  void parseDefaultsToEnforceWhenNeitherFlagIsSet() {
    // The compiled default before this change (ENFORCE_LEADERSHIP = !off = true when unset).
    assertEquals(LeadershipMode.ENFORCE, LeadershipMode.parse(null, false));
    assertEquals(LeadershipMode.ENFORCE, LeadershipMode.parse("", false));
  }

  @Test
  void parseHonorsTheLegacyOffFlagExactlyAsToday() {
    // The live mainnet and preprod producers' actual running config: peer.leadership.off=true,
    // the new property never set.
    assertEquals(LeadershipMode.OFF, LeadershipMode.parse(null, true));
  }

  @Test
  void parseTheNewProperty() {
    assertEquals(LeadershipMode.OFF, LeadershipMode.parse("off", false));
    assertEquals(LeadershipMode.MONITOR, LeadershipMode.parse("monitor", false));
    assertEquals(LeadershipMode.ENFORCE, LeadershipMode.parse("enforce", false));
    assertEquals(LeadershipMode.MONITOR, LeadershipMode.parse("  MONITOR  ", false), "trims+case");
    assertEquals(
        LeadershipMode.OFF, LeadershipMode.parse("false", false), "legacy boolean grammar");
    assertEquals(
        LeadershipMode.ENFORCE, LeadershipMode.parse("true", false), "legacy boolean grammar");
    assertEquals(
        LeadershipMode.ENFORCE, LeadershipMode.parse("bogus", false), "unknown ⇒ safe default");
  }

  @Test
  void legacyOffFlagWinsOverTheNewPropertyDuringATransition() {
    // A deploy that adds the new property before dropping the legacy flag must not jump straight
    // to monitor/enforce — it stays OFF (today's live behaviour) until the legacy flag is dropped.
    assertEquals(LeadershipMode.OFF, LeadershipMode.parse("monitor", true));
    assertEquals(LeadershipMode.OFF, LeadershipMode.parse("enforce", true));
  }

  // ── (e) the default (no explicit mode) is unchanged ─────────────────────────────────────────

  @Test
  void theExistingNineArgConstructorDefaultsToEnforceAndRejectsAFailingHeader() {
    // Every pre-Gate-2 test and production caller uses this constructor with no mode argument at
    // all. With no -D flag set in this JVM it must resolve to ENFORCE (today's compiled default)
    // and reject exactly as before.
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false;
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            seed(), 0L, new HashMap<>(), 0L, stakeFor(ISSUER_A), TEN_SLOT_EPOCHS, 2L, crypto, 100);
    assertFalse(v.verify(header(5, ISSUER_A, 0x20)), "default mode still enforces");
    assertEquals(List.of(true), crypto.leadershipSeen, "default mode still asserts leadership");
  }

  // ── (b) ENFORCE rejects ───────────────────────────────────────────────────────────────────────

  @Test
  void enforceRejectsAHeaderThatFailsTheThreshold() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false;
    PeerHeaderValidator v = validator(crypto, LeadershipMode.ENFORCE);
    assertFalse(v.verify(header(5, ISSUER_A, 0x20)));
    assertEquals(List.of(true), crypto.leadershipSeen, "exactly one call, checkLeadership=true");
  }

  @Test
  void enforceAdmitsAHeaderThatClearsTheThreshold() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = true;
    PeerHeaderValidator v = validator(crypto, LeadershipMode.ENFORCE);
    assertTrue(v.verify(header(5, ISSUER_A, 0x20)));
    assertEquals(0L, v.monitorWouldRejectCount());
  }

  // ── (d) OFF never evaluates leadership ───────────────────────────────────────────────────────

  @Test
  void offNeverChecksLeadershipAndAdmitsRegardless() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false; // would fail if ever asked — OFF must never ask
    PeerHeaderValidator v = validator(crypto, LeadershipMode.OFF);
    String err = captureErr(() -> assertTrue(v.verify(header(5, ISSUER_A, 0x20))));
    assertEquals(
        List.of(false), crypto.leadershipSeen, "OFF only ever calls with checkLeadership=false");
    assertEquals("", err, "OFF logs nothing — it never evaluates the threshold at all");
    assertEquals(0L, v.monitorWouldRejectCount());
  }

  // ── (c) MONITOR admits but logs, with the required detail ───────────────────────────────────

  @Test
  void monitorAdmitsAWouldBeRejectAndLogsIt() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false; // steps 1-3 sound, leadership alone would fail
    PeerHeaderValidator v = validator(crypto, LeadershipMode.MONITOR);

    String err =
        captureErr(() -> assertTrue(v.verify(header(5, ISSUER_A, 0x20)), "monitor admits"));

    // The admission gate ran with checkLeadership=false (like OFF); the would-be verdict ran
    // separately with checkLeadership=true — both calls happened, in that order.
    assertEquals(List.of(false, true), crypto.leadershipSeen);
    assertEquals(1L, v.monitorWouldRejectCount());

    assertTrue(
        err.contains("[peer-leadership monitor] WOULD-REJECT"), "tagged + greppable: " + err);
    assertTrue(err.contains("slot 5"), "names the slot: " + err);
    assertTrue(err.contains(HexFormat.of().formatHex(ISSUER_A)), "names the issuer: " + err);
    assertTrue(
        err.contains("σ=Ratio["), "σ printed exactly (a Ratio), never a lossy double: " + err);
    assertTrue(err.contains("f=Ratio["), "f printed exactly (a Ratio): " + err);
    assertTrue(err.contains("leaderValue="), "names the leader value: " + err);
    assertTrue(err.contains("threshold="), "names the materialised threshold: " + err);
    assertTrue(err.contains("verdict=WOULD-REJECT"), "names the verdict: " + err);
    assertTrue(
        err.contains("admitting anyway"), "documents that MONITOR still admitted it: " + err);
  }

  @Test
  void theMonitorLineCarriesEverythingNeededToAttributeIt() {
    // Gate 3's entry criterion is "attribute every would-be reject", so the line has to stand on
    // its own: which σ (both halves), which η, which snapshot the σ came from, and HOW FAR the
    // leader value missed — a marginal-win miss (excess ~1e-6, the σ-1…σ-6 family) reads
    // completely differently from a gross one (wrong pool, wrong epoch's σ).
    PeerHeaderValidator.forgetMonitorReports();
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false;
    PeerHeaderValidator v = validator(crypto, LeadershipMode.MONITOR);

    String err = captureErr(() -> assertTrue(v.verify(header(6, ISSUER_A, 0x20))));

    assertTrue(err.contains("η="), "carries the epoch nonce for an offline recompute: " + err);
    assertTrue(err.contains("pos="), "carries leaderValue/2^256, the comparable position: " + err);
    assertTrue(err.contains("excess="), "carries how far the miss was: " + err);
    assertTrue(err.contains("snapshot="), "carries which snapshot σ came from: " + err);
    assertTrue(err.contains("headerEpoch="), "carries the header's epoch: " + err);
    assertTrue(err.contains("settledFrontier="), "carries the #149 frontier: " + err);
    assertTrue(err.contains("suppressed="), "carries the suppressed-line count: " + err);
  }

  @Test
  void theSameHeaderSeenFromEveryPeerLogsOnceButCountsEveryTime() {
    // Each peer owns its own validator, so without a process-wide de-duplication one canonical
    // header logs once per peer — and the mainnet wedge showed the degenerate shape of that:
    // 446 769 lines for a single slot. The COUNT must stay exact regardless; only printing is
    // budgeted, because the count is the evidence Gate 2's exit criterion reads.
    PeerHeaderValidator.forgetMonitorReports();
    RecordingCrypto first = new RecordingCrypto();
    RecordingCrypto second = new RecordingCrypto();
    first.leadershipPasses = false;
    second.leadershipPasses = false;
    PeerHeaderValidator peerA = validator(first, LeadershipMode.MONITOR);
    PeerHeaderValidator peerB = validator(second, LeadershipMode.MONITOR);

    String firstErr = captureErr(() -> assertTrue(peerA.verify(header(7, ISSUER_A, 0x20))));
    String secondErr = captureErr(() -> assertTrue(peerB.verify(header(7, ISSUER_A, 0x20))));

    assertTrue(firstErr.contains("WOULD-REJECT"), "the first peer's sighting prints: " + firstErr);
    assertEquals("", secondErr, "the second peer's identical sighting is de-duplicated");
    assertEquals(1L, peerA.monitorWouldRejectCount(), "each validator counts its own sighting");
    assertEquals(1L, peerB.monitorWouldRejectCount(), "including the one that did not print");

    // The dropped line is not lost: the next line that DOES print reports how many it stood for.
    String third = captureErr(() -> assertTrue(peerA.verify(header(8, ISSUER_A, 0x20))));
    assertTrue(third.contains("suppressed=1"), "the suppressed sighting is accounted: " + third);
  }

  @Test
  void monitorAdmitsAndLogsNothingWhenTheHeaderWouldHaveCleared() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = true; // would have led — nothing to monitor
    PeerHeaderValidator v = validator(crypto, LeadershipMode.MONITOR);
    String err = captureErr(() -> assertTrue(v.verify(header(5, ISSUER_A, 0x20))));
    assertEquals("", err, "no would-be reject ⇒ no log line");
    assertEquals(0L, v.monitorWouldRejectCount());
  }

  @Test
  void monitorNeverEvaluatesLeadershipWhenStepsOneToThreeAlreadyFail() {
    // A real forgery (bad KES/VRF/op-cert) is not a leadership question — MONITOR must reject it
    // exactly like ENFORCE/OFF would (steps 1-3 are unconditional), and must not log a would-be
    // reject for it (there is nothing to monitor: the header is simply invalid).
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.stepsOneToThreeOk = false;
    crypto.leadershipPasses = false;
    PeerHeaderValidator v = validator(crypto, LeadershipMode.MONITOR);
    String err = captureErr(() -> assertFalse(v.verify(header(5, ISSUER_A, 0x20))));
    assertEquals(
        List.of(false), crypto.leadershipSeen, "the second (leadership) call never happens");
    assertFalse(
        err.contains("[peer-leadership monitor]"), "a real forgery is not a would-be reject");
    assertEquals(0L, v.monitorWouldRejectCount());
  }

  @Test
  void monitorReportsAnAbsentIssuerJustLikeEnforceWouldRejectIt() {
    // A2 (2026-09-08 review). This test previously asserted the opposite — that an issuer with no
    // stake entry was skipped, "σ = 0 by construction" — which is exactly the conflation A2
    // identifies. A settled distribution that does not contain the issuer is a definite σ = 0, a
    // definite negative verdict, so ENFORCE rejects it and MONITOR must therefore report the same
    // would-be reject. Gate 2's whole contract is that MONITOR sees precisely what ENFORCE decides.
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false;
    PeerHeaderValidator v = validator(crypto, LeadershipMode.MONITOR);
    byte[] absentIssuer = filled(28, 0xB2);
    String err = captureErr(() -> assertTrue(v.verify(header(5, absentIssuer, 0x20))));
    assertEquals(
        List.of(false, true),
        crypto.leadershipSeen,
        "MONITOR admits on steps 1-3, then re-evaluates with the threshold to learn the verdict");
    assertTrue(err.contains("[peer-leadership monitor]"), "the would-be reject is reported");
    assertEquals(1L, v.monitorWouldRejectCount());
  }

  @Test
  void monitorCountsEachWouldBeRejectIndependently() {
    RecordingCrypto crypto = new RecordingCrypto();
    crypto.leadershipPasses = false;
    PeerHeaderValidator v = validator(crypto, LeadershipMode.MONITOR);
    captureErr(() -> v.verify(header(5, ISSUER_A, 0x20)));
    captureErr(() -> v.verify(header(6, ISSUER_A, 0x21)));
    assertEquals(2L, v.monitorWouldRejectCount());
  }
}
