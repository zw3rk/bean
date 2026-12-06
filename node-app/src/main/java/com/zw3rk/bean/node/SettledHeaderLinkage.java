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

import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;

/**
 * CN68: the era-aware previous-block hash of a stored settled header, for the {@code ImmutableDb}
 * scanning open's chain-linkage check (upstream's {@code checkIfHashesLineUp}).
 *
 * <p>The store keeps the verbatim ns8 header ({@code [era, eraHeader]}). {@link
 * EraHeaderPoint#fromNs8Header} reads the previous hash for every era: Byron EBB and main blocks
 * (the {@code prevBlock} field of the 5-field Byron header) and every segwit era (the {@code
 * prev_hash} of the Praos {@code header_body}). A header that does not decode throws, which makes
 * the store refuse the open.
 */
final class SettledHeaderLinkage {

  private SettledHeaderLinkage() {}

  /**
   * The previous-block hash the header names, or {@code null} when it names none (a chain's first
   * block: nil prev_hash).
   */
  static byte[] parentHashOf(byte[] ns8Header) {
    // The slots-per-epoch argument only absolutises the Byron slot, which this check ignores.
    EraHeaderPoint point = EraHeaderPoint.fromNs8Header(ns8Header, 1L);
    return point.hasPrev() ? point.prevHash() : null;
  }
}
