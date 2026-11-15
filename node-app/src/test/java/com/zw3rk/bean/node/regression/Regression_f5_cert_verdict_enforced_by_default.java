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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertEnforceGate;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * F5: a ranking block whose header sets {@code leios_certified} and whose certificate is not VALID
 * is refused by default, and the announced EB's closure is never applied. Before, {@code
 * certEnforce} defaulted to false, so the header bit alone folded the closure — including
 * transactions that fail phase 1 — whatever the verdict.
 *
 * <p>Upstream: ouroboros-consensus {@code 1f2984cc} (rc-2026w45, the live magic-164 release) {@code
 * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:641-667} refuses {@code
 * LeiosCertificateWithoutAnnouncement}, {@code LeiosMissingCommittee} and {@code
 * LeiosInvalidCertificate}; only then does it apply the closure ({@code :676-683}), without
 * validation, on the certificate's authority ({@code :897-907}; {@code Shelley/Ledger/Leios.hs:243}
 * {@code ValidateNone}). {@code ReapplyVal} ({@code :580-622}) skips the check for a block adopted
 * before: bean's boot replays and deep re-anchor re-derive do the same through {@link
 * LeiosCertEnforceGate}.
 */
final class Regression_f5_cert_verdict_enforced_by_default {

  private static final String PROP = "cardano.bean.leios.cert.enforce";

  private static final byte[] EB = filled(32, 0x0E);
  private static final List<byte[]> CLOSURE = List.of(new byte[] {0x11, 0x22});

  // ---- the posture default ---------------------------------------------------------------------

  @Test
  void liveCertPostureIsOnByDefaultAndOffOnlyByExplicitFalse() {
    assertTrue(withProp(null, EbFoldingBlockSink::liveCertEnforce));
    assertTrue(withProp("true", EbFoldingBlockSink::liveCertEnforce));
    assertTrue(withProp("yes", EbFoldingBlockSink::liveCertEnforce));
    assertFalse(withProp("false", EbFoldingBlockSink::liveCertEnforce));
    assertFalse(withProp(" FALSE ", EbFoldingBlockSink::liveCertEnforce));
  }

  // ---- (−) refused: the header bit is not a fold authority --------------------------------------

  /** (−) A certificate that does not verify refuses the CertRB; the closure is not applied. */
  @Test
  void anInvalidCertificateIsRefusedByDefaultAndItsClosureNeverFolds() {
    Scenario sc = scenario(verdict(EbFoldingBlockSink.CertVerdict.INVALID));
    sc.applyAnnouncer();

    LeiosCertValidationException ex =
        assertThrows(LeiosCertValidationException.class, sc::applyCertRb);
    assertTrue(ex.getMessage().contains("does not verify"), ex.getMessage());
    assertTrue(sc.rec.closures.isEmpty(), "the closure must not fold on a failed certificate");
    assertEquals(1, sc.rec.applied.size(), "only the announcer applied");
    assertEquals(1, sc.sink.certObservation().localInvalidCount());
  }

  /** (−) A certificate bean cannot check (no committee) refuses the CertRB, as upstream. */
  @Test
  void anUnverifiableCertificateIsRefusedByDefault() {
    Scenario sc = scenario(verdict(EbFoldingBlockSink.CertVerdict.UNVERIFIABLE));
    sc.applyAnnouncer();

    LeiosCertValidationException ex =
        assertThrows(LeiosCertValidationException.class, sc::applyCertRb);
    assertTrue(ex.getMessage().contains("could not be verified"), ex.getMessage());
    assertTrue(sc.rec.closures.isEmpty());
  }

  /** (−) A sink wired not to verify ({@code NOT_WIRED}) refuses every CertRB rather than fold. */
  @Test
  void aSinkThatCannotVerifyRefusesRatherThanFolds() {
    Scenario sc = scenario(EbFoldingBlockSink.CertVerifier.NOT_WIRED);
    sc.applyAnnouncer();

    assertThrows(LeiosCertValidationException.class, sc::applyCertRb);
    assertTrue(sc.rec.closures.isEmpty());
  }

  /**
   * (−) A CertRB whose announcing parent is unknown has no committee epoch and is refused (upstream
   * {@code LeiosCertificateWithoutAnnouncement}); before, it applied body-only.
   */
  @Test
  void aCertRbWithNoKnownAnnouncingParentIsRefused() {
    Scenario sc = scenario(EbFoldingBlockSink.CertVerifier.ACCEPT_ALL);
    // The production verifier: without the parent's slot it has no committee epoch. Its committee
    // provider must not even be consulted.
    sc.sink.setCertVerifier(
        new LeiosLedgerCertVerifier(
            slot -> slot / 86_400,
            epoch -> {
              throw new AssertionError("no committee lookup without a parent slot");
            }));
    // The announcer is never applied, so its announcement is unknown.
    LeiosCertValidationException ex =
        assertThrows(LeiosCertValidationException.class, sc::applyCertRb);
    assertTrue(ex.getMessage().contains("no known announcing parent"), ex.getMessage());
    assertTrue(sc.rec.applied.isEmpty(), "nothing applied, not even body-only");
  }

  // ---- (+) accepted --------------------------------------------------------------------------

  /** (+) A VALID certificate folds the closure, then the CertRB. */
  @Test
  void aValidCertificateFoldsTheClosure() {
    Scenario sc = scenario(verdict(EbFoldingBlockSink.CertVerdict.VALID));
    sc.applyAnnouncer();
    sc.applyCertRb();

    assertEquals(2, sc.rec.applied.size());
    assertEquals(1, sc.rec.closures.size());
    assertSame(CLOSURE.get(0), sc.rec.closures.get(0).get(0));
    assertEquals(1, sc.sink.certObservation().verifiedCount());
  }

  /** (+) The explicit escape hatch keeps the old observe-only posture: the closure folds. */
  @Test
  void theExplicitObserveOnlyPostureStillFoldsAndCounts() {
    Scenario sc = scenario(verdict(EbFoldingBlockSink.CertVerdict.INVALID));
    sc.sink.setCertEnforce(false);
    sc.applyAnnouncer();
    sc.applyCertRb();

    assertEquals(1, sc.rec.closures.size());
    assertEquals(1, sc.sink.certObservation().localInvalidCount());
  }

  // ---- reapplication (upstream ReapplyVal) ----------------------------------------------------

  /**
   * (+) Before the boot replays are done the gate is not live: the node's own adopted chain is
   * reapplied and an unverifiable certificate (σ already past its epoch) does not wedge the boot.
   * (−) Once armed, the same verdict refuses.
   */
  @Test
  void theBootReplayReappliesAndTheArmedFollowRefuses() {
    LeiosCertEnforceGate gate = LeiosCertEnforceGate.afterBootReplay();
    assertFalse(gate.enforcing(), "not live before the boot replays end");

    Scenario replay = scenario(verdict(EbFoldingBlockSink.CertVerdict.UNVERIFIABLE));
    replay.sink.setCertEnforceGate(gate);
    replay.applyAnnouncer();
    replay.applyCertRb();
    assertEquals(1, replay.rec.closures.size(), "a reapplied CertRB folds as adopted");

    gate.armLive();
    assertTrue(gate.enforcing());
    Scenario live = scenario(verdict(EbFoldingBlockSink.CertVerdict.UNVERIFIABLE));
    live.sink.setCertEnforceGate(gate);
    live.applyAnnouncer();
    assertThrows(LeiosCertValidationException.class, live::applyCertRb);
    assertTrue(live.rec.closures.isEmpty());
  }

  /** (+) A reapply scope suspends the verdict only while it is open, and closes exactly once. */
  @Test
  void aReapplyScopeSuspendsOnlyWhileOpen() {
    LeiosCertEnforceGate gate = LeiosCertEnforceGate.live();
    LeiosCertEnforceGate.Scope scope = gate.reapply();
    assertFalse(gate.enforcing());

    Scenario sc = scenario(verdict(EbFoldingBlockSink.CertVerdict.INVALID));
    sc.sink.setCertEnforceGate(gate);
    sc.applyAnnouncer();
    sc.applyCertRb();
    assertEquals(1, sc.rec.closures.size(), "re-derive reapplies the adopted chain");

    scope.close();
    scope.close(); // idempotent: a second close must not re-arm a concurrent scope's suspension
    assertTrue(gate.enforcing());
    LeiosCertEnforceGate.Scope outer = gate.reapply();
    LeiosCertEnforceGate.Scope inner = gate.reapply();
    inner.close();
    inner.close();
    assertFalse(gate.enforcing(), "the outer scope is still open");
    outer.close();
    assertTrue(gate.enforcing());
  }

  // ---- production wiring ----------------------------------------------------------------------

  /**
   * Wiring guard: every live fold sink in FoldSinkStage takes the live posture and the ONE shared
   * gate; FinishStage arms it after the replays; the deep re-anchor re-derive runs in its scope.
   */
  @Test
  void productionWiresThePostureTheSharedGateAndItsArming() throws Exception {
    String fold = Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/FoldSinkStage.java"));
    for (String sink : List.of("utxoFoldSink", "sigmaFoldSink", "governanceFoldSink")) {
      assertTrue(
          fold.contains(sink + ".setCertEnforce(EbFoldingBlockSink.liveCertEnforce())"),
          sink + " must take the live certificate posture");
      assertTrue(
          fold.contains(sink + ".setCertEnforceGate(certEnforceGate)"),
          sink + " must share the one gate");
    }
    assertTrue(fold.contains("LeiosCertEnforceGate.afterBootReplay()"));
    assertFalse(fold.contains("setCertEnforce(false)"), "no production sink observes only");

    String finish = Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/FinishStage.java"));
    int replay = finish.indexOf("replayFromGenesisUtxoWindow(");
    int arm = finish.indexOf("certEnforceGate().armLive()");
    assertTrue(replay > 0 && arm > replay, "the gate is armed after the boot replays");

    // R2-2: the forge's pre-embed self-check, wired under the same posture, over the ledger
    // verifier, never blocking on a cold committee, counted on the shared observation.
    String production =
        Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/ProductionStage.java"));
    int posture = production.indexOf("if (EbFoldingBlockSink.liveCertEnforce()) {");
    int wire =
        production.indexOf(
            "leiosProducer.setEmbedSelfCheckIfWarm(\n"
                + "            com.zw3rk.bean.node.leios.LeiosProducerService.ledgerSelfCheck(\n"
                + "                foldSinks.ledgerCertVerifier()));");
    assertTrue(posture > 0 && wire > posture, "ProductionStage wires the forge self-check");
    assertTrue(
        production.contains(
            "leiosProducer.setCertObservation(localServices.certObservationReport().get());"),
        "self-check refusals reach the shared leios-cert status line");

    String follow = Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/FollowStage.java"));
    assertTrue(follow.contains("rederive.setReapplyScope("), "the re-derive reapplies");
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private record Scenario(
      EbFoldingBlockSink sink,
      Rec rec,
      SyntheticLeiosBlocks.Built announcer,
      SyntheticLeiosBlocks.Built certRb) {
    void applyAnnouncer() {
      sink.applyBlock(new LedgerPoint(100L, announcer.headerHash()), announcer.block());
    }

    void applyCertRb() {
      sink.applyBlock(new LedgerPoint(120L, certRb.headerHash()), certRb.block());
    }
  }

  /** A default-posture sink (no {@code setCertEnforce} call) over an announcer and its CertRB. */
  private static Scenario scenario(EbFoldingBlockSink.CertVerifier verifier) {
    Rec rec = new Rec();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) -> Arrays.equals(eb, EB) ? Optional.of(CLOSURE) : Optional.empty(),
            verifier);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(EB, 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            120,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    return new Scenario(sink, rec, announcer, certRb);
  }

  private static EbFoldingBlockSink.CertVerifier verdict(EbFoldingBlockSink.CertVerdict v) {
    return (cert, parent) -> v;
  }

  private static boolean withProp(String value, java.util.function.BooleanSupplier body) {
    String old = System.getProperty(PROP);
    try {
      if (value == null) {
        System.clearProperty(PROP);
      } else {
        System.setProperty(PROP, value);
      }
      return body.getAsBoolean();
    } finally {
      if (old == null) {
        System.clearProperty(PROP);
      } else {
        System.setProperty(PROP, old);
      }
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final class Rec implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();
    final List<List<byte[]>> closures = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      applied.add(point);
      closures.add(certifiedClosure);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(p -> p.slot() > point.slot());
    }
  }
}
