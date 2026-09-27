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
package com.zw3rk.bean.node.leios;

/**
 * Thrown when an adopted Dijkstra Ranking Block violates Leios certificate consensus invariants
 * (L-CERT):
 *
 * <ul>
 *   <li>The block header declares {@code leios_certified = true}, but the block carries no
 *       certificate body segment.
 *   <li>The block header declares {@code leios_certified = false}, but the block body carries a
 *       certificate segment.
 *   <li>The block header declares {@code leios_certified = true}, but the carried certificate fails
 *       cryptographic signature or quorum threshold verification against the announcing parent RB.
 * </ul>
 *
 * <p>Unlike transient closure data-availability faults (which fold body-only), a block violating
 * certificate consensus rules is invalid and must be rejected, rolling back the chain store and
 * ledger to the common ancestor / parent.
 */
public final class LeiosCertValidationException extends RuntimeException {

  public LeiosCertValidationException(String message) {
    super(message);
  }

  public LeiosCertValidationException(String message, Throwable cause) {
    super(message, cause);
  }
}
