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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * NET30-1: {@link RelayBlockPush#decodeRequest} must compare the full 64-bit tag: a bare {@code
 * (int)} narrowing aliases {@code 2^32 + 0} to {@code Push} and {@code 2^32 + 2} to {@code Done}.
 */
final class Regression_net30_1_relay_block_push_request_tag {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex)));
  }

  @Test
  void rejectsAliased64BitRequestTags() {
    // [2^32 + 2] (arity 1): narrows to 2 — the pre-fix tree returns Done.
    ProtocolException aliasedDone =
        assertThrows(
            ProtocolException.class,
            () -> RelayBlockPush.decodeRequest(reader("811b0000000100000002")));
    assertTrue(aliasedDone.getMessage().contains("unexpected RelayBlockPush request tag"));

    // [2^32 + 0] (arity 3): narrows to 0 — the pre-fix tree reads it as Push.
    ProtocolException aliasedPush =
        assertThrows(
            ProtocolException.class,
            () -> RelayBlockPush.decodeRequest(reader("831b0000000100000000")));
    assertTrue(aliasedPush.getMessage().contains("unexpected RelayBlockPush request tag"));
  }

  @Test
  void inRangeTagsStillDecode() {
    // MsgDone [2] (arity 1) is unaffected.
    assertInstanceOf(
        RelayBlockPush.Request.Done.class, RelayBlockPush.decodeRequest(reader("8102")));
    // Tag 1 stays rejected, on the same path as before.
    assertThrows(ProtocolException.class, () -> RelayBlockPush.decodeRequest(reader("8101")));
  }
}
