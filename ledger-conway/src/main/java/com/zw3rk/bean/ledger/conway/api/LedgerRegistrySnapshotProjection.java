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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.lang.foreign.MemorySegment;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Owner-neutral registry facts decoded from a node snapshot.
 *
 * <p>Snapshot layout and ledger implementation types remain confined to the node artifact. Every
 * returned map is immutable and deterministic, and mutable input/output bytes are snapshotted.
 */
public final class LedgerRegistrySnapshotProjection {

  private LedgerRegistrySnapshotProjection() {}

  /**
   * The currently registered stake pools that carry an on-chain metadata anchor, keyed by the
   * lowercase hexadecimal pool id.
   */
  public static Map<String, LedgerStateEventProjection.Anchor> poolMetadata(byte[] state) {
    byte[] snapshot = Objects.requireNonNull(state, "state").clone();
    CborReader reader = new CborReader(MemorySegment.ofArray(snapshot));
    reader.skipValue();
    if (reader.hasRemaining()) {
      throw new CborException(
          "trailing bytes after the registry snapshot at offset " + reader.position());
    }
    Map<String, LedgerStateEventProjection.Anchor> projected = new LinkedHashMap<>();
    SnapshotLoader.loadStakePoolMetadata(snapshot).entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            entry -> {
              var metadata = entry.getValue();
              projected.put(
                  entry.getKey(),
                  new LedgerStateEventProjection.Anchor(metadata.url(), metadata.hash()));
            });
    return Collections.unmodifiableMap(projected);
  }
}
