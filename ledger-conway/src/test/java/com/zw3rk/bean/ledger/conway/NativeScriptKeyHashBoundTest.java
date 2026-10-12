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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.witsPair;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * The key hash of a witness-set native script {@code [0, addr_keyhash]} is exactly 28 bytes ({@code
 * Allegra/Scripts.hs:236-245} reads {@code KeyHash}, a {@code PackedBytes 28}: {@code
 * DecCBOR.hs:547-553}, {@code a8202cd7f3}; the same at {@code d93c6546}). A negative {@code n} of
 * {@code [3, n, scripts]} stays valid ({@code TimelockMOf !Int}). Hand-built; mirrors {@code
 * conway:native_script/invalid-zap-1/00002-cc19f3de6c3a7952} and {@code
 * conway:native_script/invalid-zap-1/00011-cf1c2ffec79286f1}.
 */
final class NativeScriptKeyHashBoundTest {

  private static final String WHY = "conway:native_script/invalid-zap-1/00002-cc19f3de6c3a7952";

  @Test
  void aKeyHashOfTheWrongSizeRefusesTheTransactionAndTheBlock() {
    for (int n : new int[] {0, 6, 27, 29, 32}) {
      assertBounded(
          witsPair(
              "script_pubkey hash of " + n,
              WHY,
              cat(hex("a101818200"), h(28)),
              cat(hex("a101818200"), h(n))));
    }
  }

  @Test
  void aNestedKeyHashOfTheWrongSizeIsRefused() {
    assertBounded(
        witsPair(
            "script_any [[0, hash]] hash of 27",
            "conway:native_script/invalid-zap-2/00027-0c5153bb7acdbe4f",
            cat(hex("a101818201818200"), h(28)),
            cat(hex("a101818201818200"), h(27))));
  }

  @Test
  void aNegativeThresholdStaysValid() {
    // TimelockMOf !Int: a negative n decodes (Allegra/Scripts.hs:179-186, :242)
    var negative = witsPair("script_n_of_k n = -1", "-", hex("a1018183032080"), hex("a0")).ok();
    TailFieldFixtures.assertWireAccepted(negative, TailFieldFixtures.CONWAY);
    TailFieldFixtures.assertBlockDecoded(negative);
  }

  /** Stored scripts (the bean snapshot reader) are read without the size check (ruling R4). */
  @Test
  void theStoredScriptReaderStaysLenient() {
    byte[] wrong = cat(hex("8200"), h(6));
    assertDoesNotThrow(() -> NativeScript.decode(wrong));
    assertThrows(
        TxFieldRefused.class,
        () -> ConwayTx.decodeWitnessSet(cat(hex("a10181"), wrong), TailFieldFixtures.CONWAY));
  }
}
