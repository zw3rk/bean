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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Applying a ratified governance action to the served Conway {@code PParams} positional array
 * (increment 5/6 ENACT). The array order is the {@code ConwayPParams} record order (cardano-ledger
 * {@code Conway/PParams.hs}); idx 12 is {@code protocolVersion} (not updatable via {@code
 * protocol_param_update}, so its keys skip 12–15). A {@code ParameterChange} overlays the update
 * map onto the array (key≤11 → idx key; key 16–33 → idx key−3); a {@code HardForkInitiation}
 * replaces idx 12.
 */
final class EnactTest {

  /** A 31-field Conway PParams positional array: idx i = uint i, except idx 12 = [pvMajor, 0]. */
  private static byte[] pparams(int pvMajor) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(pvMajor).writeUInt(0); // protocol_version = [major, minor]
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** A protocol_param_update map with the given key→uint-value pairs. */
  private static byte[] update(long... keyValuePairs) {
    CborWriter w = new CborWriter().writeMapHeader(keyValuePairs.length / 2);
    for (int i = 0; i < keyValuePairs.length; i += 2) {
      w.writeUInt(keyValuePairs[i]).writeUInt(keyValuePairs[i + 1]);
    }
    return w.toByteArray();
  }

  private static long uintAt(byte[] pparamsArray, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  @Test
  void parameterChangeReplacesMappedPositionsKeepingOthers() {
    // update keys 0 → idx 0, 16 (minPoolCost) → idx 13, 33 (minFeeRefScript) → idx 30.
    byte[] result = Enact.applyParameterChange(pparams(10), update(0, 999, 16, 888, 33, 777));
    assertEquals(999, uintAt(result, 0)); // changed
    assertEquals(888, uintAt(result, 13)); // changed (key 16 → idx 13)
    assertEquals(777, uintAt(result, 30)); // changed (key 33 → idx 30)
    assertEquals(1, uintAt(result, 1)); // untouched
    assertEquals(14, uintAt(result, 14)); // untouched (coinsPerUTxOByte)
    assertEquals(29, uintAt(result, 29)); // untouched
  }

  @Test
  void parameterChangeDoesNotShiftProtocolVersionAtIndex12() {
    // key 11 (tau) → idx 11, key 16 (minPoolCost) → idx 13: idx 12 (protocolVersion) stays put.
    byte[] result = Enact.applyParameterChange(pparams(10), update(11, 500, 16, 600));
    assertEquals(500, uintAt(result, 11));
    assertEquals(600, uintAt(result, 13));
    // idx 12 is still the protocol_version array [10, 0] — unchanged.
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    assertEquals(10, r.readUInt());
    assertEquals(0, r.readUInt());
  }

  @Test
  void emptyUpdateIsByteIdentity() {
    byte[] original = pparams(10);
    assertArrayEquals(original, Enact.applyParameterChange(original, update()));
  }

  @Test
  void hardForkSetsProtocolVersionAtIndex12() {
    byte[] result = Enact.applyHardFork(pparams(10), new ProtocolVersion(11, 0));
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version
    assertEquals(11, r.readUInt()); // major bumped
    assertEquals(0, r.readUInt());
    // every other field is preserved.
    assertEquals(0, uintAt(result, 0));
    assertEquals(30, uintAt(result, 30));
  }

  @Test
  void readsProtocolVersion() {
    assertEquals(10, Enact.protocolVersionOf(pparams(10)).major());
    assertEquals(0, Enact.protocolVersionOf(pparams(10)).minor());
    byte[] forked = Enact.applyHardFork(pparams(10), new ProtocolVersion(11, 0));
    assertEquals(11, Enact.protocolVersionOf(forked).major());
  }

  @Test
  void updateKeyToArrayIndexMapping() {
    // The 3-key gap (12–15, the non-updatable protocolVersion) shifts later keys down by 3.
    assertEquals(0, Enact.arrayIndexForUpdateKey(0));
    assertEquals(11, Enact.arrayIndexForUpdateKey(11));
    assertEquals(13, Enact.arrayIndexForUpdateKey(16)); // minPoolCost
    assertEquals(14, Enact.arrayIndexForUpdateKey(17)); // coinsPerUTxOByte
    assertEquals(30, Enact.arrayIndexForUpdateKey(33)); // minFeeRefScriptCostPerByte
    assertEquals(-1, Enact.arrayIndexForUpdateKey(12)); // no update key 12–15
    assertEquals(-1, Enact.arrayIndexForUpdateKey(34)); // out of range
  }
}
