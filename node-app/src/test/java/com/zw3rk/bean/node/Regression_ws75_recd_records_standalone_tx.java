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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Framing;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Position;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Tx;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * WS75 — the standalone transaction carrying every {@code RecD} record (built by {@link
 * Regression_ws75_recd_records_read_as_upstream}), as mempool admission and the N2N TxSubmission2
 * ingest read it. A stock Conway node relays a transaction's body, witness set and auxiliary data
 * verbatim (each is memoized; cardano-ledger {@code a8202cd7f3} {@code
 * MemoBytes/Internal.hs:164-168}), re-encoding only the envelope, so a body holding a header-first
 * record ({@code 9f ff f1 … fk}, valid at decoder version 9, {@code Decoding/Coders.hs:482})
 * reaches bean exactly as submitted. The node decodes a relayed tx with the decoder of the era its
 * HardFork arm names (Conway 9, Dijkstra 12), and so does bean's ingest; mempool admission uses the
 * tip era's version.
 */
final class Regression_ws75_recd_records_standalone_tx {

  private static Tx everywhere(Framing f) {
    return Regression_ws75_recd_records_read_as_upstream.everywhere(f);
  }

  private static Tx onlyAt(Position at, Framing f) {
    return Regression_ws75_recd_records_read_as_upstream.onlyAt(at, f);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Position.class)
  void aConwayTipAdmitsAndIngestsTheHeaderFirstForm(Position at) {
    Tx quirk = onlyAt(at, Framing.HEADER_FIRST);
    byte[] tx = quirk.conwayEnvelope();
    assertArrayEquals(
        Blake2b.hash256(quirk.body()), Mempool.Tx.decode(tx, 10).transaction().txId(), "admission");
    assertArrayEquals(Blake2b.hash256(quirk.body()), txIdOf(tx, CONWAY_ARM), "N2N ingest");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Position.class)
  void aConwayTipRefusesTheOrdinaryIndefiniteForm(Position at) {
    byte[] tx = onlyAt(at, Framing.ORDINARY).conwayEnvelope();
    assertThrows(RuntimeException.class, () -> Mempool.Tx.decode(tx, 10), "admission");
    assertThrows(RuntimeException.class, () -> txIdOf(tx, CONWAY_ARM), "N2N ingest");
  }

  private static final Method TX_ID_OF_AT_ARM = txIdOfAtArm();

  private static Method txIdOfAtArm() {
    try {
      Method m = TxSubmission2Server.class.getDeclaredMethod("txIdOf", byte[].class, int.class);
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException e) {
      return null; // before WS75 the ingest read every tx at version 12, whatever its era arm
    }
  }

  private static byte[] txIdOf(byte[] tx, int eraArm) {
    if (TX_ID_OF_AT_ARM == null) {
      throw new IllegalStateException("TxSubmission2Server has no per-era-arm txIdOf");
    }
    try {
      return (byte[]) TX_ID_OF_AT_ARM.invoke(null, tx, eraArm);
    } catch (InvocationTargetException e) {
      throw (RuntimeException) e.getCause();
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final int CONWAY_ARM = 6;
  private static final int DIJKSTRA_ARM = 7;

  @Test
  void aConwayTipAdmitsAndIngestsTheHeaderFirstTransaction() {
    Tx quirk = everywhere(Framing.HEADER_FIRST);
    byte[] tx = quirk.conwayEnvelope();
    Mempool.Tx decoded = Mempool.Tx.decode(tx, 10);
    assertArrayEquals(Blake2b.hash256(quirk.body()), decoded.transaction().txId());
    assertArrayEquals(Blake2b.hash256(quirk.body()), txIdOf(tx, CONWAY_ARM));
    assertThrows(RuntimeException.class, () -> Mempool.Tx.decode(tx, 12));
    assertThrows(RuntimeException.class, () -> txIdOf(tx, DIJKSTRA_ARM));
  }

  @Test
  void aConwayTipRefusesTheOrdinaryIndefiniteTransactionThatDijkstraReads() {
    Tx ordinary = everywhere(Framing.ORDINARY);
    byte[] tx = ordinary.conwayEnvelope();
    assertThrows(RuntimeException.class, () -> Mempool.Tx.decode(tx, 10));
    assertThrows(RuntimeException.class, () -> txIdOf(tx, CONWAY_ARM));
    assertDoesNotThrow(() -> Mempool.Tx.decode(tx, 12));
    assertArrayEquals(Blake2b.hash256(ordinary.body()), txIdOf(tx, DIJKSTRA_ARM));
  }
}
