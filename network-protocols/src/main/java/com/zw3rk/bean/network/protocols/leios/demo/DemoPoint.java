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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * A Leios <b>point</b> on the testnet demo wire: {@code [slot, ebHash]} — the (slot, endorser-block
 * hash) pair that identifies an EB and its voting round (CIP-0164 prototype; {@code LeiosPoint} in
 * {@code LeiosDemoTypes}). Shared by the LeiosNotify and LeiosFetch demo protocols.
 */
public record DemoPoint(long slot, byte[] ebHash) {

  public DemoPoint {
    ebHash = ebHash.clone();
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] ebHash() {
    return ebHash;
  }

  /** Encode as {@code [slot, ebHash]} into an open writer. */
  public void encode(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(slot).writeBytes(ebHash);
  }

  /**
   * Decode {@code [slot, ebHash]} from a lenient reader. The envelope is strict (exactly 2
   * elements, a 32-byte endorser-block hash) even though the {@link #DemoPoint(long, byte[])}
   * constructor stays lenient for test stubs.
   */
  public static DemoPoint decode(DemoCbor r) {
    long len = r.readArrayLen();
    if (len != 2) {
      throw new IllegalStateException("LeiosPoint expected array of length 2, got " + len);
    }
    long slot = r.readUInt();
    byte[] ebHash = r.readBytes();
    if (ebHash.length != 32) {
      throw new IllegalStateException("LeiosPoint ebHash must be 32 bytes, got " + ebHash.length);
    }
    return new DemoPoint(slot, ebHash);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof DemoPoint p && p.slot == slot && Arrays.equals(p.ebHash, ebHash);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(slot) + Arrays.hashCode(ebHash);
  }

  @Override
  public String toString() {
    return "DemoPoint(slot=" + slot + ", eb=" + HexFormat.of().formatHex(ebHash) + ")";
  }
}
