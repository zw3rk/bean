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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Relay;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ZD186 (the admission report follows tx ids, not a count), ZD187 (a short TxIn key fails the
 * bootstrap instead of becoming a fabricated tx id) and ZD188 (relay arrays use upstream's
 * variable-length form: indefinite above 23 entries).
 */
final class Regression_zd186_zd187_zd188_local_client_edges {

  private static byte[] id(int b) {
    byte[] out = new byte[32];
    out[0] = (byte) b;
    return out;
  }

  // ZD186

  @Test
  void anEvictionDoesNotHideTheNextAdmissionsNorRepeatShiftedIds() {
    Set<ByteBuffer> reported = new HashSet<>();
    assertEquals(
        3, LocalNodeMain.newlyAdmitted(reported, List.of(id(1), id(2), id(3))).size(), "first");
    // id(1) is evicted and id(4) admitted: the list is still three long.
    List<byte[]> fresh = LocalNodeMain.newlyAdmitted(reported, List.of(id(2), id(3), id(4)));
    assertEquals(1, fresh.size(), "only the new admission is reported");
    assertArrayEquals(id(4), fresh.get(0));
    assertEquals(0, LocalNodeMain.newlyAdmitted(reported, List.of(id(2), id(3), id(4))).size());
  }

  @Test
  void anEvictedIdIsForgottenSoAReAdmissionIsReportedAgain() {
    Set<ByteBuffer> reported = new HashSet<>();
    LocalNodeMain.newlyAdmitted(reported, List.of(id(1)));
    LocalNodeMain.newlyAdmitted(reported, List.of());
    assertEquals(1, LocalNodeMain.newlyAdmitted(reported, List.of(id(1))).size());
  }

  // ZD187

  @Test
  void aTxInKeyOfTheRightShapeIsAccepted() {
    RawUtxoBootstrap.requireTxInShape(new byte[32]);
    RawUtxoBootstrap.requireTxInShape(new byte[34]);
  }

  @Test
  void aShortOrOverlongTxInKeyIsRefused() {
    for (int len : new int[] {0, 31, 41}) {
      byte[] key = new byte[len];
      assertThrows(IllegalArgumentException.class, () -> RawUtxoBootstrap.requireTxInShape(key));
    }
  }

  // ZD188

  private static List<Relay> srvRelays(int n) {
    List<Relay> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new Relay.Srv("r" + i + ".example"));
    }
    return out;
  }

  @Test
  void twentyThreeRelaysAreADefiniteArray() {
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeRelays(w, srvRelays(23));
    byte[] out = w.toByteArray();
    assertEquals((byte) 0x97, out[0]);
  }

  @Test
  void twentyFourRelaysAreAnIndefiniteArray() {
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeRelays(w, srvRelays(24));
    byte[] out = w.toByteArray();
    assertEquals((byte) 0x9f, out[0]);
    assertEquals((byte) 0xff, out[out.length - 1]);
  }

  @Test
  void theTag40RelayItemsFollowTheSameRule() {
    List<byte[]> items = new ArrayList<>();
    for (int i = 0; i < 24; i++) {
      items.add(new CborWriter().writeUInt(i).toByteArray());
    }
    CborWriter w = new CborWriter();
    W42StakingQueries.writeRawItems(w, items);
    byte[] out = w.toByteArray();
    assertEquals((byte) 0x9f, out[0]);
    assertEquals((byte) 0xff, out[out.length - 1]);
    CborWriter small = new CborWriter();
    W42StakingQueries.writeRawItems(small, items.subList(0, 23));
    assertEquals((byte) 0x97, small.toByteArray()[0]);
  }
}
