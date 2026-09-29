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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS46 (c), the WS39 owner decision. Pulser sidecars written by a binary before WS39 carry a freeze
 * folded at major 9 and without the enacted-deposit returns and prunes, and TRUST accepted them:
 * the sidecar header had {@code FORMAT_VERSION} 1 both before and after WS39, so nothing in the
 * file could tell them apart. The sidecar now carries format 2. A format-1 sidecar is not a freeze
 * for the checkpoint, so the TRUST gate refuses it and the node fresh-folds from the snapshot.
 *
 * <p>(−) A well-formed format-1 sidecar at the checkpoint's own point is refused. (+) What this
 * binary writes is accepted.
 */
final class Regression_ws46_pre_ws39_pulser_sidecar_is_refused {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long E = 5;
  private static final Point SETTLED = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));

  @Test
  void aFormatOneSidecarIsNotAFreezeForTheCheckpoint(@TempDir Path dir) throws Exception {
    byte[] payload = payload();
    writeFormatOne(dir, SETTLED, payload);

    assertTrue(
        PulserFreezeSidecarStore.load(dir, SETTLED).isEmpty(),
        "a sidecar a pre-WS39 binary wrote does not load");
    assertFalse(
        RatifyMonitor.checkpointCarriesPulserFreeze(dir, SETTLED, EPOCHS),
        "so the TRUST gate refuses the checkpoint and the node fresh-folds");
  }

  @Test
  void theSidecarThisBinaryWritesIsAccepted(@TempDir Path dir) throws Exception {
    byte[] payload = payload();
    PulserFreezeSidecarStore.write(dir, SETTLED, payload);

    assertArrayEquals(payload, PulserFreezeSidecarStore.load(dir, SETTLED).orElseThrow());
    assertTrue(RatifyMonitor.checkpointCarriesPulserFreeze(dir, SETTLED, EPOCHS));
  }

  /** A decodable freeze for epoch {@code E}: the era-entry pulser's empty inputs. */
  private static byte[] payload() {
    Inputs none =
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, false),
            id -> 0L,
            0L);
    byte[] payload =
        PulserFreezeSidecarCodec.encode(
            E, GovState.EMPTY, none, ConwayProtocolParams.pparams(), GovRelation.ROOT);
    assertTrue(PulserFreezeSidecarCodec.decodable(payload), "fixture: the payload decodes");
    return payload;
  }

  /**
   * The sidecar exactly as {@code PulserFreezeSidecarStore} wrote it before this change: {@code
   * [magic, 1, slot, hash, payload]} followed by the SHA-256 of that body.
   */
  private static void writeFormatOne(Path dir, Point point, byte[] payload) throws Exception {
    byte[] body =
        new CborWriter()
            .writeArrayHeader(5)
            .writeText("bean-pulser-freeze")
            .writeUInt(1)
            .writeInt(point.slotNo())
            .writeBytes(point.hash())
            .writeBytes(payload)
            .toByteArray();
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
    byte[] file = Arrays.copyOf(body, body.length + digest.length);
    System.arraycopy(digest, 0, file, body.length, digest.length);
    Files.write(PulserFreezeSidecarStore.defaultPath(dir), file);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
