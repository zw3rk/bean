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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression #168 / LX2 — bean AUTO-DETECTS the Dijkstra {@code header_body} format (10 vs 12
 * field) from the headers it adopts into its canonical chain and auto-switches its own forge, so
 * the upstream 10→12-field transition (cardano-ledger #5889 + ouroboros-consensus #2102, wired in
 * #167 / LX1) needs NO operator flag flip or redeploy.
 *
 * <p>Pins the auto-switch contract:
 *
 * <ul>
 *   <li>(a) the detector flips to v2 ONLY after {@code K} consecutive canonical 12-field adopts —
 *       not on one, and a single 10-field inside the window keeps it v1 (hysteresis / anti-flap);
 *   <li>(b) below the threshold (fewer than {@code K} adopts, or not all 12-field) ⇒ v1;
 *   <li>(c) an {@code AUTO}-mode forge emits the detector's currently-detected format;
 *   <li>(d) {@code --leios-header-mode v1|v2} force-override the detector;
 *   <li>(e) the TRANSITION: an adopted sequence {@code 10,10,10,12,12,…} switches the forge 10→12
 *       at exactly the {@code K}-th consecutive 12-field adopt;
 *   <li>(f) cold start / no adopts ⇒ v1 — the deploy-safe default.
 * </ul>
 */
final class Regression_168_header_format_autodetect {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final int DIJKSTRA_MAJOR = 12; // Era.DIJKSTRA selects the arm-8 Leios forge path
  private static final byte[] NONCE = bytes(4, 32);

  // ---- (f) cold start ⇒ v1 --------------------------------------------------------------------

  @Test
  void coldStartWithNoAdoptsForgesV1() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector();
    assertFalse(det.shouldForgeV2(), "a detector with no adopts is conservatively v1");
  }

  // ---- the detector's INPUT: BlockHeader reports the Leios extension of an adopted header -------

  @Test
  void blockHeaderReportsTheLeiosExtensionOfAdoptedHeaders() throws IOException {
    // Positive — the real 12-field Dijkstra ns8 header (o-consensus #2102 golden): the follow path
    // decodes it to a BlockHeader and the detector reads hasLeiosHeaderExtension() == true.
    BlockHeader h12 = BlockHeader.decode(fixture("/leios/header-dijkstra-12field-ns8.cbor"));
    assertTrue(h12.isDijkstra());
    assertTrue(h12.hasLeiosHeaderExtension(), "a 12-field Dijkstra header IS a 12-field adopt");

    // Negative — the live Musashi rb-81117 10-field header, ns8-wrapped as the follow path sees it.
    byte[] ns8_10 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.telescopeIndex())
            .writeEncoded(fixture("/leios/header-dijkstra-10field.cbor"))
            .toByteArray();
    BlockHeader h10 = BlockHeader.decode(ns8_10);
    assertTrue(h10.isDijkstra());
    assertFalse(
        h10.hasLeiosHeaderExtension(), "a 10-field Dijkstra header is NOT a 12-field adopt");
  }

  // ---- (a) flips to v2 ONLY after K consecutive 12-field adopts -------------------------------

  @Test
  void flipsToV2OnlyAfterKConsecutive12FieldAdopts() {
    int k = LeiosHeaderFormatDetector.DEFAULT_CONFIRMATION_WINDOW; // 3
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(k);

    // One 12-field adopt is not enough (K > 1).
    det.observe(true);
    assertFalse(det.shouldForgeV2(), "one 12-field adopt must not flip (K=" + k + ")");
    for (int i = 1; i < k; i++) {
      det.observe(true);
    }
    assertTrue(det.shouldForgeV2(), "K consecutive 12-field adopts flip to v2");

    // A single 10-field straggler inside the window drops it straight back to v1 (conservative).
    det.observe(false);
    assertFalse(det.shouldForgeV2(), "a 10-field adopt inside the window keeps/returns v1");
    // …and it takes another full K consecutive 12-field adopts to re-confirm v2 (no flapping).
    for (int i = 0; i < k - 1; i++) {
      det.observe(true);
      assertFalse(det.shouldForgeV2(), "still short of K consecutive 12-field after the straggler");
    }
    det.observe(true);
    assertTrue(det.shouldForgeV2(), "re-confirmed after K more consecutive 12-field adopts");
  }

  // ---- (b) below threshold ⇒ v1 --------------------------------------------------------------

  @Test
  void belowThresholdIsV1() {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(4);
    // A mix that never reaches 4 consecutive 12-field: 12,10,12,12,12 — the last run is only 3.
    det.observe(true);
    det.observe(false);
    det.observe(true);
    det.observe(true);
    det.observe(true);
    assertFalse(det.shouldForgeV2(), "only 3 consecutive 12-field with K=4 ⇒ still v1");
    det.observe(true); // now 4 consecutive
    assertTrue(det.shouldForgeV2(), "the 4th consecutive 12-field reaches K=4 ⇒ v2");
  }

  @Test
  void rejectsANonsensicalWindow() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosHeaderFormatDetector(0));
    assertThrows(IllegalArgumentException.class, () -> new LeiosHeaderFormatDetector(63));
  }

  // ---- (c) an AUTO forge emits the detected format -------------------------------------------

  @Test
  void autoForgeEmitsTheDetectedFormat(@TempDir Path dir) throws IOException {
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(); // K=3

    // No adopts yet ⇒ AUTO resolves v1 ⇒ 10-field forge.
    assertEquals(
        10, autoForgeFieldCount(dir.resolve("a"), det), "AUTO with an empty detector forges 10");

    // Feed K consecutive canonical 12-field adopts; the NEXT forge auto-switches to 12-field.
    det.observe(true);
    det.observe(true);
    det.observe(true);
    assertTrue(det.shouldForgeV2());
    assertEquals(
        12,
        autoForgeFieldCount(dir.resolve("b"), det),
        "AUTO forges 12 once the detector confirms");
  }

  // ---- (d) --leios-header-mode v1|v2 force-override the detector ------------------------------

  @Test
  void modeV1AndV2ForceOverrideTheDetector(@TempDir Path dir) throws IOException {
    // V2 forces 12-field even though the detector says v1 (no adopts).
    LeiosHeaderFormatDetector detA = new LeiosHeaderFormatDetector();
    ForgeLoop v2 = dijkstraAutoLoop(dir.resolve("v2"), detA);
    v2.setLeiosHeaderMode(LeiosHeaderMode.V2);
    assertFalse(detA.shouldForgeV2());
    assertEquals(12, fieldCountOf(v2), "mode V2 forces 12-field regardless of the detector");

    // V1 forces 10-field even though the detector says v2 (K consecutive 12-field adopts).
    LeiosHeaderFormatDetector detB = new LeiosHeaderFormatDetector();
    detB.observe(true);
    detB.observe(true);
    detB.observe(true);
    assertTrue(detB.shouldForgeV2());
    ForgeLoop v1 = dijkstraAutoLoop(dir.resolve("v1"), detB);
    v1.setLeiosHeaderMode(LeiosHeaderMode.V1);
    assertEquals(10, fieldCountOf(v1), "mode V1 forces 10-field regardless of the detector");
  }

  @Test
  void modeParsesTheCliTokens() {
    assertEquals(LeiosHeaderMode.AUTO, LeiosHeaderMode.parse(null));
    assertEquals(LeiosHeaderMode.AUTO, LeiosHeaderMode.parse("  "));
    assertEquals(LeiosHeaderMode.AUTO, LeiosHeaderMode.parse("AUTO"));
    assertEquals(LeiosHeaderMode.V1, LeiosHeaderMode.parse("v1"));
    assertEquals(LeiosHeaderMode.V2, LeiosHeaderMode.parse("V2"));
    assertThrows(IllegalArgumentException.class, () -> LeiosHeaderMode.parse("v3"));
  }

  // ---- (e) the transition: forge switches 10→12 at the K-th 12-field adopt --------------------

  @Test
  void transitionSwitchesForgeAtTheKthTwelveFieldAdopt(@TempDir Path dir) throws IOException {
    int k = LeiosHeaderFormatDetector.DEFAULT_CONFIRMATION_WINDOW; // 3
    LeiosHeaderFormatDetector det = new LeiosHeaderFormatDetector(k);

    // Pre-transition 10-field adopts: the forge stays 10-field.
    det.observe(false);
    det.observe(false);
    det.observe(false);
    assertEquals(
        10, autoForgeFieldCount(dir.resolve("pre"), det), "10-field adopts keep the forge 10");

    // The network starts sending 12-field. The forge must remain 10-field until the K-th one.
    for (int i = 1; i < k; i++) {
      det.observe(true);
      assertEquals(
          10,
          autoForgeFieldCount(dir.resolve("t" + i), det),
          "forge stays 10-field after only " + i + " of " + k + " 12-field adopts");
    }
    det.observe(true); // the K-th consecutive 12-field adopt
    assertEquals(
        12,
        autoForgeFieldCount(dir.resolve("switch"), det),
        "forge switches to 12-field at the K-th 12-field adopt");
  }

  // ---- back-compat: setLeiosHeaderV2 maps onto the mode ---------------------------------------

  @Test
  void legacySetLeiosHeaderV2StillWorks(@TempDir Path dir) throws IOException {
    // true ⇒ V2 (force 12-field).
    ForgeLoop on = dijkstraAutoLoop(dir.resolve("on"), new LeiosHeaderFormatDetector());
    on.setLeiosHeaderV2(true);
    assertEquals(12, fieldCountOf(on), "legacy setLeiosHeaderV2(true) forces 12-field");

    // false ⇒ AUTO ⇒ 10-field with an empty detector (deploy-safe, unchanged from the LX1 default).
    ForgeLoop off = dijkstraAutoLoop(dir.resolve("off"), new LeiosHeaderFormatDetector());
    off.setLeiosHeaderV2(false);
    assertEquals(10, fieldCountOf(off), "legacy setLeiosHeaderV2(false) forges 10-field (AUTO)");
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** A Dijkstra (protocol major 12) forge loop in AUTO mode driven by {@code det}. */
  private static ForgeLoop dijkstraAutoLoop(Path dir, LeiosHeaderFormatDetector det)
      throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.AUTO);
    loop.setLeiosHeaderAutoVerdict(det::shouldForgeV2);
    return loop;
  }

  /** Build a fresh AUTO loop at {@code dir}, forge once, and return its header_body field count. */
  private static int autoForgeFieldCount(Path dir, LeiosHeaderFormatDetector det)
      throws IOException {
    return fieldCountOf(dijkstraAutoLoop(dir, det));
  }

  /**
   * Forge slot 100 (f = σ = 1 ⇒ leads every slot) once into {@code loop}'s (fresh) chain and return
   * the {@code header_body} field count (10 or 12) of the forged header.
   */
  private static int fieldCountOf(ForgeLoop loop) {
    ForgeLoop.Forged forged =
        loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    CborReader r = new CborReader(MemorySegment.ofArray(forged.header()));
    r.readArrayHeader(); // [header_body, kes_signature]
    byte[] headerBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return (int) new CborReader(MemorySegment.ofArray(headerBody)).readArrayHeader();
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = Regression_168_header_format_autodetect.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + path + " not found");
      }
      return in.readAllBytes();
    }
  }
}
