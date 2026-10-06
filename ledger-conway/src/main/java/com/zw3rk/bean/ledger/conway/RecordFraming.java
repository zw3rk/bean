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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;

/**
 * Closing a record-sum whose arity depends on its tag, in either spelling.
 *
 * <p>cardano-ledger reads every fixed-arity record and record-sum ({@code decodeRecordNamed},
 * {@code decodeRecordSum}, {@code Summands}) through {@code decodeListLikeT} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:644-699} at {@code
 * a8202cd7f3} and at {@code d93c6546}): a definite header must match the arity ({@code matchSize}),
 * an indefinite one must be closed by the break right after the fields ({@code decodeBreakOr}, else
 * "Excess terms in array"). A decoder that discards the header and reads the fields leaves the
 * break of an indefinite array in the stream. A fixed-arity record uses {@link
 * com.zw3rk.bean.cbor.StrictCborReader#readRecordHeader}/{@code readRecordEnd}; a record-sum
 * reads the header itself and closes it here.
 */
final class RecordFraming {

  private RecordFraming() {}

  /**
   * Close a record whose header declared {@code declared} elements ({@code -1}: indefinite) after
   * {@code read} elements were consumed. Indefinite: the break must follow at once. Definite: the
   * remaining elements are skipped, which is the leniency bean's validating decoders already had
   * for an over-long definite array.
   */
  static void end(CborReader r, long declared, long read) {
    if (declared < 0) {
      if (!r.tryReadBreak()) {
        throw new CborException("excess terms in an indefinite-length record");
      }
      return;
    }
    skipRest(r, declared, read);
  }

  /**
   * Skip what is left of the record: the remaining definite elements, or everything up to and
   * including the break of an indefinite one. For the tolerant fold readers and for an unknown
   * variant, which must stay aligned whatever follows.
   */
  static void skipRest(CborReader r, long declared, long read) {
    if (declared < 0) {
      while (!r.tryReadBreak()) {
        r.skipValue();
      }
      return;
    }
    for (long i = read; i < declared; i++) {
      r.skipValue();
    }
  }

  /**
   * As {@link #end}, for a variant that drops {@code expectedSkips} trailing elements unread (an
   * anchor it does not model): an indefinite record has them skipped and then must break.
   */
  static void endAfterSkipping(CborReader r, long declared, long read, int expectedSkips) {
    if (declared < 0) {
      for (int i = 0; i < expectedSkips; i++) {
        r.skipValue();
      }
    }
    end(r, declared, read);
  }
}
