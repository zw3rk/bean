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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF4 (w41 batch 5), the forge half: under {@code rc-2026w41} the era decides the header shape. A
 * Dijkstra block is forged by {@code Praos2}, whose header is the ledger's 12-field {@code
 * Leios.Header} ({@code mkHeader … (Praos2HasLeios …) = mkHeaderPolyPraos …
 * extendHeaderBodyWithLeios … (LeiosCodec.mkHeader era)}, ouroboros-consensus {@code 5cc95f4c}
 * {@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:242-300});
 * a Conway block by {@code Praos}, the 10-field {@code Praos.Header} ({@code :110-115}); the era
 * mapping is {@code Shelley/HFEras.hs:81-85}. There is no format to detect and no 10-field Dijkstra
 * header to fall back to, so a {@code --leios-header-mode v1} that forces 10 fields on a Dijkstra
 * forge contradicts the generation and is refused. {@code v2} has only ever governed the Dijkstra
 * forge (a Conway forge is 10 fields in every generation), where it agrees with w41.
 *
 * <p>Up to w36 nothing changes: the detector and the override decide, as {@code
 * Regression_168_header_format_autodetect} pins.
 */
final class Regression_lf4_w41_forge_header_shape {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int DIJKSTRA_MAJOR = 12;
  private static final int CONWAY_MAJOR = 10;
  private static final byte[] NONCE = bytes(4, 32);

  @TempDir Path dir;

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  // ───────────────────────── the forge picks the shape by era under w41 ─────────────────────────

  @Test
  void aW41DijkstraForgeWritesTwelveFieldsWhateverTheDetectorSays() throws IOException {
    ForgeLoop loop = loop("auto", DIJKSTRA_MAJOR, LeiosHeaderMode.AUTO, LeiosPrototype.W42);
    assertEquals(12, fieldCount(forge(loop)), "an empty detector is not consulted under w41");
  }

  @Test
  void aNonLeiosDijkstraForgeStillFollowsTheDetector() throws IOException {
    ForgeLoop loop = loop("auto36", DIJKSTRA_MAJOR, LeiosHeaderMode.AUTO, LeiosPrototype.NONE);
    assertEquals(10, fieldCount(forge(loop)), "w36 AUTO with an empty detector forges 10");
  }

  @Test
  void aW41ConwayForgeWritesTenFieldsEvenWithV2() throws IOException {
    ForgeLoop loop = loop("conway", CONWAY_MAJOR, LeiosHeaderMode.V2, LeiosPrototype.W42);
    assertEquals(10, fieldCount(forge(loop)), "Praos.Header has exactly 10 fields");
  }

  @Test
  void aV1OverrideIsRefusedByAW41DijkstraForge() throws IOException {
    ForgeLoop loop = loop("v1", DIJKSTRA_MAJOR, LeiosHeaderMode.V1, LeiosPrototype.W42);
    IllegalStateException e = assertThrows(IllegalStateException.class, () -> forge(loop));
    assertTrue(e.getMessage().contains("--leios-header-mode v1"), e.getMessage());
  }

  @Test
  void aV1OverrideStillForcesTenFieldsWhenUnarmed() throws IOException {
    ForgeLoop loop = loop("v136", DIJKSTRA_MAJOR, LeiosHeaderMode.V1, LeiosPrototype.NONE);
    assertEquals(10, fieldCount(forge(loop)));
  }

  @Test
  void aW41ForgedDijkstraHeaderVerifiesUnderTheW41Codec() throws IOException {
    ForgeLoop loop = loop("verify", DIJKSTRA_MAJOR, LeiosHeaderMode.AUTO, LeiosPrototype.W42);
    byte[] header = forge(loop);
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
    assertTrue(
        HeaderValidator.verify(header, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), SLOTS_PER_KES_PERIOD),
        "the forged header decodes and its KES signature covers the body as written");
  }

  // ─────────────────────────────── the boot check of the override ───────────────────────────────

  @Test
  void theBootRefusesV1UnderW41() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> LeiosHeaderMode.V1.requireConsistentWith(LeiosPrototype.W42));
    assertTrue(e.getMessage().contains("--leios-header-mode v1"), e.getMessage());
  }

  @Test
  void theBootAcceptsEveryOtherCombination() {
    for (LeiosPrototype g : LeiosPrototype.values()) {
      for (LeiosHeaderMode m : LeiosHeaderMode.values()) {
        if (g.atLeast(LeiosPrototype.W42) && m == LeiosHeaderMode.V1) {
          continue;
        }
        assertDoesNotThrow(() -> m.requireConsistentWith(g), m + " under " + g);
      }
    }
  }

  // ──────────────────────────────────────────── helpers ─────────────────────────────────────────

  private ForgeLoop loop(String name, int major, LeiosHeaderMode mode, LeiosPrototype generation)
      throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve(name)), 2160);
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            Ed25519.derivePublicKey(coldSecret),
            opcert,
            kes,
            SLOTS_PER_KES_PERIOD,
            major,
            0);
    loop.setLeiosHeaderMode(mode);
    loop.setLeiosHeaderAutoVerdict(new LeiosHeaderFormatDetector()::shouldForgeV2);
    loop.setLeiosPrototype(generation);
    return loop;
  }

  /** Forge slot 100 (f = σ = 1 leads every slot) and return the header. */
  private static byte[] forge(ForgeLoop loop) {
    return loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow().header();
  }

  private static int fieldCount(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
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
}
