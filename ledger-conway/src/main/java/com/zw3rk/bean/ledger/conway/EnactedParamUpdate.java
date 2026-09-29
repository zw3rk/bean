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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.OptionalLong;

/**
 * WS58: the fields of one enacted {@code protocol_param_update} map that σ ({@link LedgerState})
 * keeps itself, each absent unless the update sets it.
 *
 * <p>Keys follow the Conway CDDL (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/cddl/data/conway.cddl:661-692}): {@code 29} is {@code govActionLifetime}, an
 * {@code epoch_interval}. Every other key is skipped. An enacted update has already passed the
 * proposal decoder and RATIFY, so a map this cannot read is reported to the caller, which keeps the
 * values it has.
 *
 * @param govActionLifetime update key 29
 */
public record EnactedParamUpdate(OptionalLong govActionLifetime) {

  /** CDDL key 29: {@code epoch_interval ; governance action validity period}. */
  static final int GOV_ACTION_LIFETIME_KEY = 29;

  /**
   * Read the σ fields of {@code protocolParamUpdate}.
   *
   * @throws RuntimeException when the map does not decode
   */
  public static EnactedParamUpdate decode(byte[] protocolParamUpdate) {
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    OptionalLong lifetime = OptionalLong.empty();
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == GOV_ACTION_LIFETIME_KEY) {
        lifetime = OptionalLong.of(r.readUInt());
      } else {
        r.skipValue();
      }
    }
    return new EnactedParamUpdate(lifetime);
  }
}
