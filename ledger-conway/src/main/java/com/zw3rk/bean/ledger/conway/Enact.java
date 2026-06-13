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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * ENACT — apply a ratified governance action to the served Conway {@code PParams}, producing the
 * new pparams bytes a client reads over N2C {@code GetCurrentPParams}. Increment 5/6 of the
 * live-pparams enactment milestone ({@code lode/plan/conway-governance-pparam-enactment.md}).
 *
 * <p>bean serves the pparams as the Conway {@code PParams} <b>positional array</b> (verbatim from
 * the snapshot — {@link SnapshotLoader#rawProtocolParams}), whose field order is the {@code
 * ConwayPParams} record order (cardano-ledger {@code Conway/PParams.hs}): idx 0 {@code minFeeA} …
 * idx 11 {@code tau}, idx <b>12 {@code protocolVersion}</b>, idx 13 {@code minPoolCost} … idx 30
 * {@code minFeeRefScriptCostPerByte}.
 *
 * <ul>
 *   <li>A <b>{@code ParameterChange}</b> overlays its {@code protocol_param_update} map onto the
 *       array: each present field replaces the array element at its position. The update map keys
 *       are 0–11 and 16–33 (there is no key for the non-updatable {@code protocolVersion}); the
 *       key→position map is therefore {@code key ≤ 11 → key} and {@code key 16..33 → key − 3}.
 *   <li>A <b>{@code HardForkInitiation}</b> replaces idx 12 with the new {@code [major, minor]}.
 * </ul>
 *
 * Unchanged fields keep their exact original bytes (the elements are copied verbatim), so the
 * result stays byte-stable except where the action changes it. This is a pure transformation; what
 * drives it (which actions ratified, at the epoch boundary) is the RATIFY rule + the live wiring.
 */
public final class Enact {

  private Enact() {}

  /** The positional index of {@code protocolVersion} in the Conway PParams array. */
  public static final int PROTOCOL_VERSION_INDEX = 12;

  /**
   * The PParams positional-array index a {@code protocol_param_update} map key maps to, or {@code
   * -1} for keys that do not correspond to an updatable parameter (12–15, which the non-updatable
   * {@code protocolVersion} occupies in the array, and anything out of range).
   */
  public static int arrayIndexForUpdateKey(long key) {
    if (key >= 0 && key <= 11) {
      return (int) key;
    }
    if (key >= 16 && key <= 33) {
      return (int) key - 3; // shift past the 12–15 gap (idx 12 = protocolVersion)
    }
    return -1;
  }

  /** Overlay a {@code protocol_param_update} map onto the served PParams positional array. */
  public static byte[] applyParameterChange(byte[] pparamsArray, byte[] protocolParamUpdate) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      byte[] value = raw(r.readRawItem());
      int idx = arrayIndexForUpdateKey(key);
      if (idx >= 0 && idx < fields.size()) {
        fields.set(idx, value);
      }
    }
    return encodeArray(fields);
  }

  /**
   * The protocol version currently in the served PParams array (idx 12, {@code [major, minor]}).
   */
  public static ProtocolVersion protocolVersionOf(byte[] pparamsArray) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    for (int i = 0; i < PROTOCOL_VERSION_INDEX; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    return new ProtocolVersion(r.readUInt(), r.readUInt());
  }

  /**
   * Replace the protocol version (idx 12) — the effect of enacting a {@code HardForkInitiation}.
   */
  public static byte[] applyHardFork(byte[] pparamsArray, ProtocolVersion version) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    if (fields.size() <= PROTOCOL_VERSION_INDEX) {
      throw new IllegalStateException(
          "pparams array has no protocolVersion field (only " + fields.size() + " fields)");
    }
    fields.set(
        PROTOCOL_VERSION_INDEX,
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(version.major())
            .writeUInt(version.minor())
            .toByteArray());
    return encodeArray(fields);
  }

  /** Decode a definite/indefinite CBOR array into its elements' verbatim bytes. */
  private static List<byte[]> decodeArrayItems(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    boolean indefinite = n < 0;
    List<byte[]> items = new ArrayList<>(indefinite ? 32 : (int) n);
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      items.add(raw(r.readRawItem()));
    }
    return items;
  }

  /** Re-encode the elements as a definite-length CBOR array. */
  private static byte[] encodeArray(List<byte[]> items) {
    CborWriter w = new CborWriter().writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  private static byte[] raw(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }
}
