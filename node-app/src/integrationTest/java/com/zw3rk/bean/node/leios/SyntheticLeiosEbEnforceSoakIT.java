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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * The M9.2 <b>Leios EB Gate-B ENFORCE-safety soak</b> — the accept-side gate that must be green
 * before the owner flips {@code -Dcardano.bean.leios.eb.enforce=true} ({@code
 * lode/runbooks/enforcement-flips.md} §0.1: "synthesize the accept-side soak offline first"). Where
 * {@link SyntheticLeiosEbDivergenceIT} drives the validating <em>apply</em> path ({@link
 * com.zw3rk.bean.consensus.leios.LeiosEbApplicator#applyEb}) and asserts no {@code
 * ValidationException}, this soak drives the <b>full production fold seam in ENFORCE mode</b> — the
 * exact {@link EbFoldingBlockSink} + {@link LeiosEbValidatingGate} composition {@code FullNodeMain}
 * installs when the flag is on — and asserts the enforce <em>verdict routing</em> is safe:
 *
 * <ol>
 *   <li><b>Accept side (the flip gate).</b> Replay a large synthetic settled certified-EB history
 *       through the enforce-mode seam and assert <b>zero false-parks</b>: no canonical,
 *       phase-1-valid certified EB is ever {@link LeiosCertRbParkedException PARKed}. A park of
 *       settled/canonical history is a <b>false-park = FAIL</b> by the enforce-soak doctrine
 *       (settled history is canonical, so a reject of it is a bean divergence). This is the
 *       CI-able, disk-speed stand-in for a multi-day live enforce follow.
 *   <li><b>Reject side.</b> Inject the adversarial closures (an invalid, value-non-conserving EB
 *       tx; an intra-EB double-spend) through the same enforce seam and assert each <b>PARKs</b> —
 *       the desired fail-closed behaviour. The fuller CIP-0164 threat model (under-quorum cert =
 *       Gate A; split / equivocated / uncertified EB = the structural registry, never a Gate-B
 *       park) is proven in {@code LeiosEbAdversarialSuiteTest}; this soak re-confirms the two
 *       Gate-B park classes over the very seam the accept-side soak exercises.
 *   <li><b>Realign safety (#131 Option E).</b> A certified EB whose CertRB sits at/below the
 *       durable settled frontier is <b>FOLDED, never PARKed</b>, <em>even in enforce</em> — so a
 *       {@code REALIGN_TO_TIP} resume in enforce mode cannot wedge on an already-settled EB whose
 *       own spend the ahead runs already contain (which off-frontier would false-reject as a
 *       double-spend).
 * </ol>
 *
 * <p>All three drive the <b>same</b> {@code EbFoldingBlockSink}/{@code LeiosEbValidatingGate}
 * classes the live producer runs; only the fixture (settled vs adversarial) and the frontier
 * supplier differ. The soak needs no live-producer or network dependency, so it always runs in CI.
 * The optional {@link #capturedSettledSegmentReplayNeverFalseParksInEnforce} extends the accept
 * side
 * over a <b>real</b> captured magic-164 segment (gated on {@code
 * -Dcardano.bean.leios.settledSegment}).
 */
final class SyntheticLeiosEbEnforceSoakIT {

  /**
   * Optional path to a real captured settled magic-164 segment (ImmutableDB + EB closure store).
   */
  static final String SETTLED_SEGMENT_PROP = "cardano.bean.leios.settledSegment";

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] WRONG_SEED = filled(32, 0x99);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  // ---- the soak shape (known-answer by construction; mirrors SyntheticLeiosEbDivergenceIT)
  // --------

  /** Independent lovelace lanes — each an isolated chain, so cross-lane state cannot mask a bug. */
  private static final int LANES = 8;

  /** Per-lane chain depth: {@code DEPTH} certified EBs, each spending the previous EB's output. */
  private static final int DEPTH = 64;

  /**
   * Certified-EB boundaries the soak replays through the enforce seam = one park-test per boundary.
   */
  private static final int TOTAL_BOUNDARIES = LANES * DEPTH; // 512

  /**
   * The minimum boundary count that counts as "≥1 epoch-equivalent of RB+EB history" (§9). Only a
   * fraction of a Praos epoch's slots carry a certified EB; replaying {@value} certified boundaries
   * at disk speed exceeds any single epoch's certified-EB count while staying CI-fast.
   */
  private static final int EPOCH_EQUIVALENT_BOUNDARIES = 500;

  private static final long FEE = 2_000;
  private static final long FINAL_COIN = 1_000_000;

  /**
   * Each lane's seed holds exactly {@code FINAL_COIN + DEPTH·FEE}, so the chain conserves value.
   */
  private static final long SEED_COIN = FINAL_COIN + DEPTH * FEE;

  /** Base slot for the RB stream; each EB claims a small, unique, increasing slot window. */
  private static final long BASE_SLOT = 81_117;

  // ================================================================================================
  // (1) ACCEPT SIDE — the flip gate: 0 false-parks over ≥1 epoch-equivalent of certified EB
  // history.
  // ================================================================================================

  @Test
  void settledCertifiedEbHistoryNeverFalseParksInEnforce(@TempDir Path dir) throws Exception {
    System.out.printf(
        "[LeiosEbEnforceSoakIT] spec pin: ledger=%s wire=%s net=%s(magic %d); ENFORCE accept-side"
            + " soak = SYNTHETIC %d lanes × %d depth = %d certified-EB boundaries%n",
        LeiosSpecPin.LEDGER_COMMIT,
        LeiosSpecPin.CONSENSUS_WIRE_COMMIT,
        LeiosSpecPin.NETWORK_NAME,
        LeiosSpecPin.NETWORK_MAGIC,
        LANES,
        DEPTH,
        TOTAL_BOUNDARIES);

    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr =
        enterprise(Blake2b.hash224(vkey)); // every output is key-locked to us: re-spendable

    // Build the whole certified history up front: LANES independent chains of DEPTH EBs each. Lane
    // L
    // step d spends lane L's step-(d-1) output (its seed at d=0), producing coin =
    // SEED_COIN-(d+1)·FEE
    // — the identical known-answer fixture the divergence IT proves, replayed here through the
    // enforce
    // fold seam rather than the bare applyEb path.
    byte[][] seeds = new byte[LANES][];
    List<List<Tx>> lanes = new ArrayList<>(LANES);
    for (int l = 0; l < LANES; l++) {
      seeds[l] = laneSeed(l);
      List<Tx> chain = new ArrayList<>(DEPTH);
      byte[] input = seeds[l];
      long inputVal = SEED_COIN;
      for (int d = 0; d < DEPTH; d++) {
        long coin = inputVal - FEE;
        chain.add(chainSpend(vkey, addr, input, coin, FEE));
        input = chain.get(d).bodyId();
        inputVal = coin;
      }
      lanes.add(chain);
    }

    try (LsmUtxoStore store = seededStore(dir.resolve("live"), addr, seeds)) {
      LiveFoldSink delegate = new LiveFoldSink(LedgerHandle.base(store));
      // The EXACT production ENFORCE composition: the validating gate over the live UTxO handle,
      // the
      // no-skip frontier sentinel (Gate B runs for every EB — the strictest posture), the closure
      // resolver over the by-slot map. A single sink here; the shared-gate UTxO+σ routing is pinned
      // by
      // LeiosEbAdversarialSuiteTest#oneGateBVerdictDrivesBothUtxoAndSigmaSinksIdentically.
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(delegate::live, LeiosEbValidatingGate.Mode.ENFORCE);
      Map<Long, List<byte[]>> closures = new LinkedHashMap<>();
      EbFoldingBlockSink sink = enforceSink(delegate, closures, gate, noSettledFrontier());

      // Round-robin by depth so lanes interleave across RBs (the realistic arrival order); per-lane
      // order is preserved so each chained input already exists when its EB is validated. Each EB
      // gets
      // an announcer RB (registers the announcement) then a direct-child CertRB (drives Gate B).
      int applied = 0;
      int falseParks = 0;
      long slotCursor = BASE_SLOT;
      for (int d = 0; d < DEPTH; d++) {
        for (int l = 0; l < LANES; l++) {
          Tx tx = lanes.get(l).get(d);
          long ebIndex = (long) d * LANES + l;
          byte[] ebHash = ebHash(ebIndex);
          long annSlot = slotCursor;
          long certSlot = slotCursor + 2;
          slotCursor += 4;

          closures.put(annSlot, List.of(tx.bytes()));
          Built announcer =
              v2Block(
                  1,
                  annSlot,
                  uniquePrev(ebIndex),
                  announcement(ebHash, tx.bytes().length),
                  false,
                  null,
                  List.of());
          Built cert =
              v2Block(
                  2,
                  certSlot,
                  announcer.headerHash(),
                  null,
                  true,
                  wellFormedCertificate(),
                  List.of());

          sink.applyBlock(new LedgerPoint(annSlot, announcer.headerHash()), announcer.block());
          try {
            sink.applyBlock(new LedgerPoint(certSlot, cert.headerHash()), cert.block());
            applied++;
          } catch (LeiosCertRbParkedException falsePark) {
            // A park of settled/canonical certified history is a FALSE-PARK by definition — the
            // enforce
            // accept-side gate fails. (This is the offline analogue of "header rejected at slot …"
            // on
            // the canonical chain aborting a header enforce soak — enforcement-flips.md §2.1.)
            falseParks++;
            fail(
                "false-park of settled certified EB history at lane "
                    + l
                    + " depth "
                    + d
                    + " (EB index "
                    + ebIndex
                    + "): "
                    + falsePark.getMessage());
          }
        }
      }

      // (1) ZERO FALSE-PARK over ≥1 epoch-equivalent of certified boundaries — the flip gate.
      assertEquals(0, falseParks, "no settled/certified EB may be false-parked in enforce");
      assertEquals(TOTAL_BOUNDARIES, applied, "every certified EB's CertRB folded (none parked)");
      assertEquals(
          TOTAL_BOUNDARIES, delegate.folds, "every certified EB folded its closure (calls3)");
      assertTrue(
          applied >= EPOCH_EQUIVALENT_BOUNDARIES,
          "replayed "
              + applied
              + " certified-EB boundaries in enforce (≥1 epoch-equivalent required)");

      // (2) The enforce fold reproduces the hand-computed known answer: every seed + intermediate
      // output spent, only each lane's last output live and worth exactly FINAL_COIN. Enforce
      // GATES;
      // it never alters the accepted state transition — so a green soak leaves the same UTxO the
      // divergence IT's unvalidated fold produces.
      LedgerHandle live = delegate.live();
      for (int l = 0; l < LANES; l++) {
        List<Tx> chain = lanes.get(l);
        assertTrue(
            live.get(seeds[l], 0).isEmpty(), "lane " + l + " seed spent by its first certified EB");
        for (int d = 0; d < DEPTH - 1; d++) {
          assertTrue(
              live.get(chain.get(d).bodyId(), 0).isEmpty(),
              "lane " + l + " intermediate output " + d + " consumed by the next certified EB");
        }
        assertTrue(
            live.get(chain.get(DEPTH - 1).bodyId(), 0).isPresent(),
            "lane " + l + " final output live after the enforce soak");
      }
    }
  }

  /**
   * <b>The rev-2 adversarial injection</b> ({@code lode/plan/leios-fork-recovery.md} §P5,
   * synthesizing the soak by injecting the adversarial conditions the live path would produce).
   * The accept-side soak above replays a clean settled history; the live enforce path also sees
   *
   * <ul>
   *   <li><b>re-reference</b> — Linear Leios's ~30-slot announce→certify gap means consecutive EBs
   *       are built from overlapping mempools, so EB k+1 routinely re-references a transaction EB k
   *       already folded (the P2a work-reuse case, and the exact shape of the 402/402 {@code input
   *       not found in UTxO: …#0} parks in {@code lode/research/leios/eb-park-cascade.md});
   *   <li><b>duplicate / out-of-order CertRB re-delivery</b> — the park → reorg → reconnect →
   *       re-fetch loop re-presents the same and earlier CertRBs (the G1 nonce double-fold class);
   *   <li><b>a rollback across a certified EB</b>, after which the same EB is re-applied.
   * </ul>
   *
   * <p>None of these may PARK: every one is honest, canonical history. Known-answer fixture — a
   * single chain {@code S → T1 → T2 → T3} — so the end state is hand-computable.
   */
  @Test
  void reReferencedAndReDeliveredCertifiedEbsNeverFalseParkInEnforce(@TempDir Path dir)
      throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] seed = laneSeed(0);

    Tx t1 = chainSpend(vkey, addr, seed, SEED_COIN - FEE, FEE);
    Tx t2 = chainSpend(vkey, addr, t1.bodyId(), SEED_COIN - 2 * FEE, FEE);
    Tx t3 = chainSpend(vkey, addr, t2.bodyId(), SEED_COIN - 3 * FEE, FEE);

    try (LsmUtxoStore store = seededStore(dir.resolve("live"), addr, new byte[][] {seed})) {
      LiveFoldSink delegate = new LiveFoldSink(LedgerHandle.base(store));
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(delegate::live, LeiosEbValidatingGate.Mode.ENFORCE);
      Map<Long, List<byte[]>> closures = new LinkedHashMap<>();
      EbFoldingBlockSink sink = enforceSink(delegate, closures, gate, noSettledFrontier());

      long ann1 = BASE_SLOT;
      long cert1 = ann1 + 2;
      long ann2 = ann1 + 4;
      long cert2 = ann2 + 2;
      closures.put(ann1, List.of(t1.bytes(), t2.bytes()));
      closures.put(ann2, List.of(t2.bytes(), t3.bytes())); // T2 RE-REFERENCED by the next EB

      Built announcer1 =
          v2Block(1, ann1, uniquePrev(1), announcement(ebHash(1), 128), false, null, List.of());
      Built certRb1 =
          v2Block(
              2, cert1, announcer1.headerHash(), null, true, wellFormedCertificate(), List.of());
      Built announcer2 =
          v2Block(3, ann2, uniquePrev(2), announcement(ebHash(2), 128), false, null, List.of());
      Built certRb2 =
          v2Block(
              4, cert2, announcer2.headerHash(), null, true, wellFormedCertificate(), List.of());

      LedgerPoint pAnn1 = new LedgerPoint(ann1, announcer1.headerHash());
      LedgerPoint pCert1 = new LedgerPoint(cert1, certRb1.headerHash());
      LedgerPoint pAnn2 = new LedgerPoint(ann2, announcer2.headerHash());
      LedgerPoint pCert2 = new LedgerPoint(cert2, certRb2.headerHash());

      // (a) the honest forward run, with the re-reference.
      noPark(() -> sink.applyBlock(pAnn1, announcer1.block()), "announcer 1");
      noPark(() -> sink.applyBlock(pCert1, certRb1.block()), "CertRB 1");
      noPark(() -> sink.applyBlock(pAnn2, announcer2.block()), "CertRB 2's announcer");
      noPark(() -> sink.applyBlock(pCert2, certRb2.block()), "CertRB 2 (re-references T2)");

      // (b) DUPLICATE re-delivery of the latest CertRB, then (c) OUT-OF-ORDER re-delivery of the
      // earlier one — the park → reconnect → re-fetch loop's arrival pattern.
      noPark(() -> sink.applyBlock(pCert2, certRb2.block()), "duplicate CertRB 2");
      noPark(() -> sink.applyBlock(pCert1, certRb1.block()), "out-of-order CertRB 1");

      // (d) a ROLLBACK across a certified EB, then re-apply it.
      sink.rollbackTo(pAnn2);
      noPark(() -> sink.applyBlock(pCert2, certRb2.block()), "CertRB 2 after a rollback across it");

      // Known answer: only T3's output is live; the seed and both intermediates are spent.
      LedgerHandle live = delegate.live();
      assertTrue(live.get(seed, 0).isEmpty(), "the seed is spent");
      assertTrue(live.get(t1.bodyId(), 0).isEmpty(), "T1#0 is spent");
      assertTrue(live.get(t2.bodyId(), 0).isEmpty(), "T2#0 is spent");
      assertTrue(live.get(t3.bodyId(), 0).isPresent(), "T3#0 is the only live output");
    }
  }

  /** Run {@code body}, failing the soak if it PARKs — a park of honest history is a false-park. */
  private static void noPark(ThrowingRun body, String what) throws Exception {
    try {
      body.run();
    } catch (LeiosCertRbParkedException falsePark) {
      fail("false-park in enforce on " + what + ": " + falsePark.getMessage());
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  // ================================================================================================
  // (2) REJECT SIDE — the adversarial Gate-B park classes fail closed (PARK) over the soak seam.
  // ================================================================================================

  @Test
  void invalidNonConservingEbTxParksInEnforce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = adversarialBase(dir)) {
      // tx: spends the single seeded input (1_170_000) → 1_000_000 out + fee 100_000: Σout+fee ≠
      // Σin.
      byte[] tx = adversarialTx(SEED, 1_000_000, 100_000);
      assertParksInEnforce(store, tx, "an invalid (value-non-conserving) certified EB tx");
    }
  }

  @Test
  void doubleSpendingEbClosureParksInEnforce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = adversarialBase(dir)) {
      // Two txs both spending the one seeded input — the second is BadInputsUTxO against the fork
      // the
      // first tombstoned, so the closure is rejected and the CertRB parks in enforce.
      byte[] first = adversarialTx(SEED, 1_000_000, 170_000);
      byte[] second = adversarialTxTo(SEED, enterpriseAddress(0x22), 900_000, 270_000);
      parkFixture(store, List.of(first, second), noSettledFrontier())
          .assertParks("a certified EB that double-spends an input");
    }
  }

  @Test
  void badWitnessEbTxParksInEnforce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = adversarialBase(dir)) {
      // Value-conserving but witnessed by the WRONG key — UTXOW rejects the unauthorized spend.
      byte[] tx = adversarialTx(WRONG_SEED, 1_000_000, 170_000);
      assertParksInEnforce(store, tx, "a certified EB tx with an unauthorized-spend (bad witness)");
    }
  }

  // ================================================================================================
  // (3) REALIGN SAFETY (#131 Option E) — a below-frontier settled EB FOLDS, never PARKs, in
  // enforce.
  // ================================================================================================

  @Test
  void alreadySettledEbBelowFrontierFoldsNotParksInEnforce(@TempDir Path dir) throws Exception {
    // Model a REALIGN_TO_TIP resume: the durable settled runs already contain this EB's own spend,
    // so
    // its input reads as already-spent (absent from the live base) — off-frontier that is a
    // double-spend the enforce gate would PARK on. The #131 skip must fold it unvalidated instead,
    // so
    // a realign restart in enforce mode does NOT wedge at an already-settled CertRB.
    try (LsmUtxoStore aboveStore = emptyBase(dir.resolve("above"));
        LsmUtxoStore belowStore = emptyBase(dir.resolve("below"))) {
      // The EB spends an input NOT present in the (empty) live base — a stand-in for "already spent
      // by
      // the ahead settled runs". Off-frontier this is BadInputsUTxO ⇒ PARK.
      byte[] tx = adversarialTxTo(SEED, enterpriseAddress(0x11), 1_000_000, 170_000);

      // (a) frontier AT/ABOVE the CertRB slot ⇒ the #131 skip folds it, NO park (enforce
      // realign-safe).
      ParkFixture below = parkFixture(belowStore, List.of(tx), frontierAt(REALIGN_CERT_SLOT));
      below.assertFoldsNotParks(
          "a certified EB at/below the durable settled frontier folds in enforce");

      // (b) the SAME EB with NO frontier skip ⇒ PARK — proving it is the frontier that averts the
      // wedge,
      // not a benign closure (the discriminator).
      ParkFixture above = parkFixture(aboveStore, List.of(tx), noSettledFrontier());
      above.assertParks(
          "off-frontier, the same already-spent EB DOES park — the #131 skip is load-bearing");
    }
  }

  // ================================================================================================
  // (3b) PARK → CONVERGE AUTO-FALLBACK — the guard that makes the enforce flip unconditionally safe.
  //
  // A certified EB that persistently fails Gate B in ENFORCE must PARK for a bounded first window
  // (the enforce benefit — a HALT, loud and reversible, that never rewrites a block) and then, once
  // the SAME CertRB has blocked the follow beyond the window, degrade TOWARD CONVERGENCE: fold the
  // certified closure on the certificate's authority + a loud banner, so the node stays live rather
  // than wedging forever on the park → reconnect → re-fetch loop. It used to degrade to a body-only
  // fold, which ended enforce in exactly the silent divergence monitor had, two minutes later
  // (fix/leios-certificate-wins). The window state MUST survive reconnects (the correctness crux —
  // a per-session counter would reset each reconnect and never reach the window). A fake clock
  // drives the window deterministically (no sleeps).
  // ================================================================================================

  @Test
  void persistentlyParkingCertRbFallsBackToConvergenceAfterWindow(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = adversarialBase(dir)) {
      // A value-conserving but WRONG-key-witnessed EB tx — UTXOW rejects it, so Gate B parks it in
      // enforce on every attempt (a genuinely-invalid certified EB, the M9.2 threat class).
      byte[] tx = adversarialTx(WRONG_SEED, 1_000_000, 170_000);
      AtomicLong clockNanos = new AtomicLong(0);
      long window = 60_000L;
      LeiosParkFallbackTracker tracker = new LeiosParkFallbackTracker(window, 1_024, clockNanos::get);
      FreshSession s = freshEnforceSession(store, tx, tracker);

      // Attempt 1 @ t=0: within the first window ⇒ PARK (the enforce benefit is preserved).
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> s.sink().applyBlock(s.certPoint(), s.cert().block()),
          "the first park within the window must still PARK (enforce refuses the divergent fold)");
      // Attempt 2 @ t=+30s: still within the window ⇒ PARK, never a premature fallback.
      clockNanos.set(ms(30_000));
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> s.sink().applyBlock(s.certPoint(), s.cert().block()),
          "a park still within the window must PARK, not fall back");
      assertEquals(0, s.delegate().folds, "no divergent closure is folded while parked");

      // Attempt 3 @ t=+70s (> window): the SAME CertRB has persistently blocked the follow past the
      // window ⇒ degrade TOWARD CONVERGENCE — fold the CERTIFIED closure + the loud banner, and
      // CONTINUE (no wedge, and no silent rewrite of a quorum-validated block either).
      clockNanos.set(ms(70_000));
      int bodyOnlyBefore = s.delegate().bodyOnlyApplies;
      String err = captureStderr(() -> s.sink().applyBlock(s.certPoint(), s.cert().block()));
      assertTrue(
          err.contains("PARK → CONVERGE"),
          "the fallback must emit the loud park→converge banner; got:\n" + err);
      assertEquals(
          1, s.delegate().folds, "the fallback FOLDS the certified closure — it converges");
      assertEquals(
          bodyOnlyBefore,
          s.delegate().bodyOnlyApplies,
          "…and never body-only applies the CertRB (that was the silent divergence)");
    }
  }

  @Test
  void parkFallbackSurvivesReconnect(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store1 = adversarialBase(dir.resolve("s1"));
        LsmUtxoStore store2 = adversarialBase(dir.resolve("s2"));
        LsmUtxoStore store3 = adversarialBase(dir.resolve("s3"))) {
      byte[] tx = adversarialTx(WRONG_SEED, 1_000_000, 170_000);
      AtomicLong clockNanos = new AtomicLong(0);
      long window = 60_000L;

      // The SHARED tracker — created ONCE, injected into every follow session, so its per-CertRB
      // window state outlives the park → reconnect → re-fetch loop (the correctness crux).
      LeiosParkFallbackTracker shared = new LeiosParkFallbackTracker(window, 1_024, clockNanos::get);

      // Follow session #1 (a fresh sink): first park at t=0 ⇒ PARK; the tracker records first-park.
      FreshSession s1 = freshEnforceSession(store1, tx, shared);
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> s1.sink().applyBlock(s1.certPoint(), s1.cert().block()),
          "the first park within the window PARKs and records the first-park time in the tracker");

      // RECONNECT: a brand-new follow session (fresh sink, fresh gate, fresh in-sink registry) —
      // exactly what NodeFollower.follow rebuilds after the park-throw drops the connection — but the
      // SAME shared tracker. The clock is now past the window; the SAME CertRB (identical header
      // hash) is re-presented. Because the tracker persisted the first-park time, the guard fires.
      clockNanos.set(ms(70_000));
      FreshSession s2 = freshEnforceSession(store2, tx, shared);
      int bodyOnlyBefore = s2.delegate().bodyOnlyApplies;
      String err = captureStderr(() -> s2.sink().applyBlock(s2.certPoint(), s2.cert().block()));
      assertTrue(
          err.contains("PARK → CONVERGE"),
          "the fallback must fire ACROSS a reconnect — the shared tracker persisted the first-park"
              + " time so the window is reached; got:\n" + err);
      assertEquals(
          1, s2.delegate().folds, "the certified closure folds on the reconnect fallback");
      assertEquals(
          bodyOnlyBefore,
          s2.delegate().bodyOnlyApplies,
          "…and the CertRB is never body-only applied (no wedge, and no divergence either)");

      // NEGATIVE CONTROL — the crux made explicit: a NON-shared (per-session) tracker resets the
      // first-park time on this fresh session, so at the very same late clock the window is NOT
      // reached and the CertRB PARKs again → a permanent wedge. This is precisely the failure a
      // reconnect-surviving tracker averts.
      LeiosParkFallbackTracker perSession =
          new LeiosParkFallbackTracker(window, 1_024, clockNanos::get);
      FreshSession s3 = freshEnforceSession(store3, tx, perSession);
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> s3.sink().applyBlock(s3.certPoint(), s3.cert().block()),
          "a per-session tracker resets the window each reconnect ⇒ still a wedge (why the tracker"
              + " MUST be long-lived / shared)");
    }
  }

  @Test
  void transientlyParkingCertRbNeverFallsBackBeforeWindow(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = adversarialBase(dir)) {
      byte[] tx = adversarialTx(WRONG_SEED, 1_000_000, 170_000);
      AtomicLong clockNanos = new AtomicLong(0);
      long window = 120_000L;
      LeiosParkFallbackTracker tracker = new LeiosParkFallbackTracker(window, 1_024, clockNanos::get);
      FreshSession s = freshEnforceSession(store, tx, tracker);

      // Repeated parks, all STRICTLY within the window (a transient divergence the network is still
      // resolving): each must PARK and NONE may fall back — no premature degrade to monitor.
      for (long tMs : new long[] {0, 30_000, 60_000, 119_000}) {
        clockNanos.set(ms(tMs));
        String err =
            captureStderr(
                () ->
                    assertThrows(
                        LeiosCertRbParkedException.class,
                        () -> s.sink().applyBlock(s.certPoint(), s.cert().block()),
                        "within the window a park must PARK (never a premature fallback), t=" + tMs
                            + "ms"));
        assertFalse(
            err.contains("PARK → CONVERGE"),
            "no fallback banner may appear before the window elapses, t=" + tMs + "ms; got:\n" + err);
      }
      assertEquals(0, s.delegate().folds, "no divergent closure is folded while transiently parked");
    }
  }

  // ---- park-fallback scaffolding
  // -------------------------------------------------------------------

  /** One enforce follow session over a fresh sink: its sink + delegate + the certified-EB CertRB. */
  private record FreshSession(
      EbFoldingBlockSink sink, LiveFoldSink delegate, Built cert, LedgerPoint certPoint) {}

  /**
   * Build a FRESH enforce follow session (a fresh sink + gate + in-sink announcer registry) over
   * {@code store}, wiring the shared {@code tracker}, and register the announcer RB — mirroring what
   * {@code NodeFollower.follow} rebuilds on each reconnect (a new connection, but the same long-lived
   * fold sink/tracker). The CertRB is returned un-applied so the caller drives (and re-drives) the
   * park.
   */
  private FreshSession freshEnforceSession(
      LsmUtxoStore store, byte[] tx, LeiosParkFallbackTracker tracker) {
    LiveFoldSink delegate = new LiveFoldSink(LedgerHandle.base(store));
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(delegate::live, LeiosEbValidatingGate.Mode.ENFORCE);
    Map<Long, List<byte[]>> closures = new LinkedHashMap<>();
    closures.put(ADV_ANN_SLOT, List.of(tx));
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            delegate,
            (slot, ebHash) -> Optional.ofNullable(closures.get(slot)),
            null, // registry-only parent resolution (the announcer RB registers in-sink)
            0, // no closure wait — the map already holds it
            EbFoldingBlockSink.ClosureFetcher.NONE,
            gate,
            noSettledFrontier(),
            tracker);
    Built announcer =
        v2Block(
            1,
            ADV_ANN_SLOT,
            filled(32, 0x01),
            announcement(ADV_EB_HASH, tx.length),
            false,
            null,
            List.of());
    Built cert =
        v2Block(
            2,
            ADV_CERT_SLOT,
            announcer.headerHash(),
            null,
            true,
            wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(ADV_ANN_SLOT, announcer.headerHash()), announcer.block());
    return new FreshSession(sink, delegate, cert, new LedgerPoint(ADV_CERT_SLOT, cert.headerHash()));
  }

  /** Milliseconds as nanoseconds for the fake fallback clock. */
  private static long ms(long millis) {
    return millis * 1_000_000L;
  }

  /** Run {@code body} with {@code System.err} captured, returning everything it printed. */
  private static String captureStderr(Runnable body) {
    PrintStream original = System.err;
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
      System.setErr(capture);
      body.run();
    } finally {
      System.setErr(original);
    }
    return buffer.toString(StandardCharsets.UTF_8);
  }

  // ================================================================================================
  // (4) ACCEPT SIDE over a REAL captured segment (owner-gated live residue).
  // ================================================================================================

  @Test
  @EnabledIfSystemProperty(
      named = SETTLED_SEGMENT_PROP,
      matches = ".+",
      disabledReason =
          "capturing a real settled magic-164 segment needs a live Leios node; this is"
              + " the owner-gated live residue. Supply -Dcardano.bean.leios.settledSegment=<dir> to"
              + " run.")
  void capturedSettledSegmentReplayNeverFalseParksInEnforce() {
    Path segment = Path.of(System.getProperty(SETTLED_SEGMENT_PROP));
    System.out.printf(
        "[LeiosEbEnforceSoakIT] REAL captured segment ENFORCE accept-side: %s (pin ledger=%s"
            + " wire=%s)%n",
        segment, LeiosSpecPin.LEDGER_COMMIT, LeiosSpecPin.CONSENSUS_WIRE_COMMIT);

    // A false-reject in SettledSegmentReplay is a ValidationException on strictly-validatable
    // settled
    // history — precisely what the enforce gate PARKs on. So falseRejects == 0 over the real
    // segment is
    // the enforce accept-side proof for real bytes: enforce would park none of them.
    SettledSegmentReplay.Report report = SettledSegmentReplay.replay(segment);
    System.out.printf("[LeiosEbEnforceSoakIT] %s%n", report);
    assertEquals(
        0,
        report.falseRejects(),
        "no settled/certified EB in the captured segment may be false-parked in enforce: "
            + report);
    assertTrue(
        report.certifiedEbs() > 0, "the captured segment must carry at least one certified EB");
  }

  // ---- adversarial-park scaffolding
  // --------------------------------------------------------------

  /**
   * Slots for the single-EB adversarial / realign fixtures (unique, small, > any pruning window).
   */
  private static final long ADV_ANN_SLOT = 200_100;

  private static final long ADV_CERT_SLOT = 200_102;
  private static final long REALIGN_CERT_SLOT = ADV_CERT_SLOT;
  private static final byte[] ADV_EB_HASH = filled(32, 0x0E);

  /** Drive one certified EB (announcer + CertRB) through the enforce seam over {@code store}. */
  private ParkFixture parkFixture(LsmUtxoStore store, List<byte[]> closure, LongSupplier frontier) {
    LiveFoldSink delegate = new LiveFoldSink(LedgerHandle.base(store));
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(delegate::live, LeiosEbValidatingGate.Mode.ENFORCE);
    Map<Long, List<byte[]>> closures = new LinkedHashMap<>();
    closures.put(ADV_ANN_SLOT, closure);
    EbFoldingBlockSink sink = enforceSink(delegate, closures, gate, frontier);

    Built announcer =
        v2Block(
            1,
            ADV_ANN_SLOT,
            filled(32, 0x01),
            announcement(ADV_EB_HASH, closure.get(0).length),
            false,
            null,
            List.of());
    Built cert =
        v2Block(
            2,
            ADV_CERT_SLOT,
            announcer.headerHash(),
            null,
            true,
            wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(ADV_ANN_SLOT, announcer.headerHash()), announcer.block());
    return new ParkFixture(sink, cert, delegate);
  }

  private void assertParksInEnforce(LsmUtxoStore store, byte[] tx, String what) {
    parkFixture(store, List.of(tx), noSettledFrontier()).assertParks(what);
  }

  /** A prepared certified EB whose CertRB apply is the assertion subject. */
  private record ParkFixture(EbFoldingBlockSink sink, Built cert, LiveFoldSink delegate) {
    void assertParks(String what) {
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> sink.applyBlock(new LedgerPoint(ADV_CERT_SLOT, cert.headerHash()), cert.block()),
          "enforce must PARK: " + what);
      assertEquals(0, delegate.folds, "a parked CertRB folds no closure: " + what);
    }

    void assertFoldsNotParks(String what) {
      sink.applyBlock(new LedgerPoint(ADV_CERT_SLOT, cert.headerHash()), cert.block());
      assertEquals(1, delegate.folds, "the below-frontier EB folds (no park): " + what);
    }
  }

  // ---- the live-fold delegate
  // --------------------------------------------------------------------

  /**
   * A {@link BlockSink} standing in for the production UTxO sink: it folds a certified EB's
   * obtained closure (create/spend) into a live {@link LedgerHandle}, and exposes that handle for
   * the gate's {@code liveBase} — exactly as {@code MultiForkUtxoSink#selectedHandle} does live.
   * The gate is consulted (validate) BEFORE the fold, so when EB N is validated the handle reflects
   * folds through EB N-1 (a chained EB's input already exists). Announcer / body-only applies
   * change no UTxO.
   */
  private static final class LiveFoldSink implements BlockSink {
    private final AtomicReference<LedgerHandle> live;
    int folds; // 3-arg (closure fold) call count — the production "calls3"
    int bodyOnlyApplies; // 2-arg (body-only) call count — announcers, and unobtainable closures

    LiveFoldSink(LedgerHandle base) {
      this.live = new AtomicReference<>(base);
    }

    LedgerHandle live() {
      return live.get();
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      // Announcer / body-only cert — no closure to fold, so no UTxO change (empty-bodied RBs).
      bodyOnlyApplies++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      LedgerHandle handle = live.get();
      Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
      for (byte[] txBytes : closure) {
        // Spend each input, create each output — the unvalidated create/spend the production fold
        // performs once Gate B returns FOLD (validation only GATES; it does not alter the
        // transition).
        byte[] rawBody = ConwayTx.decodeTransaction(txBytes).rawBody();
        var body = ConwayTx.decodeBody(rawBody);
        body.inputs()
            .forEach(in -> diff.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE));
        byte[] bodyId = ConwayTx.txId(rawBody);
        List<byte[]> outs = ConwayTx.rawOutputs(rawBody);
        for (int i = 0; i < outs.size(); i++) {
          diff.put(new UtxoKey(bodyId, i), new UtxoLookup.Present(outs.get(i)));
        }
      }
      if (!diff.isEmpty()) {
        live.set(handle.apply(diff, point.slot()));
      }
      folds++;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      // A real rewind: LedgerHandle layers are slot-stamped, so truncating to the rollback slot
      // undoes exactly the folds above it — what the live multi-fork sink does on a reorg.
      live.set(live.get().truncateTo(point.slot()));
      rollbacks++;
    }

    int rollbacks;

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  // ---- seam + frontier builders
  // ------------------------------------------------------------------

  /**
   * The production enforce fold seam over the by-slot closure map + the validating gate + frontier.
   */
  private static EbFoldingBlockSink enforceSink(
      LiveFoldSink delegate,
      Map<Long, List<byte[]>> closures,
      LeiosEbValidatingGate gate,
      LongSupplier durableSettledFrontier) {
    return new EbFoldingBlockSink(
        delegate,
        (slot, ebHash) -> Optional.ofNullable(closures.get(slot)),
        null, // registry-only parent resolution (the announcer RB registers in-sink)
        0, // no closure wait — the map already holds it
        EbFoldingBlockSink.ClosureFetcher.NONE,
        gate,
        durableSettledFrontier);
  }

  /** No realign skip — Gate B runs for every EB (the strictest enforce posture). */
  private static LongSupplier noSettledFrontier() {
    return () -> Long.MIN_VALUE;
  }

  /**
   * A durable settled frontier pinned at {@code slot} — a CertRB at/below it takes the #131 skip.
   */
  private static LongSupplier frontierAt(long slot) {
    return () -> slot;
  }

  // ---- tx fixtures (mirror SyntheticLeiosEbDivergenceIT / LeiosEbAdversarialSuiteTest)
  // ------------

  /** A built standalone Dijkstra tx: its wire bytes, body bytes, and the input it spends. */
  private record Tx(byte[] bytes, byte[] rawBody, byte[] inputTxId) {
    byte[] bodyId() {
      return Blake2b.hash256(rawBody);
    }
  }

  /**
   * A valid standalone tx spending {@code (inputTxId,0)} for {@code coin+fee}, one output of coin.
   */
  private static Tx chainSpend(byte[] vkey, byte[] addr, byte[] inputTxId, long coin, long fee) {
    byte[] rawBody = conwayShapedBody(inputTxId, 0, addr, coin, fee);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(SEED, vkey, Blake2b.hash256(rawBody)));
    return new Tx(tx, rawBody, inputTxId);
  }

  /**
   * An adversarial tx spending the single {@link #ADV_INPUT} for {@code coin+fee}, to our own addr.
   */
  private static byte[] adversarialTx(byte[] signingSeed, long coin, long fee) {
    return adversarialTxTo(
        signingSeed, enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED))), coin, fee);
  }

  private static byte[] adversarialTxTo(byte[] signingSeed, byte[] outAddr, long coin, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(signingSeed);
    byte[] rawBody = conwayShapedBody(ADV_INPUT, 0, outAddr, coin, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(signingSeed, vkey, Blake2b.hash256(rawBody)));
  }

  private static final byte[] ADV_INPUT = filled(32, 0xAB);

  private static byte[] laneSeed(int lane) {
    byte[] s = filled(32, 0xC0);
    s[0] = (byte) 0x5E;
    s[1] = (byte) lane;
    return s;
  }

  /**
   * A per-EB unique 32-byte hash for the announcement (so the gate memo never collapses two EBs).
   */
  private static byte[] ebHash(long ebIndex) {
    byte[] h = filled(32, 0x0E);
    h[0] = (byte) (ebIndex & 0xFF);
    h[1] = (byte) ((ebIndex >>> 8) & 0xFF);
    return h;
  }

  /**
   * A per-EB unique 32-byte prev-hash for the announcer RB (its own header hash is derived from
   * it).
   */
  private static byte[] uniquePrev(long ebIndex) {
    byte[] p = filled(32, 0xA0);
    p[0] = (byte) (ebIndex & 0xFF);
    p[1] = (byte) ((ebIndex >>> 8) & 0xFF);
    return p;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A 29-byte testnet enterprise key address (header {@code 0x60}) whose key hash is {@code b}
   * repeated: an output address the decoder can read (HC2 refuses one upstream cannot).
   */
  private static byte[] enterpriseAddress(int b) {
    byte[] address = filled(29, b);
    address[0] = 0x60;
    return address;
  }

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee}. */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * The raw CBOR of one post-alonzo output {0: addr, 1: coin} — what a settled UTxO entry holds.
   */
  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** A vkey witness set signed by {@code signingSeed} (a wrong seed yields an invalid witness). */
  private static byte[] vkeyWitnessSet(byte[] signingSeed, byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(signingSeed, bodyId))
        .toByteArray();
  }

  /** A settled store seeded with one {@code SEED_COIN}-lovelace key-locked UTxO per lane seed. */
  private static LsmUtxoStore seededStore(Path dir, byte[] addr, byte[][] seeds)
      throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    for (byte[] seed : seeds) {
      s.put(seed, 0, txOut(addr, SEED_COIN), 5);
    }
    s.flush(5);
    return s;
  }

  /**
   * A settled base with the single {@link #ADV_INPUT} live, locked by SEED's own enterprise
   * address.
   */
  private static LsmUtxoStore adversarialBase(Path dir) throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    LsmUtxoStore s = LsmUtxoStore.create(dir.resolve("adv"), BPK);
    s.put(ADV_INPUT, 0, txOut(inAddr, 1_170_000), 5);
    s.flush(5);
    return s;
  }

  /**
   * An empty settled base (the realign case: the EB's input is absent — "already spent by ahead
   * runs").
   */
  private static LsmUtxoStore emptyBase(Path dir) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.flush(5);
    return s;
  }

  /** A 29-byte enterprise testnet address: header 0x60 (key-hash payment, no stake) ‖ hash. */
  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  // ---- v2 Dijkstra block builder (inlined — integrationTest cannot see the src/test helper)
  // -------

  private record Built(byte[] block, byte[] headerHash) {}

  private static byte[] announcement(byte[] ebHash, long ebSize) {
    return new CborWriter().writeArrayHeader(2).writeBytes(ebHash).writeUInt(ebSize).toByteArray();
  }

  /**
   * A {@code leios_certificate} the block-body decoder admits — mirrors {@code
   * SyntheticLeiosBlocks.wellFormedCertificate}: {@code [signers, signature]} with a 4-byte signers
   * bitfield and the compressed point at infinity of BLS12-381 G1 as signature. One CBOR item, so
   * the block built around it is one block; fifty opaque {@code 0x77} bytes are not (two text
   * strings and two bytes over), and no node decodes a block with bytes after it.
   */
  private static byte[] wellFormedCertificate() {
    byte[] infinity = new byte[48];
    infinity[0] = (byte) 0xc0;
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(new byte[4])
        .writeBytes(infinity)
        .toByteArray();
  }

  /**
   * A v2 Dijkstra block {@code [8,[header, body]]} — mirrors {@code SyntheticLeiosBlocks.v2Block}.
   */
  private static Built v2Block(
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] announcementCbor,
      boolean certified,
      byte[] leiosCert,
      List<byte[]> bodyTxs) {
    byte[] body =
        NonSegregatedBlockBody.assemble(
            Optional.empty(), bodyTxs, Optional.ofNullable(leiosCert), Optional.empty());
    byte[] headerBody =
        BlockForge.headerBodyV2(
            blockNo,
            slot,
            prevHash,
            filled(32, 0x21),
            filled(32, 0x22),
            new BlockForge.VrfCert(filled(64, 0x23), filled(80, 0x24)),
            body.length,
            Blake2b.hash256(body),
            new OperationalCert(filled(32, 0x25), 0, 0, filled(64, 0x26)),
            12,
            0,
            certified,
            Optional.ofNullable(announcementCbor));
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(filled(448, 0x27))
            .toByteArray();
    byte[] block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(body)
            .toByteArray();
    return new Built(block, Blake2b.hash256(header));
  }
}
