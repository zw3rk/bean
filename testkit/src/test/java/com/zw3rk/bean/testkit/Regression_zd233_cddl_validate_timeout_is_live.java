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
package com.zw3rk.bean.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD233: {@code CddlSupport} read the tool's output to EOF before its timed {@code waitFor}, so the
 * timeout never fired for a hung process. (+) a quick tool returns its output and exit code. (-) a
 * tool that prints and then hangs is cut off by the timeout.
 */
final class Regression_zd233_cddl_validate_timeout_is_live {

  @Test
  @Timeout(30)
  void aQuickToolReturnsItsOutput() throws Exception {
    CddlSupport.Result r =
        CddlSupport.runBounded(List.of("sh", "-c", "echo hi"), 20, TimeUnit.SECONDS);
    assertEquals(0, r.exitCode());
    assertTrue(r.output().contains("hi"));
  }

  @Test
  @Timeout(20)
  void aHungToolIsCutOffByTheTimeout() {
    assertThrows(
        IOException.class,
        () ->
            CddlSupport.runBounded(
                List.of("sh", "-c", "echo started; exec sleep 600"), 1, TimeUnit.SECONDS));
  }
}
