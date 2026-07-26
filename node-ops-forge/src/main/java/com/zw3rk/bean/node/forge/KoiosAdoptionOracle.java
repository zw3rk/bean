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
 * The {@link ForgeAdoptionOracle} for the public Cardano networks (preprod / preview / mainnet),
 * backed by <a href="https://koios.rest">Koios</a>'s {@code /block_info} endpoint.
 *
 * <p>Query: {@code POST <base>/block_info}, {@code content-type: application/json}, body {@code
 * {"_block_hashes":["<forgedHash>"]}}. Koios answers with a JSON array of matched block objects.
 *
 * <ul>
 *   <li>the array carries a {@code block_height} ⇒ the block settled ⇒ {@link
 *       AdoptionStatus#ADOPTED};
 *   <li>a well-formed empty array {@code []} ⇒ Koios does not know this block ⇒ {@link
 *       AdoptionStatus#ORPHANED};
 *   <li>anything malformed / not an array is handled upstream as {@link AdoptionStatus#UNKNOWN}.
 * </ul>
 */
final class KoiosAdoptionOracle extends HttpAdoptionOracle {

  private final String base; // e.g. https://preprod.koios.rest/api/v1 (no trailing slash)

  KoiosAdoptionOracle(String base, Transport transport, int attempts, Duration backoff) {
    super(transport, attempts, backoff);
    this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
  }

  @Override
  Request buildRequest(long blockNo, String hash) {
    // block_info is queried by hash, not height; blockNo is unused (kept for the shared signature).
    String body = "{\"_block_hashes\":[\"" + hash + "\"]}";
    return Request.postJson(base + "/block_info", body);
  }

  @Override
  AdoptionStatus interpret(String body, String hash) {
    if (!JsonLite.wellFormedArray(body)) {
      return AdoptionStatus.UNKNOWN; // not the array Koios returns — do not guess
    }
    // A block_height present in the matched-block object is the ADOPTED signal (task #150).
    if (JsonLite.hasNumberField(body, "block_height")) {
      return AdoptionStatus.ADOPTED;
    }
    // A well-formed array without a block_height (typically []) is the definitive not-on-chain.
    return AdoptionStatus.ORPHANED;
  }
}
