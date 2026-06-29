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
package com.zw3rk.bean.index.http;

import java.util.HexFormat;
import java.util.List;

/**
 * The cursor-paging contract for the Rich list routes (Koios-parity increment A,
 * lode/plan/koios-parity-out-of-substrate-increments.md) — a bounded, resumable page over a
 * <b>sorted</b> key space (the index/LSM key order is unsigned-byte ascending). Query params:
 * {@code ?limit=<n>} (clamped to {@code [1, MAX_LIMIT]}, default {@link #DEFAULT_LIMIT}) and
 * {@code ?after=<hex>} (the exclusive cursor = the last key of the previous page; absent ⇒ from the
 * start). The response envelope is {@code {"items":[…],"next_cursor":"<hex>"|null}} — cursor paging,
 * not offset, because it is O(1)-resumable and stable under concurrent ingest.
 *
 * @param limit the (clamped) max items for this page
 * @param after the exclusive cursor key, or {@code null} to start from the beginning
 */
record Page(int limit, byte[] after) {

  static final int DEFAULT_LIMIT = 100;
  static final int MAX_LIMIT = 1000;

  private static final HexFormat HEX = HexFormat.of();

  Page {
    after = after == null ? null : after.clone();
  }

  /** The cursor key (a copy), or {@code null}. */
  @Override
  public byte[] after() {
    return after == null ? null : after.clone();
  }

  /**
   * Parse a page from the raw {@code limit} / {@code after} query strings (either may be {@code
   * null}). A malformed {@code limit} or non-hex {@code after} is an {@link IllegalArgumentException}
   * (the Rich server maps that to a 400).
   */
  static Page parse(String limitParam, String afterParam) {
    int limit = limitParam == null ? DEFAULT_LIMIT : Integer.parseInt(limitParam.trim());
    limit = Math.max(1, Math.min(MAX_LIMIT, limit));
    byte[] after = (afterParam == null || afterParam.isEmpty()) ? null : HEX.parseHex(afterParam.trim());
    return new Page(limit, after);
  }

  /**
   * Build the page envelope from pre-rendered JSON {@code items} and the {@code nextCursor} (the last
   * emitted key, or {@code null} when this page is the last). When fewer than {@code limit} items came
   * back, the page is the last and {@code next_cursor} must be {@code null}.
   */
  static String envelope(List<String> items, byte[] nextCursor) {
    Json.Arr arr = Json.arr();
    items.forEach(arr::raw);
    Json.Obj o = Json.obj().raw("items", arr.build());
    return (nextCursor == null ? o.nul("next_cursor") : o.str("next_cursor", HEX.formatHex(nextCursor)))
        .build();
  }
}
