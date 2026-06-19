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
package com.zw3rk.bean.sentry.ingest;

import com.zw3rk.bean.sentry.event.RawObject;

/**
 * Where captured raw tx/block CBOR is stored, content-addressed by hash (design §13). Pluggable: the
 * MVP {@link LocalFsObjectStore} writes the local filesystem; an R2/S3 store slots in behind the
 * same interface. Idempotent — a body seen from many sensors is stored once.
 */
public interface RawObjectStore {

  /** Store {@code object} under its content key; returns {@code true} if newly stored (not a dup). */
  boolean put(RawObject object);
}
