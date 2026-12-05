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
package com.zw3rk.bean.node;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Hashes this process has forged. Locli's BlockProp ({@code BlockProp.hs} {@code bimapMbe'})
 * replaces a forger record when the same hash later appears as a BlockFetch request or a
 * completion ({@code BPEUnexpectedForForger}). Membership does not depend on the block still being
 * on the volatile chain.
 */
final class LocliForgedHashes {

  // Diagnostic suppression only: retain recent forges without keeping process-lifetime history.
  static final int RETENTION_LIMIT = 16_384;
  private static final Set<String> FORGED = new LinkedHashSet<>();

  private LocliForgedHashes() {}

  /** Remember {@code hash}. Null and empty are ignored. */
  static synchronized void note(byte[] hash) {
    if (hash == null || hash.length == 0) {
      return;
    }
    FORGED.add(LocliTraceHookup.hex(hash));
    if (FORGED.size() > RETENTION_LIMIT) {
      var oldest = FORGED.iterator();
      oldest.next();
      oldest.remove();
    }
  }

  /** Whether {@code hash} was {@link #note noted}. False for null, empty, and an unknown hash. */
  static synchronized boolean contains(byte[] hash) {
    if (hash == null || hash.length == 0) {
      return false;
    }
    return FORGED.contains(LocliTraceHookup.hex(hash));
  }

  /** Drops every noted hash. Tests only. */
  static synchronized void clearForTests() {
    FORGED.clear();
  }
}
