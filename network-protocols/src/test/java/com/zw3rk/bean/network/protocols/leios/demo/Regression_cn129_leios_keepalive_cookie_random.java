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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** CN129: the Leios EB follower and offer intake open each connection with a random cookie. */
final class Regression_cn129_leios_keepalive_cookie_random {

  private static final int DRAWS = 20_000;

  /** CN129 (+): every cookie is a valid word16. */
  @Test
  void cookiesAreWord16() {
    for (int i = 0; i < DRAWS; i++) {
      int a = LeiosEbFollower.firstKeepAliveCookie();
      int b = LeiosOfferIntake.firstKeepAliveCookie();
      assertTrue(a >= 0 && a <= 0xFFFF, "EB follower cookie out of word16: " + a);
      assertTrue(b >= 0 && b <= 0xFFFF, "offer intake cookie out of word16: " + b);
    }
  }

  /**
   * CN129 (-): the old constants (0x1234, 0x1235) are gone. 20k uniform draws over 65536 values
   * hit ~17k distinct ones; a bound of 5k fails a constant or low-entropy source with certainty.
   */
  @Test
  void cookiesAreNotConstant() {
    Set<Integer> eb = new HashSet<>();
    Set<Integer> intake = new HashSet<>();
    for (int i = 0; i < DRAWS; i++) {
      eb.add(LeiosEbFollower.firstKeepAliveCookie());
      intake.add(LeiosOfferIntake.firstKeepAliveCookie());
    }
    assertTrue(eb.size() > 5_000, "EB follower cookie looks constant: " + eb.size());
    assertTrue(intake.size() > 5_000, "offer intake cookie looks constant: " + intake.size());
  }
}
