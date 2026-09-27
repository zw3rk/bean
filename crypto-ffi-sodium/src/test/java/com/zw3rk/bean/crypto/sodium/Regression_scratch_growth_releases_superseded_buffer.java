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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * C-SCRATCH (2026-09-18 review, Low): the platform-thread scratch of the libsodium Blake2b and
 * Ed25519 backends grew its input buffer with {@code arena.allocate(...)} on the ONE automatic
 * arena it holds for the thread's whole life. An automatic arena frees its segments only together,
 * when the arena itself is unreachable, so every superseded buffer stayed allocated as long as the
 * thread lived.
 *
 * <p>The fix gives each grown buffer its own automatic arena. The invariant is structural and
 * exact: a superseded buffer must not share a scope with anything the scratch still holds, so
 * dropping it makes its native memory reclaimable. (Native RSS is not asserted: it is GC-timed and
 * flaky.)
 */
final class Regression_scratch_growth_releases_superseded_buffer {

  @Test
  @DisplayName("(+) Blake2b: a grown input buffer does not pin the one it replaced")
  void blake2bGrowthDoesNotRetainTheSupersededBuffer() {
    SodiumBlake2b.Scratch s = new SodiumBlake2b.Scratch();
    MemorySegment before = s.input(16);
    MemorySegment after = s.input(64 * 1024);

    assertNotSame(before, after, "the input grew");
    assertNotEquals(
        before.scope(), after.scope(), "superseded input shares the live input's arena");
    assertNotEquals(before.scope(), s.out.scope(), "superseded input shares the output's arena");
  }

  @Test
  @DisplayName("(+) Ed25519: a grown message buffer does not pin the one it replaced")
  void ed25519GrowthDoesNotRetainTheSupersededBuffer() {
    SodiumEd25519.Scratch s = new SodiumEd25519.Scratch();
    MemorySegment before = s.message(16);
    MemorySegment after = s.message(64 * 1024);

    assertNotSame(before, after, "the message buffer grew");
    assertNotEquals(
        before.scope(), after.scope(), "superseded message shares the live message's arena");
    assertNotEquals(before.scope(), s.sig.scope(), "superseded message shares the sig's arena");
    assertNotEquals(before.scope(), s.pk.scope(), "superseded message shares the pk's arena");
  }
}
