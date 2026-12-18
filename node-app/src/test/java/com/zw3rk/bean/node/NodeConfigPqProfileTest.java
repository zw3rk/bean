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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.pq.PqProfile;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code --pq-profile iog|dingo} (default {@code dingo}) and {@code --pq-vrf-padding} CLI
 * parsing: defaults, explicit values, and fail-fast rejection of invalid values.
 */
final class NodeConfigPqProfileTest {

  private static NodeConfig parse(String... args) {
    return NodeConfig.parse(args, Map.of());
  }

  @Test
  void defaultsAreDingoAndZeroPadding() {
    NodeConfig cfg = parse("--network", "preview");
    assertEquals(PqProfile.DINGO, cfg.pqProfile());
    assertEquals(0, cfg.pqVrfPaddingBytes());
  }

  @Test
  void explicitIogAndPaddingParse() {
    NodeConfig cfg = parse("--network", "preview", "--pq-profile", "iog", "--pq-vrf-padding", "6000");
    assertEquals(PqProfile.IOG, cfg.pqProfile());
    assertEquals(6000, cfg.pqVrfPaddingBytes());

    NodeConfig dingo = parse("--network", "preview", "--pq-profile", "dingo");
    assertEquals(PqProfile.DINGO, dingo.pqProfile());
    assertEquals(0, dingo.pqVrfPaddingBytes());
  }

  @Test
  void invalidProfileIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> parse("--network", "preview", "--pq-profile", "blink"));
    assertThrows(
        IllegalArgumentException.class,
        () -> parse("--network", "preview", "--pq-profile", ""));
  }

  @Test
  void invalidPaddingIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> parse("--network", "preview", "--pq-vrf-padding", "-1"));
    assertThrows(
        IllegalArgumentException.class,
        () -> parse("--network", "preview", "--pq-vrf-padding", "many"));
  }
}
