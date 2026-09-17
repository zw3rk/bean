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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.StrictCborReader.DuplicateKeyPolicy;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>finding F6</b> — the CBOR iteration combinators and the duplicate-key policy
 * now exist <em>once</em>, in {@link StrictCborReader}, instead of being re-rolled per decoder.
 *
 * <p>The duplication was not cosmetic: it had already shipped a wire-acceptance bug (BEAN-AR2-23,
 * a governance copy of the set iterator that swallowed any set tag). This file pins the contract of
 * the shared implementation, so a future decoder inherits the policy instead of re-deciding it:
 *
 * <ul>
 *   <li>every combinator handles the <b>definite and indefinite</b> forms identically — the wire
 *       carries both for the same rule, and a copy that handled only one silently mis-parsed;
 *   <li>{@link DuplicateKeyPolicy#REJECT} rejects a repeated key and {@link
 *       DuplicateKeyPolicy#ALLOW} admits it — one enum, one seen-set, for int and byte-string keys
 *       alike;
 *   <li>a byte-string key is compared by <b>content</b>, never array identity.
 * </ul>
 *
 * <p><b>Teeth.</b> Drop the {@code seen}-set check from {@code StrictCborReader.forEachKeyedEntry}
 * and the four negative cases below stop failing; make either loop handle only the definite form
 * and the indefinite cases throw instead of decoding.
 */
final class Regression_f6_shared_iteration_and_duplicate_key_policy {

  // ---- (+) definite and indefinite iterate identically -----------------------

  @Test
  void forEachItemReadsBothArrayForms() {
    byte[] definite =
        new CborWriter().writeArrayHeader(3).writeUInt(1).writeUInt(2).writeUInt(3).toByteArray();
    byte[] indefinite =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .writeBreak()
            .toByteArray();

    assertEquals(List.of(1L, 2L, 3L), items(definite), "definite-length array");
    assertEquals(List.of(1L, 2L, 3L), items(indefinite), "indefinite-length array");
  }

  @Test
  void forEachMapEntryReadsBothMapForms() {
    byte[] definite =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(7)
            .writeUInt(70)
            .writeUInt(8)
            .writeUInt(80)
            .toByteArray();
    byte[] indefinite =
        new CborWriter()
            .beginIndefiniteMap()
            .writeUInt(7)
            .writeUInt(70)
            .writeUInt(8)
            .writeUInt(80)
            .writeBreak()
            .toByteArray();

    assertEquals(List.of(7L, 70L, 8L, 80L), keysAndValues(definite), "definite-length map");
    assertEquals(List.of(7L, 70L, 8L, 80L), keysAndValues(indefinite), "indefinite-length map");
  }

  // ---- (−) one duplicate-key policy, both key domains, both map forms --------

  @Test
  void repeatedIntKeyIsRejectedUnderRejectInBothMapForms() {
    for (byte[] map : List.of(definiteRepeatedIntKey(), indefiniteRepeatedIntKey())) {
      CborException e =
          assertThrows(CborException.class, () -> intKeys(map, DuplicateKeyPolicy.REJECT));
      assertTrue(e.getMessage().contains("4"), "the failure must name the repeated key");
    }
  }

  @Test
  void repeatedByteKeyIsRejectedByCONTENTNotIdentity() {
    // The two keys are distinct byte[] instances with equal contents: an identity-based seen-set
    // (a HashSet<byte[]>) would let this through, which is what a hand-rolled copy tends to do.
    byte[] map =
        new CborWriter()
            .writeMapHeader(2)
            .writeBytes(new byte[] {1, 2, 3})
            .writeUInt(10)
            .writeBytes(new byte[] {1, 2, 3})
            .writeUInt(20)
            .toByteArray();

    assertThrows(CborException.class, () -> byteKeys(map, DuplicateKeyPolicy.REJECT));
  }

  // ---- (+) ALLOW is still ALLOW ---------------------------------------------

  @Test
  void repeatedKeysAreAdmittedUnderAllow() {
    // The lenient half of the same policy: a multiasset value map is folded by the node, not
    // rejected, so the enum must genuinely switch behaviour rather than always rejecting.
    assertEquals(
        List.of(4L, 4L),
        assertDoesNotThrow(() -> intKeys(definiteRepeatedIntKey(), DuplicateKeyPolicy.ALLOW)));
    byte[] map =
        new CborWriter()
            .writeMapHeader(2)
            .writeBytes(new byte[] {1, 2, 3})
            .writeUInt(10)
            .writeBytes(new byte[] {1, 2, 3})
            .writeUInt(20)
            .toByteArray();
    assertEquals(2, assertDoesNotThrow(() -> byteKeys(map, DuplicateKeyPolicy.ALLOW)).size());
  }

  // ---- fixtures --------------------------------------------------------------

  private static byte[] definiteRepeatedIntKey() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(4)
        .writeUInt(40)
        .writeUInt(4)
        .writeUInt(41)
        .toByteArray();
  }

  private static byte[] indefiniteRepeatedIntKey() {
    return new CborWriter()
        .beginIndefiniteMap()
        .writeUInt(4)
        .writeUInt(40)
        .writeUInt(4)
        .writeUInt(41)
        .writeBreak()
        .toByteArray();
  }

  private static List<Long> items(byte[] cbor) {
    CborReader r = reader(cbor);
    List<Long> out = new ArrayList<>();
    StrictCborReader.forEachItem(r, () -> out.add(r.readUInt()));
    return out;
  }

  private static List<Long> keysAndValues(byte[] cbor) {
    CborReader r = reader(cbor);
    List<Long> out = new ArrayList<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          out.add(r.readUInt()); // key
          out.add(r.readUInt()); // value
        });
    return out;
  }

  private static List<Long> intKeys(byte[] cbor, DuplicateKeyPolicy policy) {
    CborReader r = reader(cbor);
    List<Long> keys = new ArrayList<>();
    StrictCborReader.forEachKeyedEntry(
        r,
        r::readUInt,
        policy,
        key -> new CborException("duplicate key " + key + " in a keyed map"),
        key -> {
          keys.add(key);
          r.skipValue();
        });
    return keys;
  }

  private static List<byte[]> byteKeys(byte[] cbor, DuplicateKeyPolicy policy) {
    CborReader r = reader(cbor);
    List<byte[]> keys = new ArrayList<>();
    StrictCborReader.forEachByteKey(
        r,
        policy,
        key -> {
          keys.add(key);
          r.skipValue();
        });
    return keys;
  }

  private static CborReader reader(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor));
  }
}
