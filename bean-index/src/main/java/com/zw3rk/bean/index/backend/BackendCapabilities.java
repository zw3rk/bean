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
package com.zw3rk.bean.index.backend;

/** Storage backend traits that runtime wiring and operators need to know. */
public record BackendCapabilities(
    String name,
    boolean completeHistory,
    boolean rollbackBelowSettledTip,
    boolean requiresProjectionBundle,
    boolean degradedHistoricalCompleteness) {

  public static BackendCapabilities snapshot() {
    return new BackendCapabilities("snapshot", false, true, false, true);
  }

  public static BackendCapabilities lsm() {
    return new BackendCapabilities("lsm", true, false, true, false);
  }

  public static BackendCapabilities rocksdb() {
    return new BackendCapabilities("rocksdb", true, false, false, false);
  }
}
