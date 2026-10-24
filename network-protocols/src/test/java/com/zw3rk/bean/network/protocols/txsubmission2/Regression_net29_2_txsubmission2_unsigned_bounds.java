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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * NET29-2: {@link TxSubmission2#decode} must range-check the 64-bit message tag and the {@code
 * Word16} window UNSIGNED before narrowing. A signed check aliases {@code 2^32 + k} to {@code k} (a
 * forged Init/Done/...) and lets values {@code >= 2^63} (negative as signed) bypass the bound and
 * truncate into an int the peer never sent.
 */
final class Regression_net29_2_txsubmission2_unsigned_bounds {

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static CborReader reader(String hex) {
    return reader(HexFormat.of().parseHex(hex));
  }

  @Test
  void rejectsAliased64BitMessageTags() {
    // Each vector narrows to a valid tag pre-fix and decodes cleanly there; post-fix every one
    // is rejected before narrowing.
    // [2^32 + 6] (arity 1): narrows to 6 — the pre-fix tree decodes a forged Init.
    assertThrows(
        ProtocolException.class, () -> TxSubmission2.decode(reader("811b0000000100000006")));
    // [2^32 + 4] (arity 1): narrows to 4 — the pre-fix tree decodes a forged Done.
    assertThrows(
        ProtocolException.class, () -> TxSubmission2.decode(reader("811b0000000100000004")));
    // [2^63 + 6] (arity 1): negative as a signed long, narrowing to 6 — the pre-fix tree
    // decodes a forged Init.
    assertThrows(
        ProtocolException.class, () -> TxSubmission2.decode(reader("811b8000000000000006")));
  }

  @Test
  void rejectsWord16WindowAbove2To63() {
    // RequestTxIds [0, true, ack=0, req=2^63+1]: signed comparison sees a negative value and
    // the pre-fix tree truncates it to reqNo=1 instead of rejecting it.
    assertThrows(
        ProtocolException.class, () -> TxSubmission2.decode(reader("8400f5001b8000000000000001")));
    // Same for the ack field: [0, true, ack=2^64-1, req=0].
    assertThrows(
        ProtocolException.class, () -> TxSubmission2.decode(reader("8400f51bffffffffffffffff00")));
  }

  @Test
  void validTagAndWindowStillDecode() {
    // Init [6] and RequestTxIds with the Word16 maximum (65535) are unaffected.
    assertInstanceOf(TxSubmission2Message.Init.class, TxSubmission2.decode(reader("8106")));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, TxSubmission2.decode(reader("8400f50019ffff")));
  }
}
