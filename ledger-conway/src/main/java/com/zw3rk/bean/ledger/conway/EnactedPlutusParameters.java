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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** Plutus execution parameters decoded from an already-enacted Alonzo or Babbage PParams array. */
public record EnactedPlutusParameters(long protocolMajor, CostModels costModels) {

  /** Positional PParams shape. The caller must select this from the era fold, not a header label. */
  public enum EraShape {
    ALONZO(25, 14, 18),
    BABBAGE(23, 12, 16);

    private final int slotCount;
    private final int protocolMajorSlot;
    private final int costModelsSlot;

    EraShape(int slotCount, int protocolMajorSlot, int costModelsSlot) {
      this.slotCount = slotCount;
      this.protocolMajorSlot = protocolMajorSlot;
      this.costModelsSlot = costModelsSlot;
    }
  }

  public EnactedPlutusParameters {
    if (protocolMajor < 0) {
      throw new IllegalArgumentException("protocolMajor must be non-negative");
    }
    if (costModels == null) {
      throw new IllegalArgumentException("costModels is required");
    }
  }

  /**
   * Decode the cost-model map and protocol major from the exact positional layout maintained by
   * the pre-Conway ledger fold. Alonzo Genesis supplies the initial map, UPEC enactment replaces
   * that field as a whole, and Alonzo→Babbage preserves it while shifting its slot from 18 to 16.
   * This method deliberately has no defaults or era inference: absent or mismatched slots fail.
   */
  public static EnactedPlutusParameters fromPParamsArray(byte[] encoded, EraShape shape) {
    if (encoded == null || shape == null) {
      throw new IllegalArgumentException("encoded PParams and era shape are required");
    }
    CborReader array = new CborReader(MemorySegment.ofArray(encoded));
    long count = array.readArrayHeader();
    if (count != shape.slotCount) {
      throw new IllegalArgumentException(
          "expected " + shape + " PParams array with " + shape.slotCount + " slots, got " + count);
    }
    byte[][] slots = new byte[shape.slotCount][];
    for (int i = 0; i < slots.length; i++) {
      slots[i] = array.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    if (array.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after PParams array");
    }

    CborReader version = new CborReader(MemorySegment.ofArray(slots[shape.protocolMajorSlot]));
    long major = version.readUInt();
    if (version.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes in protocol major slot");
    }

    CborReader models = new CborReader(MemorySegment.ofArray(slots[shape.costModelsSlot]));
    CostModels decoded = CostModels.decode(models);
    if (models.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes in costModels map");
    }
    return new EnactedPlutusParameters(major, decoded);
  }
}
