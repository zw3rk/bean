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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS44 / WS57 (Supervisor addendum): WS44 fixed a fee-pot under-credit (the collateral recorder
 * skipped a block's fee return under a condition the checkpointed freeze's fee/treasury accounting
 * carries forward). A pulser sidecar written by a pre-WS44 binary bakes that under-credit into the
 * freeze a TRUST resume restores. {@code PulserFreezeSidecarStore.FORMAT_VERSION} bumps to 4 (from
 * WS48's 3) so such a sidecar is refused, the same in-band marker WS46 (format 2) and WS48 (format
 * 3) used for their own fold-affecting fixes. Production nodes upgrade from format-1 sidecars
 * (refused since WS46), so this costs production no extra refold; it protects only a dev/soak box
 * that ran an intermediate build between WS48 and WS44.
 */
final class Regression_ws57_l0_sidecar_format4_refuses_format3 {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  @Test
  void aFormatThreeSidecarIsRefused(@TempDir Path dir) throws Exception {
    Point point = Point.at(EPOCHS.firstSlotOf(5) + 10, filled(32, 5));
    writeFormatThree(dir, point, new byte[] {1, 2, 3});

    assertTrue(
        PulserFreezeSidecarStore.load(dir, point).isEmpty(),
        "a format-3 (pre-WS44) sidecar must not load: its fee/treasury accounting predates the"
            + " collateral-fee fix");
    assertTrue(PulserFreezeSidecarStore.loadCommitteeHotKeys(dir, point).isEmpty());
    assertFalse(
        RatifyMonitor.checkpointCarriesPulserFreeze(dir, point, EPOCHS),
        "the TRUST gate must see no usable freeze in a format-3 sidecar");
  }

  /**
   * The sidecar exactly as {@code PulserFreezeSidecarStore} wrote it before WS57 (WS48's format 3):
   * {@code [magic, 3, slot, hash, payload]} followed by the SHA-256 of that body.
   */
  private static void writeFormatThree(Path dir, Point point, byte[] payload) throws Exception {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(5)
            .writeText("bean-pulser-freeze")
            .writeUInt(3)
            .writeInt(point.slotNo())
            .writeBytes(point.hash())
            .writeBytes(payload);
    byte[] body = w.toByteArray();
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
    byte[] file = Arrays.copyOf(body, body.length + digest.length);
    System.arraycopy(digest, 0, file, body.length, digest.length);
    Files.createDirectories(dir);
    Files.write(PulserFreezeSidecarStore.defaultPath(dir), file);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
