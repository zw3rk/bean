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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * T113 (S8-R7-C1): the N2C set-argument decoders must verify the set tag is 258 (not accept any
 * tag-6 value) and must verify each pool ID byte string is 28 bytes — in {@code
 * StakingQueryCodec.decodeCredentialSet}, {@code decodePoolIdSet}, {@code decodeMaybePoolIdSet},
 * and {@code SnapshotNodeQueryState.decodeGovActionIdSet}.
 */
final class Regression_t113_n2c_set_query_tag_and_pool_id_length {

  private static byte[] id(int seed, int len) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) seed);
    return b;
  }

  private static byte[] poolSet(Long tag, byte[]... poolIds) {
    CborWriter w = new CborWriter();
    if (tag != null) {
      w.writeTag(tag);
    }
    w.writeArrayHeader(poolIds.length);
    for (byte[] p : poolIds) {
      w.writeBytes(p);
    }
    return w.toByteArray();
  }

  /** List-encoded {@code Just innerSet}: {@code [innerSet]}. */
  private static byte[] just(byte[] innerSet) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(innerSet).toByteArray();
  }

  private static byte[] credentialSet(Long tag) {
    byte[] entry =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeBytes(id(9, 28)).toByteArray();
    CborWriter w = new CborWriter();
    if (tag != null) {
      w.writeTag(tag);
    }
    return w.writeArrayHeader(1).writeEncoded(entry).toByteArray();
  }

  @SuppressWarnings("unchecked")
  private static Set<?> decodeGovActionIdSet(byte[] cbor) {
    try {
      Method m =
          SnapshotNodeQueryState.class.getDeclaredMethod("decodeGovActionIdSet", byte[].class);
      m.setAccessible(true);
      return (Set<?>) m.invoke(null, (Object) cbor);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error er) {
        throw er;
      }
      throw new RuntimeException(cause);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void wrongSetTagIsRejectedAtAllFourSites() {
    byte[] pools = poolSet(259L, id(1, 28));
    assertThrows(IllegalArgumentException.class, () -> StakingQueryCodec.decodePoolIdSet(pools));
    assertThrows(
        IllegalArgumentException.class, () -> StakingQueryCodec.decodeMaybePoolIdSet(pools));
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodeMaybePoolIdSet(just(poolSet(259L, id(1, 28)))));
    assertThrows(
        IllegalArgumentException.class, () -> StakingQueryCodec.decodeCredentialSet(poolSet(259L)));
    assertThrows(IllegalArgumentException.class, () -> decodeGovActionIdSet(poolSet(259L)));
  }

  @Test
  void shortPoolIdIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodePoolIdSet(poolSet(258L, id(2, 27))));
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodeMaybePoolIdSet(just(poolSet(258L, id(2, 27)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodePoolIdSet(poolSet(null, id(2, 29))));
  }

  @Test
  void wellFormedSetsStillDecode() {
    Set<String> ids = StakingQueryCodec.decodePoolIdSet(poolSet(258L, id(3, 28)));
    assertEquals(1, ids.size());
    assertTrue(
        StakingQueryCodec.decodeMaybePoolIdSet(just(poolSet(258L, id(3, 28)))).containsAll(ids));
    // The untagged (bare) set leniency is preserved.
    assertEquals(ids, StakingQueryCodec.decodePoolIdSet(poolSet(null, id(3, 28))));
    assertEquals(1, StakingQueryCodec.decodeCredentialSet(credentialSet(258L)).size());
    assertTrue(decodeGovActionIdSet(poolSet(258L)).isEmpty());
  }
}
