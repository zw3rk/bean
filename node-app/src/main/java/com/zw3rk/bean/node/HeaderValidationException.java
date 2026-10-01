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

import com.zw3rk.bean.crypto.Blake2b;
import java.util.HexFormat;

/**
 * A followed header failed bean's Praos header validation while the {@link HeaderMonitor} is in
 * <b>enforce</b> mode (CONS-1 / G3). Thrown so the single-peer follow loop
 * <em>halts-and-alerts</em> — refusing to adopt a header bean rejects — rather than logging and
 * continuing (monitor mode).
 *
 * <p>It is thrown only for failures that are always safe to enforce: a failed Praos {@code verify}
 * (opcert / KES / VRF, and leadership when σ is available) or an operational-cert counter violation
 * (CONS-5). The crypto-only path (σ unavailable, leadership deferred) returns sound-crypto headers
 * as accepted, so it never produces a false reject.
 */
public final class HeaderValidationException extends RuntimeException {

  private final long slot;
  private final byte[] rawHeader;

  public HeaderValidationException(long slot, byte[] rawHeader, String reason) {
    // WS64 item 1: name the cause, the kill-switch and the block (by its header hash — Blake2b-256
    // of this same rawHeader, matching BlockHeader#headerHash) in the message itself, not only in
    // the surrounding log. A header has no separate detailed WARNING line the way
    // LedgerValidator/BlockValidator rules do, and this message is what the follow loop's wedge-
    // forensics catch (NodeFollower#recordBlockRejection) and, failing that, its generic
    // reconnect-and-retry catch both see — often the only place an operator sees it.
    super(
        "[rejection] cause="
            + RejectedBlockForensics.HEADER_CAUSE
            + " block="
            + (rawHeader == null || rawHeader.length == 0
                ? "unknown"
                : HexFormat.of().formatHex(Blake2b.hash256(rawHeader)))
            + " slot="
            + slot
            + " switch="
            + BlockValidator.GENERAL_KILL_SWITCH
            + ": "
            + reason);
    this.slot = slot;
    this.rawHeader = rawHeader == null ? new byte[0] : rawHeader.clone();
  }

  /** The slot of the rejected header. */
  public long slot() {
    return slot;
  }

  /**
   * The raw Conway header bytes that failed validation (the divergence identity). NOTE: returns the
   * internal array reference, not a copy — callers must not mutate it.
   */
  public byte[] rawHeader() {
    return rawHeader;
  }
}
