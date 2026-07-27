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
package com.zw3rk.bean.fuzzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

final class N2cBlasterBoundaryTest {

  @Test
  void retainsOnlyTheSupportedNodeToClientSession() {
    List<String> forbidden =
        Arrays.stream(N2cBlaster.class.getDeclaredFields())
            .map(field -> field.getType().getName())
            .filter(
                name ->
                    name.startsWith("com.zw3rk.bean.network.mux.")
                        || name.startsWith("com.zw3rk.bean.network.protocols.handshake.")
                        || name.startsWith(
                            "com.zw3rk.bean.network.protocols.localtxsubmission."))
            .sorted()
            .toList();

    assertEquals(List.of(), forbidden);
  }
}
