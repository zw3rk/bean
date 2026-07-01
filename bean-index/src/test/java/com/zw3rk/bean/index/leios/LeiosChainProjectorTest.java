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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.ingest.ChainEvent;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class LeiosChainProjectorTest {

  @Test
  void rollForwardStoresOpaqueRbCertFootprint() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] blockHash = filled(32, 0x11);
    byte[] leios = new byte[] {0x01, 0x02};
    byte[] peras = new byte[] {0x03};

    LeiosChainProjector.apply(
        index,
        new ChainEvent.RollForward(
            new IngestBlock(
                new IndexPoint(10, blockHash),
                7,
                List.of(),
                IngestBlock.UNKNOWN_PROTO,
                IngestBlock.UNKNOWN_PROTO,
                Optional.of(new RbLeios(Optional.of(leios), Optional.of(peras))))));

    LeiosRbCert cert = index.rbCertByBlockHash(blockHash).orElseThrow();
    assertEquals(10, cert.point().slot());
    assertEquals(7, cert.blockNo());
    assertArrayEquals(leios, cert.leiosCertRaw().orElseThrow());
    assertArrayEquals(peras, cert.perasCertRaw().orElseThrow());
  }

  @Test
  void rollbackRemovesCertRowsAfterTargetAndOriginClearsAll() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    IndexPoint p1 = new IndexPoint(10, filled(32, 0x21));
    IndexPoint p2 = new IndexPoint(20, filled(32, 0x22));
    IndexPoint p3 = new IndexPoint(20, filled(32, 0x23));

    for (IndexPoint point : List.of(p1, p2, p3)) {
      LeiosChainProjector.apply(index, rollForward(point));
    }
    LeiosChainProjector.apply(index, new ChainEvent.RollBackward(p2));

    assertEquals(List.of(p1.hash(), p2.hash()).size(), index.rbCertsInRange(0, 100).size());
    assertTrue(index.rbCertByBlockHash(p3.hash()).isEmpty());

    LeiosChainProjector.apply(index, new ChainEvent.RollBackwardToOrigin());

    assertTrue(index.rbCertsInRange(0, 100).isEmpty());
    assertEquals(0, index.stats().rbCertCount());
  }

  @Test
  void rollbackRemovesSameSlotCertRowsWhoseHashSortsBeforeTarget() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    IndexPoint before = new IndexPoint(10, filled(32, 0x20));
    IndexPoint staleLower = new IndexPoint(20, filled(32, 0x21));
    IndexPoint target = new IndexPoint(20, filled(32, 0x22));

    for (IndexPoint point : List.of(before, staleLower, target)) {
      LeiosChainProjector.apply(index, rollForward(point));
    }
    LeiosChainProjector.apply(index, new ChainEvent.RollBackward(target));

    assertEquals(2, index.rbCertsInRange(0, 100).size());
    assertTrue(index.rbCertByBlockHash(before.hash()).isPresent());
    assertTrue(index.rbCertByBlockHash(target.hash()).isPresent());
    assertTrue(index.rbCertByBlockHash(staleLower.hash()).isEmpty());
  }

  private static ChainEvent.RollForward rollForward(IndexPoint point) {
    return new ChainEvent.RollForward(
        new IngestBlock(
            point,
            point.slot(),
            List.of(),
            IngestBlock.UNKNOWN_PROTO,
            IngestBlock.UNKNOWN_PROTO,
            Optional.of(new RbLeios(Optional.of(new byte[] {0x01}), Optional.empty()))));
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
