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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The CSD timing guard over a real {@link ChainDb}: epochs are 100 slots, block {@code n} sits in
 * slot {@code 10 n}, so epoch 1 starts at slot 100 and its first block is block 10.
 */
final class CsdBoundaryGuardTest {

  private static final EpochSchedule SCHEDULE = EpochSchedule.fromGenesis(100);

  @TempDir Path dir;

  private static byte[] hash(long n) {
    byte[] h = new byte[32];
    h[0] = (byte) n;
    h[1] = (byte) (n >> 8);
    h[31] = 1;
    return h;
  }

  private ChainDb chainUpTo(long lastBlock) throws IOException {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("imm")), 2000);
    byte[] prev = new byte[0];
    for (long n = 0; n <= lastBlock; n++) {
      byte[] h = hash(n);
      assertTrue(
          db.addBlock(new ChainDb.Block(n, 10 * n, h, prev, new byte[] {1}, new byte[] {2})));
      prev = h;
    }
    return db;
  }

  @Test
  void waitsUntilTheTipIsFiveBlocksPastTheFirstBlockOfTheNewEpoch() throws IOException {
    // First block of epoch 1 is block 10: the guard opens at tip 15, not at 14.
    try (ChainDb at14 = chainUpTo(14)) {
      assertFalse(
          new CsdBoundaryGuard(at14, SCHEDULE, 5).test(1), "tip 14 is only 4 past block 10");
    }
  }

  @Test
  void opensExactlyFiveBlocksPastTheFirstBlock() throws IOException {
    try (ChainDb at15 = chainUpTo(15)) {
      assertTrue(new CsdBoundaryGuard(at15, SCHEDULE, 5).test(1), "tip 15 is 5 past block 10");
    }
  }

  @Test
  void theDistanceIsConfigurable() throws IOException {
    try (ChainDb at10 = chainUpTo(10)) {
      assertTrue(new CsdBoundaryGuard(at10, SCHEDULE, 0).test(1));
      assertFalse(new CsdBoundaryGuard(at10, SCHEDULE, 1).test(1));
    }
  }

  @Test
  void anEmptyOrTooShortChainIsNeverSettled() throws IOException {
    try (ChainDb empty = new ChainDb(new ImmutableDb(dir.resolve("empty")), 2000)) {
      assertFalse(new CsdBoundaryGuard(empty, SCHEDULE, 5).test(1));
    }
    try (ChainDb shortChain = chainUpTo(3)) {
      assertFalse(new CsdBoundaryGuard(shortChain, SCHEDULE, 5).test(0));
    }
  }

  @Test
  void anEpochTheChainAlreadyLeftIsSettled() throws IOException {
    try (ChainDb at30 = chainUpTo(30)) {
      assertTrue(new CsdBoundaryGuard(at30, SCHEDULE, 5).test(1));
      assertFalse(new CsdBoundaryGuard(at30, SCHEDULE, 5).test(3), "epoch 3 has not started");
    }
  }

  @Test
  void thePropertyParsesToTheDefaultWhenAbsentOrInvalid() {
    assertEquals(5, CsdBoundaryGuard.minBlocksFromProperty(null));
    assertEquals(5, CsdBoundaryGuard.minBlocksFromProperty("junk"));
    assertEquals(5, CsdBoundaryGuard.minBlocksFromProperty("-2"));
    assertEquals(9, CsdBoundaryGuard.minBlocksFromProperty(" 9 "));
    assertEquals(0, CsdBoundaryGuard.minBlocksFromProperty("0"));
    assertThrows(IllegalArgumentException.class, () -> new CsdBoundaryGuard(null, SCHEDULE, -1));
  }
}
