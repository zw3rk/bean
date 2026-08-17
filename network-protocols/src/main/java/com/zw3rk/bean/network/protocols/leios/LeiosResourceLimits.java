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
package com.zw3rk.bean.network.protocols.leios;

/** Shared decoded-resource limits for the pre-freeze Linear Leios wire. */
public final class LeiosResourceLimits {

  private LeiosResourceLimits() {}

  /**
   * Maximum transactions or references in one Endorser Block.
   *
   * <p>Derived by pinned upstream revision {@code
   * ouroboros-consensus@e013c2003613af1bf675350572fa0b6752ae56ea} in {@code
   * LeiosDemoTypes.hs}: a 500,000-byte EB budget divided by the 36-byte minimum reference, after
   * message and sequence overhead.
   */
  public static final int MAX_TXS_PER_EB = 13_888;

  /** Largest Word16 bitmap chunk accepted by the same pinned upstream implementation. */
  public static final int MAX_BITMAP_CHUNK = MAX_TXS_PER_EB / Long.SIZE;

  /** Number of strictly ascending chunks in the inclusive {@link #MAX_BITMAP_CHUNK} domain. */
  public static final int MAX_BITMAP_ENTRIES = MAX_BITMAP_CHUNK + 1;

  /**
   * Maximum committee votes accepted in one decoded LeiosNotify vote batch ({@code MsgLeiosVotes}).
   *
   * <p>Defense in depth, <b>not</b> a pinned upstream constant: the demo server sends singleton
   * batches and a Leios committee is three orders of magnitude smaller than this, so the ceiling
   * constrains only an adversary that declares a huge array count to drive an allocation or a loop.
   * Set to the same {@code MAX_LIST_ITEMS} value the CIP-0164 codecs use for a decoded list. Re-pin
   * against the real committee bound at the wire freeze.
   */
  public static final int MAX_VOTES_PER_MESSAGE = 65_536;
}
