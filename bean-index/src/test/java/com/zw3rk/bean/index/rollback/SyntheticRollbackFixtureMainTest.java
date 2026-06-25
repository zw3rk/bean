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
package com.zw3rk.bean.index.rollback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.LsmBackendFactory;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SyntheticRollbackFixtureMainTest {

  @Test
  void buildsBaseLsmAndDriverImmutableWithPostBaseForwardBlock(@TempDir Path dir)
      throws Exception {
    Path out = dir.resolve("fixture");
    Path block = txBlockFixture();

    SyntheticRollbackFixtureMain.main(
        new String[] {
          "--out-dir=" + out,
          "--block-fixture=" + block,
          "--network=preview",
          "--base-slot=1000"
        });

    Properties evidence = load(out.resolve("synthetic-rollback-fixture.properties"));
    Path lsm = Path.of(evidence.getProperty("lsmDir"));
    Path driverImmutable = Path.of(evidence.getProperty("driverImmutable"));
    assertTrue(Files.isRegularFile(lsm.resolve(LsmBackendFactory.MANIFEST)));
    assertTrue(
        Files.isRegularFile(
            lsm.resolve(LsmBackendFactory.PROJECTIONS_DIR)
                .resolve(LsmBackendFactory.PROJECTIONS_MANIFEST)));

    try (IndexBackend backend = new LsmBackendFactory().open(Map.of("--lsm-dir", lsm.toString()))) {
      assertEquals(Fixtures.point(1000, 0x5A), backend.settledTip().orElseThrow());
      assertTrue(backend.projections().complete());
    }

    BlockView fixtureView = BlockView.decode(Files.readAllBytes(block));
    try (ImmutableDb db = new ImmutableDb(driverImmutable)) {
      ImmutableDb.StoredBlock base = db.atNumber(1).orElseThrow();
      ImmutableDb.StoredBlock forward = db.atNumber(2).orElseThrow();
      assertEquals(1000, base.slotNo());
      assertEquals(fixtureView.header().slot(), forward.slotNo());
      assertEquals(
          java.util.HexFormat.of().formatHex(fixtureView.headerHash()),
          java.util.HexFormat.of().formatHex(forward.hash()));
    }
  }

  @Test
  void refusesToReuseNonEmptyOutputDirectoryWithoutForce(@TempDir Path dir) throws Exception {
    Path out = Files.createDirectory(dir.resolve("fixture"));
    Files.writeString(out.resolve("stale"), "stale");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            SyntheticRollbackFixtureMain.main(
                new String[] {
                  "--out-dir=" + out,
                  "--block-fixture=" + txBlockFixture(),
                  "--network=preview"
                }));
  }

  private static Properties load(Path file) throws Exception {
    Properties properties = new Properties();
    try (var in = Files.newInputStream(file)) {
      properties.load(in);
    }
    return properties;
  }

  private static Path txBlockFixture() {
    Path rootRelative = Path.of("node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    if (Files.isRegularFile(rootRelative)) {
      return rootRelative;
    }
    Path moduleRelative =
        Path.of("../node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    if (Files.isRegularFile(moduleRelative)) {
      return moduleRelative;
    }
    throw new IllegalStateException("missing preview-conway-block-txs.cbor fixture");
  }
}
