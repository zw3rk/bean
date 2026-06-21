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
package com.zw3rk.bean.index.anchor;

/**
 * Content-addressed sink for verified anchor blobs — production writes to R2 ({@code
 * raw/<network>/meta/<hash>}); tests use an in-memory map. Idempotent by construction: the key is
 * the content's Blake2b-256 hash, so re-storing the same blob is a no-op.
 */
@FunctionalInterface
public interface BlobStore {

  /** Store {@code content} under {@code key} (the content hash). */
  void put(String key, byte[] content);
}
