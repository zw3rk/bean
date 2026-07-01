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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.index.IndexPoint;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * On-chain ranking-block certificate footprint. Cert internals are intentionally opaque until the
 * Leios CDDL is pinned.
 */
public record LeiosRbCert(
    IndexPoint point, long blockNo, Optional<byte[]> leiosCertRaw, Optional<byte[]> perasCertRaw)
    implements Comparable<LeiosRbCert> {

  public LeiosRbCert {
    Objects.requireNonNull(point, "point");
    leiosCertRaw = LeiosBytes.copyOptional(leiosCertRaw, "leiosCertRaw");
    perasCertRaw = LeiosBytes.copyOptional(perasCertRaw, "perasCertRaw");
    if (blockNo < 0) {
      throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
    }
  }

  @Override
  public Optional<byte[]> leiosCertRaw() {
    return leiosCertRaw.map(bytes -> bytes.clone());
  }

  @Override
  public Optional<byte[]> perasCertRaw() {
    return perasCertRaw.map(bytes -> bytes.clone());
  }

  public boolean hasLeiosCert() {
    return leiosCertRaw.isPresent();
  }

  public boolean hasPerasCert() {
    return perasCertRaw.isPresent();
  }

  @Override
  public int compareTo(LeiosRbCert other) {
    return point.compareTo(other.point);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosRbCert other
        && point.equals(other.point)
        && blockNo == other.blockNo
        && optionalBytesEquals(leiosCertRaw, other.leiosCertRaw)
        && optionalBytesEquals(perasCertRaw, other.perasCertRaw);
  }

  @Override
  public int hashCode() {
    int h = 31 * point.hashCode() + Long.hashCode(blockNo);
    h = 31 * h + optionalBytesHashCode(leiosCertRaw);
    return 31 * h + optionalBytesHashCode(perasCertRaw);
  }

  private static boolean optionalBytesEquals(Optional<byte[]> left, Optional<byte[]> right) {
    if (left.isEmpty() || right.isEmpty()) {
      return left.isEmpty() == right.isEmpty();
    }
    return Arrays.equals(left.get(), right.get());
  }

  private static int optionalBytesHashCode(Optional<byte[]> value) {
    return value.map(bytes -> Arrays.hashCode(bytes)).orElse(0);
  }
}
