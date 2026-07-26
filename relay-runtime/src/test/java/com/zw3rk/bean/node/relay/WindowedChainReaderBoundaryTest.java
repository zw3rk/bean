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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.follow.FollowBlock;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Pins the relay window's storage-independent follow boundary. */
final class WindowedChainReaderBoundaryTest {

  @Test
  void fullBlockIngestUsesOnlyTheNeutralFollowBlockApi() throws Exception {
    assertBooleanMethod("addBlock", FollowBlock.class);
    assertBooleanMethod("addBlock", FollowBlock.class, String.class);
    assertBooleanMethod("reanchorTo", FollowBlock.class);

    assertTrue(
        Arrays.stream(WindowedChainReader.class.getDeclaredMethods())
            .flatMap(
                method ->
                    Stream.concat(
                        Stream.of(method.getReturnType()),
                        Arrays.stream(method.getParameterTypes())))
            .noneMatch(type -> type.getName().startsWith("com.zw3rk.bean.storage.ChainDb")),
        "WindowedChainReader must not expose retained ChainDb implementation types");
  }

  private static void assertBooleanMethod(String name, Class<?>... parameterTypes)
      throws Exception {
    Method method = WindowedChainReader.class.getMethod(name, parameterTypes);
    assertEquals(boolean.class, method.getReturnType());
  }
}
