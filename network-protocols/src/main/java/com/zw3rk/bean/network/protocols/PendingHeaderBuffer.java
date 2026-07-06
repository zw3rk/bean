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
package com.zw3rk.bean.network.protocols;

import java.util.Arrays;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Skeleton (task #169 / Lat-1). Real implementation follows the failing-test commit.
 */
public final class PendingHeaderBuffer {

  public void publish(byte[] parentHash, long slot, byte[] hash, byte[] header, byte[] block) {
    // skeleton: no-op
  }

  public Optional<ChainReader.ServedHeader> headerAfter(Point cursor) {
    return Optional.empty();
  }

  public Optional<byte[]> blockAt(Point point) {
    return Optional.empty();
  }

  public void retractIfAbsent(Predicate<byte[]> absentFromChain) {
    // skeleton: no-op
  }

  public Optional<Point> pendingPoint() {
    return Optional.empty();
  }

  @SuppressWarnings("unused")
  private static boolean sameHash(byte[] a, byte[] b) {
    return Arrays.equals(a, b);
  }
}
