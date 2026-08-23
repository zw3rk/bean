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
package com.zw3rk.bean.cbor;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The single source for copying a {@link MemorySegment} into a heap {@code byte[]}.
 *
 * <p>Decoders across the ledger and node modules repeatedly materialise a raw CBOR item — read as
 * a zero-copy {@link MemorySegment} slice — into a plain {@code byte[]} for storage, hashing, or
 * further decoding. This one-liner used to be copy-pasted as a private helper in each decoder
 * (DRY-12); it now lives here so every call site shares one definition.
 */
public final class CborSegments {

  private CborSegments() {}

  /** Copies {@code segment} into a new {@code byte[]}. */
  public static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }
}
