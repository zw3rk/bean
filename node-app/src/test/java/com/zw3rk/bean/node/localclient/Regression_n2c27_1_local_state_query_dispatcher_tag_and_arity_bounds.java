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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * N2C27-1: the LocalStateQuery dispatcher must fail closed on malformed envelopes. 64-bit unsigned
 * CBOR tags whose low 32 bits alias a valid query tag (e.g. {@code (1L << 32) | 3}) must not
 * dispatch as that tag; array arities are exact ({@code [1]}/{@code [2]}/{@code [3]} top-level,
 * length 2 HardFork/IfCurrent envelopes, length 1 no-arg inner queries, length 2 one-arg inner
 * queries, length 1 {@code DebugChainDepState} vs length 2 {@code GetPoolState} / {@code
 * GetStakeSnapshots} inside GetCBOR); and trailing bytes after a valid query are rejected. Pre-fix
 * every malformed vector below was accepted and dispatched.
 *
 * <p>Note: GetCBOR is Shelley-query tag 9 in this dispatcher (wrapping 13/19/20).
 */
final class Regression_n2c27_1_local_state_query_dispatcher_tag_and_arity_bounds {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private final LocalStateQueryDispatcher preview = new LocalStateQueryDispatcher(2);

  // ----- high-bit 64-bit tags aliasing valid tags -----

  @Test
  void minus_highBitTopLevelTagAliasingGetChainPointIsRejected() {
    // [(1L<<32)|3]: low 32 bits alias GetChainPoint (3). Pre-fix (int) narrowed it to 3.
    assertThrows(
        IllegalArgumentException.class, () -> preview.answer(hex("81 1b 00000001 00000003")));
  }

  @Test
  void minus_highBitTopLevelTagAliasingBlockQueryIsRejected() {
    // [(1L<<32)|0]: low 32 bits alias BlockQuery (0).
    assertThrows(
        IllegalArgumentException.class, () -> preview.answer(hex("81 1b 00000001 00000000")));
  }

  @Test
  void minus_highBitInnerTagAliasingGetStakePoolsIsRejected() {
    // [0,[0,[6,[(1L<<32)|16]]]]: low 32 bits alias GetStakePools (16).
    assertThrows(
        IllegalArgumentException.class,
        () -> preview.answer(hex("82 00 82 00 82 06 81 1b 00000001 00000010")));
  }

  @Test
  void minus_highBitHardForkArmIsRejected() {
    // [0,[2,[(1L<<32)|0]]]: low 32 bits alias GetInterpreter (0) in QueryHardFork.
    assertThrows(
        IllegalArgumentException.class,
        () -> preview.answer(hex("82 00 82 02 81 1b 00000001 00000000")));
  }

  @Test
  void minus_highBitGetCborWrappedTagIsRejected() {
    // [0,[0,[6,[9,[(1L<<32)|19]]]]]: low 32 bits alias GetPoolState (19) inside GetCBOR.
    assertThrows(
        IllegalArgumentException.class,
        () -> preview.answer(hex("82 00 82 00 82 06 82 09 82 1b 00000001 00000013 f6")));
  }

  // ----- wrong array arities -----

  @Test
  void minus_topLevelArityTwoForGetChainPointIsRejected() {
    // [3, 99]: GetChainPoint is [3], not length 2.
    assertThrows(IllegalArgumentException.class, () -> preview.answer(hex("82 03 18 63")));
  }

  @Test
  void minus_topLevelArityOneForBlockQueryIsRejected() {
    // [0]: BlockQuery is [0, blockQuery], not length 1. (Fails closed before touching the arm.)
    assertThrows(IllegalArgumentException.class, () -> preview.answer(hex("81 00")));
  }

  @Test
  void minus_innerArityTwoForNoArgQueryIsRejected() {
    // [0,[0,[6,[3,99]]]]: GetCurrentPParams (3) takes no argument.
    assertThrows(
        IllegalArgumentException.class, () -> preview.answer(hex("82 00 82 00 82 06 82 03 18 63")));
  }

  @Test
  void minus_innerArityOneForOneArgQueryIsRejected() {
    // [0,[0,[6,[6]]]]: GetUTxOByAddress (6) takes one argument (an address set).
    assertThrows(
        IllegalArgumentException.class, () -> preview.answer(hex("82 00 82 00 82 06 81 06")));
  }

  @Test
  void minus_hardForkArityTwoIsRejected() {
    // [0,[2,[0,99]]]: GetInterpreter (0) is [0], not length 2.
    assertThrows(
        IllegalArgumentException.class, () -> preview.answer(hex("82 00 82 02 82 00 18 63")));
  }

  @Test
  void minus_getCborArityTwoForDebugChainDepStateIsRejected() {
    // [0,[0,[6,[9,[13,99]]]]]: DebugChainDepState (13) is [13], not length 2.
    assertThrows(
        IllegalArgumentException.class,
        () -> preview.answer(hex("82 00 82 00 82 06 82 09 82 0d 18 63")));
  }

  @Test
  void minus_getCborArityOneForGetPoolStateIsRejected() {
    // [0,[0,[6,[9,[19]]]]]: GetPoolState (19) is [19, maybeSet], not length 1.
    assertThrows(
        IllegalArgumentException.class, () -> preview.answer(hex("82 00 82 00 82 06 82 09 81 13")));
  }

  // ----- trailing bytes -----

  @Test
  void minus_trailingBytesAfterAValidQueryAreRejected() {
    // [3] followed by an unconsumed uint 99.
    assertThrows(IllegalArgumentException.class, () -> preview.answer(hex("81 03 18 63")));
  }

  // ----- valid queries still succeed -----

  @Test
  void plus_validQueriesSucceed() {
    // GetChainPoint [3] → GenesisPoint [].
    byte[] point = preview.answer(hex("81 03"));
    assertEquals(0L, new CborReader(MemorySegment.ofArray(point)).readArrayHeader());

    // GetCurrentPParams [0,[0,[6,[3]]]] → the [1, pparams] success envelope.
    byte[] pparams = preview.answer(hex("82 00 82 00 82 06 81 03"));
    CborReader pparamsReader = new CborReader(MemorySegment.ofArray(pparams));
    assertEquals(1L, pparamsReader.readArrayHeader());
    assertTrue(pparamsReader.hasRemaining(), "the [1, result] envelope must carry a result");

    // GetInterpreter [0,[2,[0]]] → a non-empty era-history summary.
    assertTrue(preview.answer(hex("82 00 82 02 81 00")).length > 0);

    // GetCBOR(GetPoolState) [0,[0,[6,[9,[19,null]]]]] → the [1, wrapped] success envelope.
    byte[] poolState = preview.answer(hex("82 00 82 00 82 06 82 09 82 13 f6"));
    CborReader poolStateReader = new CborReader(MemorySegment.ofArray(poolState));
    assertEquals(1L, poolStateReader.readArrayHeader());
    assertTrue(poolStateReader.hasRemaining(), "the [1, result] envelope must carry a result");
  }
}
