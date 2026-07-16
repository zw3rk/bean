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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The behavioural spec (positive + negative) for the {@link StrictMintQuantityCheck} monitor. The
 * negative vectors are the <b>red</b> for the check: a mint amount outside the signed {@code Int64}
 * domain must make the check fire, while the very same body is <b>accepted by the lenient</b>
 * {@link ConwayTx#decodeBody} — the "accept-what-the-node-rejects" divergence the
 * reject-differential harness measures against settled history. The positive vectors pin that the
 * check accepts the full valid {@code nonZeroInt64} range (so it can never false-reject a real
 * mint), including negative burns and the {@code Int64} extremes.
 *
 * <p>Node reference: {@code decodeMultiAssetMint = decodeMultiAssetMaps decodeIntegerBounded64}
 * (cardano-ledger {@code Cardano.Ledger.Mary.Value}), which bounds each amount to [{@code -2^63},
 * {@code 2^63-1}]; CDDL {@code mint = multiasset<nonZeroInt64>}.
 */
final class StrictMintQuantityCheckTest {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  // A plain payment (keys 0,1,2) with a trailing mint (key 9) of one asset under one policy, whose
  // amount is `amountHex`. Everything except the amount is a real-shape Conway body the lenient
  // decoder accepts, so a strict firing is attributable solely to the mint amount domain.
  private static byte[] mintBody(String amountHex) {
    return hex(
        "a4"
            // 0: inputs — one [tx_id(32), index 0]
            + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
            // 1: outputs — one [addr, 900000]
            + "01 81 82 4100 1a000dbba0"
            // 2: fee
            + "02 1a000186a0"
            // 9: mint — { policy_id(28) => { asset_name(1) => amount } }
            + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
            + "      a1 4141 "
            + amountHex);
  }

  // The same body shape but with NO mint field (keys 0,1,2 only) — the common case.
  private static final String PAYMENT_NO_MINT =
      "a3"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 4100 1a000dbba0"
          + "02 1a000186a0";

  @Test
  void firesOnMintAmountAboveInt64Max() {
    // 2^63 == 0x8000000000000000, one past Int64.MAX. Node's decodeIntegerBounded64 rejects it.
    byte[] body = mintBody("1b 8000000000000000");

    // The lenient production decoder ACCEPTS it (readBigInteger over the unsigned range) — this is
    // the divergence: bean would admit/diffuse a transaction the network drops at deserialization.
    assertDoesNotThrow(
        () -> ConwayTx.decodeBody(body, false),
        "the lenient decoder accepts the out-of-Int64 mint (the gap under monitor)");

    // The strict monitor fires — a would-be reject, recorded (never enforced) by the harness.
    assertThrows(CborException.class, () -> StrictMintQuantityCheck.inspect(body));
  }

  @Test
  void firesOnMintAmountBelowInt64Min() {
    // major-1 with argument 2^63 == -(2^63 + 1), one below Int64.MIN. Node rejects it.
    byte[] body = mintBody("3b 8000000000000000");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
    assertThrows(CborException.class, () -> StrictMintQuantityCheck.inspect(body));
  }

  @Test
  void acceptsTheFullValidNonZeroInt64Range() {
    // Every valid nonZeroInt64 the node accepts must pass the monitor with no divergence:
    // small mint, large mint, a negative burn, and both signed extremes.
    for (String amount :
        new String[] {
          "01", //            +1
          "1a 000f4240", //   +1_000_000
          "3901f3", //        -500  (major 1, arg 499)
          "1b 7fffffffffffffff", // Int64.MAX  (+2^63 - 1)
          "3b 7fffffffffffffff" //  Int64.MIN  (-2^63)
        }) {
      byte[] body = mintBody(amount);
      assertDoesNotThrow(
          () -> StrictMintQuantityCheck.inspect(body),
          "valid nonZeroInt64 mint amount must not fire the monitor: " + amount);
    }
  }

  @Test
  void ignoresABodyWithoutAMint() {
    // The overwhelmingly common case — a plain payment carries no key 9, so the mint monitor has
    // nothing to inspect and must return cleanly (contributing no divergence).
    assertDoesNotThrow(() -> StrictMintQuantityCheck.inspect(hex(PAYMENT_NO_MINT)));
  }

  @Test
  void firesWhenAnyAssetInAMultiAssetMintIsOutOfDomain() {
    // Two assets under one policy: the first valid, the second out of Int64. The monitor must fire
    // on the offending entry regardless of position (it walks every asset).
    byte[] body =
        hex(
            "a4"
                + "00 81 82 5820"
                + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                + "01 81 82 4100 1a000dbba0"
                + "02 1a000186a0"
                + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
                + "      a2 4141 01" //            asset "A" => +1        (valid)
                + "         4142 1b8000000000000000"); // asset "B" => 2^63 (out of domain)
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
    assertThrows(CborException.class, () -> StrictMintQuantityCheck.inspect(body));
  }
}
