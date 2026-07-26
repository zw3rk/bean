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
 * <p>Query: {@code GET <base>/api/<network>/blocks/<blockNo>}, returning the block KleioScan
 * considers canonical <em>at that height</em>. The network path segment is a constructor parameter
 * because KleioScan has renamed it once already (the testnet respin renamed {@code leios} →
 * {@code musashi}; the old path 404s with {@code {"error":"unknown_network"}}, which silently left
 * every leios forge verdict UNKNOWN — WP13). KleioScan also serves {@code GET
 * <base>/api/<network>/tip} ({@code block_no}/{@code slot_no}/{@code hash}), which a future
 * settle-window refinement could consult before querying by height; not used here.
 *
 * <p>The verdict is a hash comparison:
 *
 * <ul>
 *   <li>the canonical block's {@code hash} equals our forged hash ⇒ our block <b>landed</b> ⇒
 *       {@link AdoptionStatus#ADOPTED};
 *   <li>a canonical block (a body carrying a {@code hash}) whose hash differs ⇒ the network built
 *       a different block at that height ⇒ {@link AdoptionStatus#ORPHANED};
 *   <li>anything else — a missing / malformed response (404 no-block-yet, non-JSON) handled
 *       upstream, or a well-formed body WITHOUT a canonical {@code hash} (the API's error shapes:
 *       {@code {"error":"unknown_network"}}, {@code {"error":"not_found"}}) — is {@link
 *       AdoptionStatus#UNKNOWN}, never a false orphan.
 * </ul>
 */
final class KleioScanAdoptionOracle extends HttpAdoptionOracle {

  private final String base; // e.g. https://kleioscan.com (no trailing slash)
  private final String networkPath; // the API network id, e.g. "musashi" (renamed once already)

  KleioScanAdoptionOracle(
      String base, String networkPath, Transport transport, int attempts, Duration backoff) {
    super(transport, attempts, backoff);
    this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    this.networkPath = networkPath;
  }

  @Override
  Request buildRequest(long blockNo, String hash) {
    return Request.get(base + "/api/" + networkPath + "/blocks/" + blockNo);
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
    // Only a body that IS a canonical block (it carries a hash) is an authoritative "the network
    // chose another block" verdict. A hash-less body — {"error":"unknown_network"} on a renamed
    // network id, {"error":"not_found"} for a by-height miss — is non-terminal (WP13).
    if (JsonLite.hasStringKey(body, "hash")) {
      return AdoptionStatus.ORPHANED;
    }
    return AdoptionStatus.UNKNOWN;
  }
}
