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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC79: the HardFork block-query arm 1, {@code QueryAnytime GetEraStart}, is decoded and answered.
 *
 * <p>Upstream ({@code ouroboros-consensus 0ce94ef21}): the query is {@code [3, 1, [0], eraIndex]}
 * ({@code HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:440-472}, {@code
 * Ledger/Query.hs:538-550}); the result is a bare {@code Maybe Bound} ({@code :552-553}): the start
 * of a past or the current era, {@code Nothing} for an era past the next one, and for the next era
 * only once its transition is known ({@code :454-495}). The era starts are the public networks'
 * (amaru {@code crates/amaru-kernel/src/cardano/era_history.rs}).
 */
final class Regression_hc79_lsq_query_anytime_get_era_start {

  private static final HexFormat HEX = HexFormat.ofDelimiter(" ");
  private static final long MAINNET = 764_824_073L;
  private static final long PREPROD = 1L;
  private static final long PREVIEW = 2L;

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] getEraStart(int era) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(3)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeUInt(0)
        .writeUInt(era)
        .toByteArray();
  }

  private static byte[] justBound(long seconds, long slot, long epoch) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeInteger(BigInteger.valueOf(seconds).multiply(BigInteger.TEN.pow(12)))
        .writeUInt(slot)
        .writeUInt(epoch)
        .toByteArray();
  }

  private static LocalStateQueryDispatcher node(long magic, Era ledger) {
    return new LocalStateQueryDispatcher(magic, NodeQueryState.GENESIS, () -> ledger);
  }

  /** (−) The Byron era starts at genesis on every network. */
  @Test
  void minus_byronStartsAtGenesis() {
    assertArrayEquals(justBound(0, 0, 0), node(MAINNET, Era.CONWAY).answer(getEraStart(0)));
  }

  /** (−) Mainnet's Shelley and Conway starts. */
  @Test
  void minus_mainnetEraStarts() {
    LocalStateQueryDispatcher mainnet = node(MAINNET, Era.CONWAY);
    assertArrayEquals(justBound(89_856_000, 4_492_800, 208), mainnet.answer(getEraStart(1)));
    assertArrayEquals(justBound(157_680_000, 72_316_800, 365), mainnet.answer(getEraStart(5)));
    assertArrayEquals(justBound(219_024_000, 133_660_800, 507), mainnet.answer(getEraStart(6)));
  }

  /** (−) Preprod's Babbage and Conway starts. */
  @Test
  void minus_preprodEraStarts() {
    LocalStateQueryDispatcher preprod = node(PREPROD, Era.CONWAY);
    assertArrayEquals(justBound(5_184_000, 3_542_400, 12), preprod.answer(getEraStart(5)));
    assertArrayEquals(justBound(70_416_000, 68_774_400, 163), preprod.answer(getEraStart(6)));
  }

  /** (−) Preview: the Shelley-based eras through Alonzo start at genesis, Conway at epoch 646. */
  @Test
  void minus_previewEraStarts() {
    LocalStateQueryDispatcher preview = node(PREVIEW, Era.CONWAY);
    assertArrayEquals(justBound(0, 0, 0), preview.answer(getEraStart(4)));
    assertArrayEquals(justBound(259_200, 259_200, 3), preview.answer(getEraStart(5)));
    assertArrayEquals(justBound(55_814_400, 55_814_400, 646), preview.answer(getEraStart(6)));
  }

  /** (+) An era after the current one has no known start: {@code Nothing}, the empty list. */
  @Test
  void plus_aFutureEraHasNoStart() {
    assertArrayEquals(hex("80"), node(MAINNET, Era.CONWAY).answer(getEraStart(7)));
    assertArrayEquals(hex("80"), node(MAINNET, Era.BABBAGE).answer(getEraStart(6)));
  }

  /** (−) An era index past the era list does not decode upstream: the exchange ends. */
  @Test
  void minus_anEraIndexPastTheEraListIsRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> node(MAINNET, Era.CONWAY).answer(getEraStart(8)));
  }

  /** (−) The query is exactly {@code [3, 1, [0], era]}: another arity or tag does not decode. */
  @Test
  void minus_malformedQueryAnytimeIsRejected() {
    LocalStateQueryDispatcher mainnet = node(MAINNET, Era.CONWAY);
    assertThrows(IllegalArgumentException.class, () -> mainnet.answer(hex("82 00 82 01 81 00")));
    assertThrows(
        IllegalArgumentException.class, () -> mainnet.answer(hex("82 00 83 01 81 01 00")));
  }
}
