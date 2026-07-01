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

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Opaque Leios/Peras certificate payloads carried by a Dijkstra ranking block. The internals are
 * deliberately not parsed until the certificate CDDL is pinned.
 */
public record RbLeios(Optional<byte[]> leiosCertRaw, Optional<byte[]> perasCertRaw) {

  public RbLeios {
    leiosCertRaw = LeiosBytes.copyOptional(leiosCertRaw, "leiosCertRaw");
    perasCertRaw = LeiosBytes.copyOptional(perasCertRaw, "perasCertRaw");
  }

  public static Optional<RbLeios> fromTrailingSegments(List<byte[]> trailingSegments) {
    Objects.requireNonNull(trailingSegments, "trailingSegments");
    if (trailingSegments.isEmpty()) {
      return Optional.empty();
    }
    Optional<byte[]> leios =
        trailingSegments.size() >= 1 ? Optional.of(trailingSegments.get(0)) : Optional.empty();
    Optional<byte[]> peras =
        trailingSegments.size() >= 2 ? Optional.of(trailingSegments.get(1)) : Optional.empty();
    return Optional.of(new RbLeios(leios, peras));
  }

  @Override
  public Optional<byte[]> leiosCertRaw() {
    return leiosCertRaw.map(byte[]::clone);
  }

  @Override
  public Optional<byte[]> perasCertRaw() {
    return perasCertRaw.map(byte[]::clone);
  }
}
