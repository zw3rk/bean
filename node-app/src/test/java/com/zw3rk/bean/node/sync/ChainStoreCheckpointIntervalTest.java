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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Properties;
import org.junit.jupiter.api.Test;

/** The fold checkpoint interval: 100,000 blocks unless the property names another (>= 1000). */
final class ChainStoreCheckpointIntervalTest {

  private static Properties with(String value) {
    Properties p = new Properties();
    if (value != null) {
      p.setProperty("cardano.bean.sync.checkpointEveryBlocks", value);
    }
    return p;
  }

  @Test
  void defaultsToOneHundredThousand() {
    assertEquals(100_000, ChainStore.checkpointEveryBlocks(with(null)));
    assertEquals(100_000, ChainStore.checkpointEveryBlocks(with(" ")));
  }

  @Test
  void takesALowerInterval() {
    assertEquals(20_000, ChainStore.checkpointEveryBlocks(with("20000")));
  }

  @Test
  void refusesAnIntervalBelowOneThousand() {
    assertThrows(
        IllegalArgumentException.class, () -> ChainStore.checkpointEveryBlocks(with("999")));
  }
}
