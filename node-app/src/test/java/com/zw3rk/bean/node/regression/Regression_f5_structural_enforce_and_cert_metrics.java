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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertObservation;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * F5: the production fold sinks enforce upstream's {@code blockMatchesHeader} (header
 * {@code leios_certified} bit == body certificate, certificate XOR transactions) by default, and
 * the certificate verdict counters are scrapeable. The cryptographic verdict ({@code
 * certEnforce}) was flipped to ENFORCE later (owner 2026-11-14); {@code
 * Regression_f5_cert_verdict_enforced_by_default} pins that.
 */
final class Regression_f5_structural_enforce_and_cert_metrics {

  private static final String PROP = "cardano.bean.leios.cert.structural.enforce";

  private static String withProp(String value, java.util.function.Supplier<String> body) {
    String old = System.getProperty(PROP);
    try {
      if (value == null) {
        System.clearProperty(PROP);
      } else {
        System.setProperty(PROP, value);
      }
      return body.get();
    } finally {
      if (old == null) {
        System.clearProperty(PROP);
      } else {
        System.setProperty(PROP, old);
      }
    }
  }

  @Test
  void liveStructuralPostureIsOnByDefaultAndOffOnlyByExplicitFalse() {
    assertEquals("true", withProp(null, () -> "" + EbFoldingBlockSink.liveStructuralEnforce()));
    assertEquals("true", withProp("true", () -> "" + EbFoldingBlockSink.liveStructuralEnforce()));
    assertEquals("false", withProp("false", () -> "" + EbFoldingBlockSink.liveStructuralEnforce()));
  }

  @Test
  void aLiveSinkRefusesHeaderBitWithoutBodyCertificateAndNeverFoldsIt() {
    Rec rec = new Rec();
    EbFoldingBlockSink sink = liveSink(rec);
    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, true, null, List.of());
    assertThrows(
        LeiosCertValidationException.class,
        () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));
    assertTrue(rec.applied.isEmpty(), "the header bit alone is not a fold authority");
    assertEquals(1, sink.certObservation().malformedCount());
  }

  @Test
  void aLiveSinkRefusesBodyCertificateWithoutHeaderBit() {
    Rec rec = new Rec();
    EbFoldingBlockSink sink = liveSink(rec);
    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            null,
            false,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    assertThrows(
        LeiosCertValidationException.class,
        () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));
    assertTrue(rec.applied.isEmpty());
  }

  @Test
  void aLiveSinkStillAppliesAnOrdinaryBlockWithNoLeiosFields() {
    Rec rec = new Rec();
    EbFoldingBlockSink sink = liveSink(rec);
    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, false, null, List.of());
    sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block());
    assertEquals(1, rec.applied.size());
    assertEquals(0, sink.certObservation().malformedCount());
  }

  @Test
  void certVerdictCountersAreExportedAsPrometheus() {
    LeiosCertObservation obs = new LeiosCertObservation();
    obs.malformed("aa", 1L, "x");
    String text = obs.prometheus();
    for (String name :
        List.of("verified", "local_invalid", "no_committee", "malformed", "error")) {
      assertTrue(text.contains("# TYPE bean_leios_cert_" + name + "_total counter"), text);
    }
    assertTrue(text.contains("bean_leios_cert_malformed_total 1\n"), text);
    assertTrue(text.contains("bean_leios_cert_local_invalid_total 0\n"), text);
  }

  /** Wiring guard: every live fold sink in FoldSinkStage declares the structural posture. */
  @Test
  void everyLiveFoldSinkInFoldSinkStageDeclaresTheStructuralPosture() throws Exception {
    Path p = Path.of("src/main/java/com/zw3rk/bean/node/FoldSinkStage.java");
    String src = Files.readString(p);
    for (String sink : List.of("utxoFoldSink", "sigmaFoldSink", "governanceFoldSink")) {
      assertTrue(
          src.contains(
              sink + ".setCertStructuralEnforce(EbFoldingBlockSink.liveStructuralEnforce())"),
          sink + " must set the live structural posture");
    }
    assertFalse(
        src.contains("setCertStructuralEnforce(false)"), "no live sink opts out of the structure");
  }

  private static EbFoldingBlockSink liveSink(Rec rec) {
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty());
    sink.setCertStructuralEnforce(EbFoldingBlockSink.liveStructuralEnforce());
    return sink;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final class Rec implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(p -> p.slot() > point.slot());
    }
  }
}
