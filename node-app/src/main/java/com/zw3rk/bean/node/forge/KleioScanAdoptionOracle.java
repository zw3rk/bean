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
package com.zw3rk.bean.node.forge;

import java.time.Duration;

/**
 * The {@link ForgeAdoptionOracle} for the magic-164 Leios testnet (Musashi), backed by <a
 * href="https://kleioscan.com">KleioScan</a>'s canonical-block-by-height endpoint.
 *
 * <p>Query: {@code GET <base>/api/leios/blocks/<blockNo>}, returning the block KleioScan considers
 * canonical <em>at that height</em>. The verdict is a hash comparison:
 *
 * <ul>
 *   <li>the canonical block's {@code hash} equals our forged hash ⇒ our block <b>landed</b> ⇒
 *       {@link AdoptionStatus#ADOPTED};
 *   <li>a well-formed canonical block whose {@code hash} differs ⇒ the network built a different
 *       block at that height ⇒ {@link AdoptionStatus#ORPHANED};
 *   <li>a missing / malformed response (404 no-block-yet, non-JSON) is handled upstream as {@link
 *       AdoptionStatus#UNKNOWN} — never a false orphan.
 * </ul>
 */
final class KleioScanAdoptionOracle extends HttpAdoptionOracle {

  private final String base; // e.g. https://kleioscan.com (no trailing slash)

  KleioScanAdoptionOracle(String base, Transport transport, int attempts, Duration backoff) {
    super(transport, attempts, backoff);
    this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
  }

  @Override
  Request buildRequest(long blockNo, String hash) {
    return Request.get(base + "/api/leios/blocks/" + blockNo);
  }

  @Override
  AdoptionStatus interpret(String body, String hash) {
    if (!JsonLite.wellFormedObjectOrArray(body)) {
      return AdoptionStatus.UNKNOWN; // not the JSON KleioScan returns — do not guess
    }
    // The canonical block at this height carries exactly one hash; a match means we landed it.
    if (JsonLite.hasStringField(body, "hash", hash)) {
      return AdoptionStatus.ADOPTED;
    }
    // Well-formed canonical block, different hash: the network chose another block ⇒ orphaned.
    return AdoptionStatus.ORPHANED;
  }
}
