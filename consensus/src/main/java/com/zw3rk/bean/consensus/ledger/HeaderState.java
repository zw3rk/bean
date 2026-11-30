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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * The selected chain's Praos header state: what {@code HeaderMonitor.ValidationState} holds today
 * ({@code lastFoldedSlot} included), promoted to a public value (X2).
 *
 * <p>Immutable by convention: {@code prevHash} is never mutated after construction, and {@code
 * opcertCounters} is an unmodifiable map. As a record over a {@code byte[]} it compares the array
 * by identity, so tests compare fields, not instances.
 *
 * @param nonces the Praos nonce set (evolving, candidate, lab, last-epoch-block nonces)
 * @param epoch the epoch the last folded header belongs to
 * @param lastFoldedSlot the slot of the last header folded into this state
 * @param prevHash the hash of the last folded header
 * @param opcertCounters the highest operational-certificate counter seen per issuer (pool id)
 * @param maxProtocolMajor the highest protocol major version seen in a header
 * @param leios the Leios predecessor announcement carried across headers
 */
public record HeaderState(
    PraosNonces nonces,
    long epoch,
    long lastFoldedSlot,
    byte[] prevHash,
    Map<String, Long> opcertCounters,
    long maxProtocolMajor,
    HeaderValidator.LeiosPredecessor leios) {

  @Override
  public boolean equals(Object o) {
    return o instanceof HeaderState h
        && epoch == h.epoch
        && lastFoldedSlot == h.lastFoldedSlot
        && maxProtocolMajor == h.maxProtocolMajor
        && Objects.equals(nonces, h.nonces)
        && Arrays.equals(prevHash, h.prevHash)
        && Objects.equals(opcertCounters, h.opcertCounters)
        && Objects.equals(leios, h.leios);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        nonces,
        epoch,
        lastFoldedSlot,
        Arrays.hashCode(prevHash),
        opcertCounters,
        maxProtocolMajor,
        leios);
  }
}
