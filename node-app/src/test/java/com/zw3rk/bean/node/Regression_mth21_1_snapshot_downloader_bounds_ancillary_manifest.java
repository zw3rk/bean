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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MTH21-1: {@link SnapshotDownloader#signedLedgerDir} must bound its {@code
 * ancillary_manifest.json} read at {@code maxMetadataBytes()} (like {@code
 * MithrilSnapshotVerification.verify}) instead of allocating an unbounded {@code
 * Files.readAllBytes} buffer.
 */
final class Regression_mth21_1_snapshot_downloader_bounds_ancillary_manifest {

  private static final String LIMIT_PROPERTY = "cardano.bean.mithril.verify.maxMetadataBytes";

  /** (-) A 512-byte manifest under a 256-byte ceiling is rejected before parsing. */
  @Test
  void oversizeAncillaryManifestIsRejectedAtTheByteCeiling(@TempDir Path dbRoot) throws Exception {
    String previous = System.getProperty(LIMIT_PROPERTY);
    System.setProperty(LIMIT_PROPERTY, "256");
    try {
      byte[] oversize = new byte[512];
      Arrays.fill(oversize, (byte) 'A');
      Files.write(dbRoot.resolve("ancillary_manifest.json"), oversize);
      Exception rejected =
          assertThrows(Exception.class, () -> SnapshotDownloader.signedLedgerDir(dbRoot));
      assertTrue(
          rejected.getMessage() != null
              && rejected.getMessage().contains("ancillary_manifest.json"),
          "the bounded read must fail naming ancillary_manifest.json before"
              + " AncillaryManifest.parse, got: "
              + rejected);
    } finally {
      if (previous == null) {
        System.clearProperty(LIMIT_PROPERTY);
      } else {
        System.setProperty(LIMIT_PROPERTY, previous);
      }
    }
  }

  /** (+) A valid signed layout still resolves under the default ceiling. */
  @Test
  void validSignedLayoutStillLoadsUnderTheDefaultCeiling(@TempDir Path dbRoot) throws Exception {
    Path ledger = MithrilTestLayout.write(dbRoot);
    assertEquals(
        ledger.toAbsolutePath().normalize(),
        SnapshotDownloader.signedLedgerDir(dbRoot),
        "the downloader consumes the highest signed pair under the default limit");
  }
}
