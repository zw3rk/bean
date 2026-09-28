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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: {@code serialiseData} must chunk a bignum magnitude the way {@code
 * PlutusCore.Data.encodeInteger} does.
 *
 * <p>An integer outside the {@code Word64} range is tag 2 or 3 around {@code encodeBs} of the
 * magnitude ({@code plutus-core/src/PlutusCore/Data.hs}, Note [Evading the 64-byte limit]). A byte
 * string longer than 64 bytes is an indefinite string of 64-byte chunks, not one definite string.
 * Bean encoded the magnitude with the ledger integer codec, which emits one definite byte string.
 * A V3 reward script on preview tx {@code 2a83655e…} (slot 122907347) signs {@code serialiseData}
 * of a redeemer field that contains such a bignum. The chain's encoding verifies; bean's does not,
 * so the script hits {@code error} and phase-2 says INVALID on a transaction the chain accepted.
 */
final class Regression_ws32_serialise_data_bignum_chunks {

  private static final HexFormat HEX = HexFormat.of();

  /** Ed25519 key baked into the reward script {@code 473da51f…}. */
  private static final byte[] PUBKEY =
      HEX.parseHex("3cd63c27c9b3e7c9fef1eae2e5c6076baaa2480d9cbae1cd2681a80123193549");

  /** Signature over the node's {@code serialiseData} of the redeemer field. */
  private static final byte[] SIGNATURE =
      HEX.parseHex(
          "957442cc20d84cec23bbbf42ea46d2a0227324704b70861e0717cccdb82b93ac"
              + "2e4ad4f509ff82b0b82a67b215cbabd7b872c80192b3efe23cacd3843a63e20e");

  private static String serialise(byte[] dataCbor) {
    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(new UplcAst.Const.DataValue(dataCbor)));
    return HEX.formatHex(((UplcAst.Const.ByteStringValue) result).bytes());
  }

  /**
   * {@code I (2^512)} is a 65-byte magnitude. Canonical form is tag 2, then an indefinite byte
   * string: a 64-byte chunk and a 1-byte chunk. Not one definite 65-byte string ({@code 58 41}).
   */
  @Test
  void bignumWiderThan64BytesIsChunked() {
    byte[] magnitude = new byte[65];
    magnitude[0] = 1;
    String stored = "c25841" + HEX.formatHex(magnitude);
    String canonical = serialise(HEX.parseHex(stored));
    String expected =
        "c25f5840" + HEX.formatHex(magnitude, 0, 64) + "41" + HEX.formatHex(magnitude, 64, 65) + "ff";
    assertEquals(expected, canonical);
  }

  /** The negative twin: tag 3 around {@code encodeBs} of {@code -1 - i}. */
  @Test
  void negativeBignumWiderThan64BytesIsChunked() {
    byte[] magnitude = new byte[65];
    magnitude[0] = 1;
    String stored = "c35841" + HEX.formatHex(magnitude);
    String canonical = serialise(HEX.parseHex(stored));
    String expected =
        "c35f5840" + HEX.formatHex(magnitude, 0, 64) + "41" + HEX.formatHex(magnitude, 64, 65) + "ff";
    assertEquals(expected, canonical);
  }

  /**
   * Preview tx {@code 2a83655e38c7bca9aff7cb4a784cb6ed77b96028501f8d57a4a77078f60f38e8}, reward
   * redeemer index 0, the field that script {@code 473da51f…} passes to {@code serialiseData}.
   * Public chain data (Koios preview {@code tx_cbor}).
   */
  @Test
  void previewRewardRedeemerSerialiseDataVerifies() throws IOException {
    byte[] data;
    try (InputStream in =
        Regression_ws32_serialise_data_bignum_chunks.class.getResourceAsStream(
            "/ws32-serialise-data-reward.hex")) {
      data = HEX.parseHex(new String(in.readAllBytes()).trim());
    }
    byte[] canonical = HEX.parseHex(serialise(data));
    assertTrue(
        Ed25519.verify(PUBKEY, canonical, SIGNATURE),
        "serialiseData of the preview reward field must verify under the script's key");
  }

  /** Keeps a Word64-range integer on the ordinary CBOR integer head (no bignum, no chunks). */
  @Test
  void word64MaxStaysAnOrdinaryInteger() {
    byte[] stored =
        new byte[] {
          (byte) 0x1b,
          (byte) 0xff,
          (byte) 0xff,
          (byte) 0xff,
          (byte) 0xff,
          (byte) 0xff,
          (byte) 0xff,
          (byte) 0xff,
          (byte) 0xff
        };
    assertEquals("1bffffffffffffffff", serialise(stored));
  }
}
