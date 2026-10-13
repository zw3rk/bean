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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>J6</b>): a pre-Conway {@code protocol_param_update} that named a parameter
 * key twice was decoded, the later value kept and the earlier one dropped.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: below decoder version 12 a {@code
 * PParamsUpdate} is {@code decode $ SparseKeyed …} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267}), which is {@code
 * decodeSparse} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:545-560}): a map in
 * either length form, read pair by pair by {@code applyField} ({@code :565-572}), which reads the
 * key with {@code decodeWord} and fails with {@code duplicateKey} ({@code :634-640}) when the key
 * is in the set of keys already read, before it reads the value. The decoder version does not
 * enter. So no key of the map may appear twice, whatever its values and however it is spelled.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Core/PParams.hs:245-264} ({@code
 * SparseKeyed} at every version) over the same {@code Coders.hs:545-572, :634-640}.
 */
final class Regression_j6_preconway_update_repeated_key {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static void assertRefused(String updateHex) {
    assertThrows(RuntimeException.class, () -> decode(updateHex), updateHex);
  }

  // ---- fails before the fix: the later value of a repeated key was kept ----------------------

  /** {@code {0: 44, 0: 45}} and {@code {0: 44, 0: 44}}: the value does not matter. */
  @Test
  void aRepeatedKeyIsRefused() {
    assertRefused("a200182c00182d");
    assertRefused("a200182c00182c");
  }

  /** The key is compared as the number it is: {@code 00} and {@code 18 00} are both key 0. */
  @Test
  void aRepeatedKeyInAnotherSpellingIsRefused() {
    assertRefused("a20001180002"); // {0: 1, 0 (as 18 00): 2}
    assertRefused("a2190005011a0000000502"); // {5 (as 19 0005): 1, 5 (as 1a 00000005): 2}
  }

  /** A repeat anywhere in the map, and in a map of indefinite length. */
  @Test
  void aRepeatAmongOtherKeysAndInAnIndefiniteMapIsRefused() {
    assertRefused("a3000105020003"); // {0: 1, 5: 2, 0: 3}
    assertRefused("bf00010002ff"); // {_ 0: 1, 0: 2}
  }

  /** A repeated key of another type: the protocol version twice. */
  @Test
  void aRepeatedProtocolVersionIsRefused() {
    assertRefused("a20e8207000e820800"); // {14: [7, 0], 14: [8, 0]}
  }

  /** The update is refused as a whole: the transaction body carrying it does not decode. */
  @Test
  void theBodyCarryingARepeatedKeyDoesNotDecode() {
    // {6: [{h'aa…' (28 bytes): {0: 44, 0: 45}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a200182c00182d" + "05");
    assertThrows(RuntimeException.class, () -> UpdateProposals.fromTxBody(body));
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** Distinct keys decode as before, in a definite and in an indefinite map, in any order. */
  @Test
  void distinctKeysStillDecode() {
    // {0: 44, 12: 30([0, 1]), 15: 1000000, 16: 340000000}
    ParamsUpdate definite = decode("a400182c0cd81e8200010f1a000f4240101a1443fd00");
    assertEquals(Set.of(0, 12, 15, 16), definite.fields().keySet());
    assertEquals(44L, ((ParamValue.Uint) definite.value(0).orElseThrow()).value());
    assertEquals(340_000_000L, ((ParamValue.Uint) definite.value(16).orElseThrow()).value());

    ParamsUpdate indefinite = decode("bf05020001ff"); // {_ 5: 2, 0: 1}
    assertEquals(Set.of(0, 5), indefinite.fields().keySet());
    assertEquals(2L, ((ParamValue.Uint) indefinite.value(5).orElseThrow()).value());
    assertEquals(1L, ((ParamValue.Uint) indefinite.value(0).orElseThrow()).value());
  }

  /**
   * The keys are distinct within one update, not across the proposals of a transaction: two genesis
   * keys proposing the same parameter is the ordinary case.
   */
  @Test
  void twoProposalsOfOneBodyMayNameTheSameKey() {
    // {6: [{h'aa…': {0: 44}, h'bb…': {0: 44}}, 5]}
    byte[] body =
        HEX.parseHex(
            "a10682a2581c"
                + "aa".repeat(28)
                + "a100182c"
                + "581c"
                + "bb".repeat(28)
                + "a100182c"
                + "05");
    Update update = UpdateProposals.fromTxBody(body).orElseThrow();
    assertEquals(2, update.byGenesisKey().size());
    for (ParamsUpdate proposal : update.byGenesisKey().values()) {
      assertEquals(44L, ((ParamValue.Uint) proposal.value(0).orElseThrow()).value());
    }
  }
}
