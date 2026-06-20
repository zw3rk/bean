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
package com.zw3rk.bean.sentry.event;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ClaimCodecTest {

  private static byte[] id(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  @Test
  void requestRoundTrips() {
    ClaimRequest req =
        new ClaimRequest(
            "preview",
            List.of(
                new ClaimRequest.ClaimItem(RawObject.Kind.TX, id(0xAA)),
                new ClaimRequest.ClaimItem(RawObject.Kind.BLOCK, id(0xBB))));
    ClaimRequest back = ClaimCodec.decodeRequest(ClaimCodec.encodeRequest(req));
    assertEquals("preview", back.network());
    assertEquals(2, back.items().size());
    assertEquals(RawObject.Kind.TX, back.items().get(0).kind());
    assertArrayEquals(id(0xAA), back.items().get(0).id());
    assertEquals(RawObject.Kind.BLOCK, back.items().get(1).kind());
  }

  @Test
  void responseRoundTrips() {
    ClaimResponse resp =
        new ClaimResponse(
            List.of(
                new ClaimResult(id(1), Decision.SKIP, "", 0),
                new ClaimResult(
                    id(2),
                    Decision.UPLOAD,
                    "https://r2.example/raw/preview/tx/ab",
                    1_790_000_000L)));
    ClaimResponse back = ClaimCodec.decodeResponse(ClaimCodec.encodeResponse(resp));
    assertEquals(2, back.results().size());
    assertEquals(Decision.SKIP, back.results().get(0).decision());
    assertEquals("", back.results().get(0).putUrl());
    assertEquals(Decision.UPLOAD, back.results().get(1).decision());
    assertEquals("https://r2.example/raw/preview/tx/ab", back.results().get(1).putUrl());
    assertEquals(1_790_000_000L, back.results().get(1).expiresEpochSec());
    assertArrayEquals(
        ClaimCodec.encodeResponse(resp), ClaimCodec.encodeResponse(back), "byte-identical");
  }

  @Test
  void malformedThrows() {
    assertThrows(RuntimeException.class, () -> ClaimCodec.decodeRequest(new byte[] {0x01, 0x02}));
    assertThrows(RuntimeException.class, () -> ClaimCodec.decodeResponse(new byte[0]));
  }
}
