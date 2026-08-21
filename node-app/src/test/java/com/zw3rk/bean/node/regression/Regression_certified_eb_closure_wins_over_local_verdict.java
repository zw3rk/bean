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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertRbParkedException;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.leios.LeiosParkFallbackTracker;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>The certificate wins.</b> A CERTIFIED Leios EB closure that bean's own Gate B rejects must
 * still be APPLIED — bean must not silently rewrite the content of a block the network quorum has
 * already validated.
 *
 * <h2>What was measured</h2>
 *
 * On a live producer, <b>2,120</b> certified closures were dropped between epochs 25 and 57. 2,118
 * of them carried {@code input not found in UTxO}: a self-inflicted cascade — once one closure's
 * outputs never enter bean's UTxO, every later transaction spending them fails too. Two of the
 * dropped closures carried stake deregistrations, so bean kept a ~1.01e12 delegator the network had
 * removed from two pools, shifting bean's Leios seat indices by two and making every vote it cast
 * unusable. No bean signature ever reached chain.
 *
 * <h2>Why the certificate outranks the local verdict</h2>
 *
 * A certified EB has been validated by a network quorum, and upstream applies a certified closure
 * <b>without re-validation</b> ({@code Forker.hs:707-718}, pinned in {@link EbFoldingBlockSink}'s
 * class doc). Applying a stricter private rule at this seam does not make bean a stricter validator
 * — it makes it a <em>different ledger protocol</em>, and the divergence is definitional. bean
 * already trusts the chain's {@code is_valid} flag, signed by ONE producer, over its own phase-2
 * verdict; a quorum signature is strictly stronger evidence, yet the old code overrode it with a
 * more dangerous action (a silent content rewrite) in the DEFAULT mode.
 *
 * <p>The gate was also self-invalidating: unlike {@code BlockValidator}'s monitor, which folds and
 * reports, Gate B's verdict WAS the routing — so a reject mutated the state that produced the next
 * verdict. After the first event it measured its own damage, not the network.
 *
 * <h2>What this pins</h2>
 *
 * <ul>
 *   <li>Gate B rejects a HELD closure ⇒ its transactions are folded anyway (on the certificate's
 *       authority), the CIP-0164 reuse set is marked, and the disagreement is COUNTED and made
 *       sticky — reported, never acted on.
 *   <li>the ENFORCE park fallback degrades toward CONVERGENCE (fold on the certificate), never
 *       toward the same silent divergence two minutes later.
 *   <li>an UNOBTAINABLE closure keeps its behaviour exactly (there is nothing to fold — a genuine
 *       data-availability failure, not a disagreement) but is counted in its OWN class.
 *   <li>the agreement path is byte-for-byte unchanged.
 * </ul>
 *
 * <p>Synthetic ground truth, no oracle: the fold delegate is the <em>production</em> UTxO fold
 * ({@code UtxoBlockDiff.of(body, closure)} onto a real {@link LedgerHandle}, exactly what {@code
 * SnapshotUtxoLsm.apply} does) and the gate is the production {@link LeiosEbValidatingGate}.
 */
final class Regression_certified_eb_closure_wins_over_local_verdict {

  private static final byte[] SEED = filled(32, 0x42);

  /** Seeded in the settled base — the input bean DOES hold. */
  private static final byte[] GENESIS_TXID = filled(32, 0xAB);

  /**
   * NEVER seeded. A closure spending it is exactly the live shape: {@code input not found in UTxO}
   * because a previous certified closure bean dropped would have created it.
   */
  private static final byte[] MISSING_TXID = filled(32, 0xCD);

  private static final long START = 1_170_000;
  private static final long FEE = 170_000;

  private static final long EB_K_ANNOUNCE = 100;
  private static final long EB_K_CERT = 111;
  private static final long EB_K1_ANNOUNCE = 130;
  private static final long EB_K1_CERT = 141;

  private static final byte[] EB_K_HASH = filled(32, 0x0E);
  private static final byte[] EB_K1_HASH = filled(32, 0x1E);

  /**
   * The production UTxO fold, on a real handle: the 3-arg apply folds {@code UtxoBlockDiff.of(rb
   * body, closure)} — the SAME unvalidated diff {@code SnapshotUtxoLsm.apply} builds — so "the
   * transactions landed in the ledger" is asserted against real state, not a call counter.
   */
  private static final class LiveFold implements BlockSink {
    private LedgerHandle live;
    private final NavigableMap<Long, LedgerHandle> beforeBlock = new TreeMap<>();
    final List<List<byte[]>> folds = new ArrayList<>();
    int bodyOnly;

    LiveFold(LedgerHandle base) {
      this.live = base;
    }

    LedgerHandle live() {
      return live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      beforeBlock.put(point.slot(), live);
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      beforeBlock.put(point.slot(), live);
      folds.add(endorserBlockTxBodies);
      live =
          live.apply(
              UtxoBlockDiff.of(
                  ConwayShapedBody.of(BlockView.decode(rawBlock)), endorserBlockTxBodies),
              point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      var above = beforeBlock.tailMap(point.slot(), false);
      if (!above.isEmpty()) {
        live = above.firstEntry().getValue();
        above.clear();
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  // ---- (-) the defect: a rejected certified closure was dropped, and cascaded ----------------

  @Test
  @DisplayName("(-) a certified closure Gate B rejects is APPLIED, and the cascade never starts")
  void aRejectedCertifiedClosureIsStillApplied(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      // X spends an input bean does not hold — Gate B says BadInputsUTxO. The network certified it,
      // so the network's ledger has X#0. Y then spends X#0: valid on the network, and valid for
      // bean too IFF bean applied X. Dropping X makes Y unverifiable — the 2,118-event cascade.
      byte[] x = spend(MISSING_TXID, 0, START, FEE);
      byte[] y = spend(txId(x), 0, START - FEE, FEE);

      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink = monitorSink(fold, List.of(x), List.of(y));

      applyEbK(sink);
      applyEbK1(sink);

      assertEquals(
          2,
          fold.folds.size(),
          "both certified closures must fold — the certificate outranks bean's local verdict");
      assertArrayEquals(x, fold.folds.get(0).get(0), "EB k's rejected closure is folded verbatim");
      assertArrayEquals(y, fold.folds.get(1).get(0), "EB k+1 folds too — no cascade");
      assertEquals(2, fold.bodyOnly, "only the two announcing RBs apply body-only");

      LedgerHandle end = fold.live();
      assertTrue(present(end, txId(y), 0), "Y#0 is live — bean's UTxO matches the network's");
      assertFalse(present(end, txId(x), 0), "X#0 was spent by Y");

      // Reported, not acted on — and it must be STICKY, not a banner that scrolls past.
      LeiosClosureDivergence div = sink.closureDivergence();
      assertEquals(
          1,
          div.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "exactly one certified closure disagreed (EB k+1 validated once X had landed)");
      assertEquals(
          0,
          div.count(LeiosClosureDivergence.Kind.UNOBTAINABLE),
          "a disagreement must never be counted as a data-availability failure");
      LeiosClosureDivergence.First first =
          div.first(LeiosClosureDivergence.Kind.DISAGREEMENT).orElseThrow();
      assertEquals(EB_K_CERT, first.certifySlot(), "the sticky record names the certifying slot");
      assertEquals(shortHex(EB_K_HASH), first.ebHash(), "…and the EB it certified");
      assertTrue(
          first.reason().contains("input not found in UTxO"),
          "…and why bean disagreed: " + first.reason());
      assertTrue(
          div.statusLine().contains("folded-on-cert=1"),
          "the count rides the status line: " + div.statusLine());
    }
  }

  @Test
  @DisplayName("(-) the reuse set records a certificate-authority fold, so EB k+1 does not re-apply")
  void aCertificateAuthorityFoldMarksTheReuseSet(@TempDir Path dir) throws Exception {
    // The transactions DID land, so the CIP-0164 work-reuse set must say so. Leaving it untouched
    // (as the drop path did — nothing had landed) makes the next EB re-reference X and apply it a
    // second time: a Present written over a Tombstone resurrects an already-spent output.
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] x = spend(MISSING_TXID, 0, START, FEE);
      byte[] y = spend(txId(x), 0, START - FEE, FEE);

      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      // EB k+1 re-references X (the announce→certify gap makes overlapping closures the norm).
      EbFoldingBlockSink sink = monitorSink(fold, List.of(x), List.of(x, y));

      applyEbK(sink);
      applyEbK1(sink);

      assertEquals(2, fold.folds.size());
      assertEquals(
          1,
          fold.folds.get(1).size(),
          "X was already applied on the certificate's authority — EB k+1 must fold only Y");
      assertArrayEquals(y, fold.folds.get(1).get(0), "the un-reused reference is exactly Y");
    }
  }

  // ---- ENFORCE: the park fallback must degrade toward CONVERGENCE ---------------------------

  @Test
  @DisplayName("(-) the ENFORCE park fallback folds on the certificate, never body-only")
  void enforceParkFallbackFoldsOnTheCertificate(@TempDir Path dir) throws Exception {
    // ENFORCE parked, then degraded to a body-only fold after the window — so ENFORCE ended in the
    // same silent divergence as MONITOR, two minutes later. Its fallback must converge instead.
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] x = spend(MISSING_TXID, 0, START, FEE);
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink =
          enforceSink(fold, List.of(x), new LeiosParkFallbackTracker(0, 8, System::nanoTime));

      applyEbK(sink);

      assertEquals(1, fold.folds.size(), "the fallback folds the certified closure");
      assertArrayEquals(x, fold.folds.get(0).get(0), "…and folds it verbatim");
      assertEquals(1, fold.bodyOnly, "only the announcer applies body-only — never the CertRB");
      assertTrue(present(fold.live(), txId(x), 0), "X#0 landed: the fallback converged");
      assertEquals(
          1,
          sink.closureDivergence().count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "the fallback fold is still a recorded disagreement");
    }
  }

  @Test
  @DisplayName("(+) inside the ENFORCE window the CertRB still parks — the enforce benefit stands")
  void enforceStillParksInsideTheWindow(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] x = spend(MISSING_TXID, 0, START, FEE);
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink =
          enforceSink(
              fold, List.of(x), new LeiosParkFallbackTracker(600_000, 8, System::nanoTime));

      var announcer = announcer(EB_K_ANNOUNCE, EB_K_HASH, 1);
      sink.applyBlock(new LedgerPoint(EB_K_ANNOUNCE, announcer.headerHash()), announcer.block());
      var certRb = certRb(announcer.headerHash(), EB_K_CERT, 2);
      assertThrows(
          LeiosCertRbParkedException.class,
          () -> sink.applyBlock(new LedgerPoint(EB_K_CERT, certRb.headerHash()), certRb.block()),
          "within the first window ENFORCE still refuses the fold");
      assertEquals(0, fold.folds.size(), "nothing folded while parked");
    }
  }

  // ---- (+) the two untouched classes ---------------------------------------------------------

  @Test
  @DisplayName("(+) an UNOBTAINABLE closure keeps its behaviour: nothing to fold, body-only")
  void anUnobtainableClosureIsUnchanged(@TempDir Path dir) throws Exception {
    // A genuine data-availability failure, NOT a disagreement: the closure was never obtained, so
    // there is nothing to fold on the certificate's authority. Retry/halt/taint policy is separate
    // work; this pins that this commit did not change the fold.
    try (LsmUtxoStore store = seededBase(dir)) {
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink =
          new EbFoldingBlockSink(
              fold,
              (slot, ebHash) -> Optional.empty(),
              null,
              0,
              EbFoldingBlockSink.ClosureFetcher.NONE,
              new LeiosEbValidatingGate(fold::live, LeiosEbValidatingGate.Mode.MONITOR));

      applyEbK(sink);

      assertEquals(0, fold.folds.size(), "nothing to fold for an unobtainable closure");
      assertEquals(2, fold.bodyOnly, "announcer + BODY-ONLY cert block, exactly as before");

      LeiosClosureDivergence div = sink.closureDivergence();
      assertEquals(
          1,
          div.count(LeiosClosureDivergence.Kind.UNOBTAINABLE),
          "counted in its OWN class — conflating the two is how this stayed invisible");
      assertEquals(
          0,
          div.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "bean never disagreed with anything: it never obtained the closure");
      assertEquals(
          EB_K_CERT,
          div.first(LeiosClosureDivergence.Kind.UNOBTAINABLE).orElseThrow().certifySlot());
      assertTrue(
          div.statusLine().contains("unobtainable=1"),
          "the gap rides the status line too: " + div.statusLine());
    }
  }

  @Test
  @DisplayName("(+) the agreement path is unchanged: a valid closure folds with no divergence")
  void theAgreementPathIsUnchanged(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink = monitorSink(fold, List.of(t1), List.of());

      applyEbK(sink);

      assertEquals(1, fold.folds.size(), "a Gate-B-approved closure folds, as it always did");
      assertArrayEquals(t1, fold.folds.get(0).get(0));
      assertTrue(present(fold.live(), txId(t1), 0), "T1#0 is live");
      assertEquals(
          "eb-closure: folded-on-cert=0 unobtainable=0",
          sink.closureDivergence().statusLine(),
          "agreement records nothing at all");
    }
  }

  // ---- the record is shared, so one CertRB counts once -----------------------------------------

  @Test
  @DisplayName("(-) one CertRB seen by BOTH fold sinks counts once, not twice")
  void aSharedRecordCountsACertRbOnce(@TempDir Path dir) throws Exception {
    // Production presents every certified RB to the UTxO sink AND the σ sink, and re-presents it
    // across reconnects and reorg re-advances. A count that multiplied by the number of sinks
    // could not be compared with chain data.
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] x = spend(MISSING_TXID, 0, START, FEE);
      LeiosClosureDivergence shared = new LeiosClosureDivergence();

      LiveFold utxo = new LiveFold(LedgerHandle.base(store));
      LiveFold sigma = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink utxoSink = monitorSink(utxo, List.of(x), List.of());
      EbFoldingBlockSink sigmaSink = monitorSink(sigma, List.of(x), List.of());
      utxoSink.setClosureDivergence(shared);
      sigmaSink.setClosureDivergence(shared);

      applyEbK(utxoSink);
      applyEbK(sigmaSink);
      applyEbK(utxoSink); // a reconnect re-present of the same CertRB

      assertTrue(!utxo.folds.isEmpty(), "the UTxO sink folded on the certificate");
      assertEquals(1, sigma.folds.size(), "so did the σ sink");
      assertEquals(
          1,
          shared.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "one certifying RB, one counted event — whoever presents it, however often");
      assertTrue(
          shared.statusLine().contains("folded-on-cert=1"),
          "…and that is the number on the status line: " + shared.statusLine());
    }
  }

  // ---- the operator surface: it must ride the line that prints every cycle ---------------------

  @Test
  @DisplayName("(-) both counters ride the periodic Leios status line, not a one-shot banner")
  void theCountersRideTheLeiosStatusLine() {
    // A one-shot stderr banner inside a 4.4 GB log let 2,120 dropped closures run for 32 epochs.
    // The numbers must be on the 🌿 line the vote pulse prints every cycle.
    com.zw3rk.bean.node.leios.LeiosProducerService svc =
        com.zw3rk.bean.node.leios.LeiosProducerService.build(
                com.zw3rk.bean.node.leios.LeiosTestStake.keyed(
                    List.of(
                        new com.zw3rk.bean.consensus.leios.PoolStake(filled(28, 0xA1), 1000))),
                com.zw3rk.bean.node.leios.LeiosTestStake.operators(
                    List.of(filled(28, 0xA1))),
                List.of(filled(28, 0xA1)),
                new com.zw3rk.bean.consensus.leios.LeiosParams(
                    1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4),
                new com.zw3rk.bean.ledger.conway.Mempool(
                    java.util.Map.of(), null, -1, 1 << 20),
                new com.zw3rk.bean.network.protocols.leios.LeiosProducerStore())
            .orElseThrow();

    assertFalse(
        svc.status().contains("eb-closure:"), "nothing to report before the record is wired");

    LeiosClosureDivergence div = new LeiosClosureDivergence();
    svc.setClosureDivergence(div);
    assertTrue(
        svc.status().contains("eb-closure: folded-on-cert=0 unobtainable=0"),
        "both counters are named even at zero — a missing field reads as absent, not as zero: "
            + svc.status());

    div.record(
        LeiosClosureDivergence.Kind.DISAGREEMENT,
        new LedgerPoint(EB_K_CERT, filled(32, 0x99)),
        EB_K_HASH,
        "input not found in UTxO: aa#0");
    String line = svc.status();
    assertTrue(line.contains("folded-on-cert=1"), line);
    assertTrue(line.contains("DISAGREEMENT since slot " + EB_K_CERT), line);
    assertTrue(line.contains("input not found in UTxO"), line);
  }

  // ---- scaffolding ---------------------------------------------------------------------------

  /** The production decorator with Gate B in MONITOR over the live handle. */
  private static EbFoldingBlockSink monitorSink(
      LiveFold fold, List<byte[]> ebK, List<byte[]> ebK1) {
    return new EbFoldingBlockSink(
        fold,
        resolver(ebK, ebK1),
        null,
        0,
        EbFoldingBlockSink.ClosureFetcher.NONE,
        new LeiosEbValidatingGate(fold::live, LeiosEbValidatingGate.Mode.MONITOR));
  }

  /** The production decorator with Gate B in ENFORCE and the park→fallback guard wired. */
  private static EbFoldingBlockSink enforceSink(
      LiveFold fold, List<byte[]> ebK, LeiosParkFallbackTracker parkFallback) {
    return new EbFoldingBlockSink(
        fold,
        resolver(ebK, List.of()),
        null,
        0,
        EbFoldingBlockSink.ClosureFetcher.NONE,
        new LeiosEbValidatingGate(fold::live, LeiosEbValidatingGate.Mode.ENFORCE),
        () -> Long.MIN_VALUE,
        parkFallback);
  }

  private static EbFoldingBlockSink.ClosureResolver resolver(
      List<byte[]> ebK, List<byte[]> ebK1) {
    return (slot, ebHash) -> {
      if (slot == EB_K_ANNOUNCE && !ebK.isEmpty()) {
        return Optional.of(ebK);
      }
      if (slot == EB_K1_ANNOUNCE && !ebK1.isEmpty()) {
        return Optional.of(ebK1);
      }
      return Optional.empty();
    };
  }

  private static void applyEbK(EbFoldingBlockSink sink) {
    applyEb(sink, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH, 1);
  }

  private static void applyEbK1(EbFoldingBlockSink sink) {
    applyEb(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH, 3);
  }

  private static void applyEb(
      EbFoldingBlockSink sink, long announceSlot, long certSlot, byte[] ebHash, long blockNo) {
    var ann = announcer(announceSlot, ebHash, blockNo);
    sink.applyBlock(new LedgerPoint(announceSlot, ann.headerHash()), ann.block());
    var cert = certRb(ann.headerHash(), certSlot, blockNo + 1);
    sink.applyBlock(new LedgerPoint(certSlot, cert.headerHash()), cert.block());
  }

  private static SyntheticLeiosBlocks.Built announcer(
      long announceSlot, byte[] ebHash, long blockNo) {
    return SyntheticLeiosBlocks.v2Block(
        blockNo,
        announceSlot,
        filled(32, (int) blockNo),
        SyntheticLeiosBlocks.announcement(ebHash, 1082),
        false,
        null,
        List.of());
  }

  private static SyntheticLeiosBlocks.Built certRb(
      byte[] announcerHash, long certSlot, long blockNo) {
    return SyntheticLeiosBlocks.v2Block(
        blockNo, certSlot, announcerHash, null, true, filled(50, 0x77), List.of());
  }

  /** The 12-hex-char prefix {@link LeiosClosureDivergence} records (its own short form). */
  private static String shortHex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b).substring(0, 12);
  }

  private static boolean present(LedgerHandle h, byte[] txId, long ix) {
    return h.get(txId, ix).isPresent();
  }

  private static byte[] txId(byte[] standaloneTx) {
    return Blake2b.hash256(
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(standaloneTx).rawBody());
  }

  /** A tx spending {@code (inTxId, ix)} of {@code inCoin} back to SEED's own address, minus fee. */
  private static byte[] spend(byte[] inTxId, long ix, long inCoin, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] rawBody = conwayShapedBody(inTxId, ix, addr, inCoin - fee, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    LsmUtxoStore s = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    s.put(GENESIS_TXID, 0, txOut(addr, START), 5);
    s.flush(5);
    return s;
  }

  // ---- wire builders (mirrored from Regression_gateb_reref_across_ebs) ------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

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

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
