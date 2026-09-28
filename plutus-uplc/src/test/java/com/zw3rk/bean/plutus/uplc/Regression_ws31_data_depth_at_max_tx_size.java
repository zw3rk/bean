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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A Plutus {@code Data} list nested one level per byte, up to {@code maxTxSize} (16 384). Upstream
 * {@code decodeData} has no depth counter. The walk runs on a {@code new Thread} with the JVM
 * default stack — production tasks set no {@code -Xss}.
 */
class Regression_ws31_data_depth_at_max_tx_size {

  @Test
  void validatesAMaxTxSizeNestedListOnTheProductionStack() throws Exception {
    byte[] data = new byte[16_384];
    Arrays.fill(data, 0, 16_383, (byte) 0x81);
    data[16_383] = 0x00;
    AtomicReference<Throwable> failed = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                PlutusDataValidator.validate(data);
              } catch (Throwable t) {
                failed.set(t);
              }
            });
    thread.start();
    thread.join();
    if (failed.get() != null) {
      throw new AssertionError(failed.get());
    }
    assertEquals(16_384, data.length);
  }
}
