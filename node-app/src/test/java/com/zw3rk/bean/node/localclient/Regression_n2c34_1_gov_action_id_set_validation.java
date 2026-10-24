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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * N2C34-1: {@code decodeGovActionIdSet} must fail closed on malformed {@code GovActionId} entries —
 * a wrong tuple arity, a non-32-byte {@code txId}, or a {@code govActionIx} above {@code 0xFFFF} —
 * instead of aliasing a distant index down to a live proposal's.
 */
final class Regression_n2c34_1_gov_action_id_set_validation {

  private static byte[] txId(int b) {
    byte[] t = new byte[32];
    Arrays.fill(t, (byte) b);
    return t;
  }

  /** One {@code [txId, ix]} entry inside an outer set of {@code n} entries. */
  private static byte[] entry(byte[] txId, long ix) {
    return new CborWriter().writeArrayHeader(2).writeBytes(txId).writeUInt(ix).toByteArray();
  }

  private static byte[] set(byte[]... entries) {
    CborWriter w = new CborWriter().writeArrayHeader(entries.length);
    for (byte[] e : entries) {
      w.writeEncoded(e);
    }
    return w.toByteArray();
  }

  @SuppressWarnings("unchecked")
  private static Set<GovActionId> decode(byte[] cbor) throws Exception {
    Method m = SnapshotNodeQueryState.class.getDeclaredMethod("decodeGovActionIdSet", byte[].class);
    m.setAccessible(true);
    try {
      return (Set<GovActionId>) m.invoke(null, (Object) cbor);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error er) {
        throw er;
      }
      throw new RuntimeException(cause);
    }
  }

  @Test
  void acceptsWellFormedEntriesIncludingWord16Bounds() throws Exception {
    Set<GovActionId> ids = decode(set(entry(txId(1), 0), entry(txId(2), 0xFFFF)));
    assertEquals(2, ids.size());
    assertTrue(ids.contains(new GovActionId(txId(1), 0)));
    assertTrue(ids.contains(new GovActionId(txId(2), 0xFFFF)));
  }

  @Test
  void acceptsATaggedSet() throws Exception {
    // The optional tag-258 wrapper around the set is skipped, not rejected.
    byte[] tagged =
        new CborWriter().writeTag(258).writeEncoded(set(entry(txId(3), 7))).toByteArray();
    Set<GovActionId> ids = decode(tagged);
    assertEquals(Set.of(new GovActionId(txId(3), 7)), ids);
  }

  @Test
  void acceptsAnEmptySet() throws Exception {
    assertTrue(decode(set()).isEmpty());
    assertTrue(decode(new byte[0]).isEmpty());
  }

  @Test
  void rejectsAWrongArityEntry() {
    // A 3-element tuple must not decode by ignoring its third element.
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(txId(1))
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> decode(set(bad)));
  }

  @Test
  void rejectsANon32ByteTxId() {
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[] {1, 2, 3, 4, 5})
            .writeUInt(0)
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> decode(set(bad)));
  }

  @Test
  void rejectsAnIndexAboveWord16() {
    // 0x10000 and a 64-bit alias of a small index (low 32 bits = 3) must both fail closed.
    assertThrows(IllegalArgumentException.class, () -> decode(set(entry(txId(1), 0x10000))));
    assertThrows(IllegalArgumentException.class, () -> decode(set(entry(txId(1), 0x1_0000_0003L))));
  }
}
