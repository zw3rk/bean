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
package com.zw3rk.bean.index.projection;

/** Rollback capability a block-fold projection declares to its runner/operator. */
public enum RollbackSupport {
  /** Forward-only projection; rollback requires a replay or staged reload. */
  NONE,

  /** Projection can restore a captured snapshot, with any undo journal policy handled by the module. */
  SNAPSHOT_RESTORE,

  /** Projection keeps explicit undo data for applied blocks. */
  EXPLICIT_UNDO
}
