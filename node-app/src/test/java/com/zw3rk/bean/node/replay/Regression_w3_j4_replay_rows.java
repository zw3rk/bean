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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Wave 3 batch J4 replay rows: AD69, AD72, AD73, AD142, CN191. */
final class Regression_w3_j4_replay_rows {

  private static byte[] txId(int n) {
    return Blake2b.hash256(new byte[] {(byte) n, 9});
  }

  // AD69 (-): a wrong-length credential is refused before anything is stored.
  @Test
  void ad69WrongLengthCredentialLeavesNoPhantomEntry() {
    CoinUtxoMap map = new CoinUtxoMap(8, true);
    assertThrows(
        IllegalArgumentException.class, () -> map.put(txId(1), 0, 5L, new byte[CoinUtxoMap.CREDENTIAL_BYTES - 1]));
    assertEquals(0, map.size(), "no entry counted");
    assertEquals(CoinUtxoMap.NOT_FOUND, map.remove(txId(1), 0, new byte[CoinUtxoMap.CREDENTIAL_BYTES], 0));
  }

  // AD69 (+): a correct credential and a null one are still stored.
  @Test
  void ad69CorrectCredentialStillStored() {
    CoinUtxoMap map = new CoinUtxoMap(8, true);
    map.put(txId(2), 0, 7L, new byte[CoinUtxoMap.CREDENTIAL_BYTES]);
    map.put(txId(3), 0, 8L, (byte[]) null);
    assertEquals(2, map.size());
  }

  // AD72 (+/regression): the smallest candidate wins whatever the arrival order.
  @Test
  void ad72SmallestCandidateWinsRegardlessOfOrder() {
    AtomicReference<String> a = new AtomicReference<>();
    AtomicReference<String> b = new AtomicReference<>();
    MultiEraReplay.noteSmallest(a, "bb (x)");
    MultiEraReplay.noteSmallest(a, "aa (y)");
    MultiEraReplay.noteSmallest(a, "cc (z)");
    MultiEraReplay.noteSmallest(b, "cc (z)");
    MultiEraReplay.noteSmallest(b, "bb (x)");
    MultiEraReplay.noteSmallest(b, "aa (y)");
    assertEquals("aa (y)", a.get());
    assertEquals(a.get(), b.get(), "same batch, different order, same report");
  }

  // AD72 (-): a single candidate is kept and a later larger one does not replace it.
  @Test
  void ad72LargerLaterCandidateDoesNotReplace() {
    AtomicReference<String> a = new AtomicReference<>();
    MultiEraReplay.noteSmallest(a, "01");
    MultiEraReplay.noteSmallest(a, "02");
    assertEquals("01", a.get());
  }

  // AD73 (-): a collateral whose body cannot be decoded is dropped AND counts as unpriced.
  @Test
  void ad73UndecodableInvalidTxCollateralIsUnpriced() throws Exception {
    Method m =
        MultiEraStakingReplay.class.getDeclaredMethod(
            "applyInvalidTxCollateral",
            LedgerState.class,
            byte[].class,
            boolean.class,
            TxLevelProjection.class,
            CoinUtxoMap.class);
    m.setAccessible(true);
    boolean priced =
        (boolean) m.invoke(null, new LedgerState(), new byte[] {0x01}, false, TxLevelProjection.CONWAY, null);
    assertFalse(priced, "a dropped collateral accrued nothing");
  }

  // CN191 (+): below 65536 outputs the index is the plain output count.
  @Test
  void cn191IndexIsOutputCountBelowWord16() {
    assertEquals(0, CollateralReturnIndex.of(0));
    assertEquals(3, CollateralReturnIndex.of(3));
    assertEquals(65535, CollateralReturnIndex.of(65535));
  }

  // CN191 (-): at and past 65536 outputs the index clamps to TxIx maxBound.
  @Test
  void cn191IndexClampsToTxIxMaxBound() {
    assertEquals(65535, CollateralReturnIndex.of(65536));
    assertEquals(65535, CollateralReturnIndex.of(Integer.MAX_VALUE));
  }

  // AD142 (+/-): an integral expiry parses; a fractional or negative one is refused.
  @Test
  void ad142ExpiryMustBeAWholeEpoch() {
    String key = "keyHash-11111111111111111111111111111111111111111111111111111111";
    String ok = "{\"committee\": {\"members\": {\"" + key + "\": 10}, \"threshold\": 0.5}}";
    assertEquals(10L, ConwayGenesisCommittee.parse(ok).members().values().iterator().next());
    String frac = ok.replace(": 10}", ": 10.5}");
    assertThrows(IllegalArgumentException.class, () -> ConwayGenesisCommittee.parse(frac));
    String neg = ok.replace(": 10}", ": -1}");
    assertThrows(IllegalArgumentException.class, () -> ConwayGenesisCommittee.parse(neg));
  }
}
