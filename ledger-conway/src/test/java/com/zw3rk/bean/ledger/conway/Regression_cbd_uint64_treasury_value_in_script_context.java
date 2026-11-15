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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.Builtins;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Upstream hands a Plutus V3 script the declared {@code current_treasury_value} as {@code Just
 * <Integer>} of the unsigned {@code Word64} value (cardano-ledger {@code a8202cd7f3},
 * Conway/TxBody.hs:254 decodes a {@code Coin}). A declared 2^63 must reach the script as the
 * integer 9223372036854775808 -- not as {@code Nothing} and not as a negative number.
 */
final class Regression_cbd_uint64_treasury_value_in_script_context {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] IN_TXID = filled(32, 0xAA);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction decoded(boolean withTreasury, long treasury) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(withTreasury ? 4 : 3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(IN_TXID)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.uniform(0x61))
            .writeUInt(1)
            .writeUInt(800_000)
            .writeUInt(2)
            .writeUInt(200_000);
    if (withTreasury) {
      w.writeUInt(21).writeUInt(treasury);
    }
    return ConwayTx.decodeBody(w.toByteArray());
  }

  private static String contextHex(Transaction tx) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND,
            0,
            new byte[0],
            Builtins.encodeCborInteger(BigInteger.valueOf(7)),
            1000,
            1000);
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(Builtins.encodeCborInteger(BigInteger.valueOf(42))),
            List.of(redeemer));
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            new Transaction.Input(IN_TXID, 0),
            new UtxoEntry(1000, Credential.scriptHash(filled(28, 0xEE)), MultiAsset.EMPTY));
    return HEX.formatHex(
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V3, redeemer, tx, ws, utxo));
  }

  @Test
  void aDeclaredTreasuryOfTwoPow63ReachesTheScriptAsTheUnsignedInteger() {
    // Plutus Data integer 2^63 is the CBOR unsigned 1b8000000000000000 (it fits a Word64).
    assertTrue(contextHex(decoded(true, Long.MIN_VALUE)).contains("1b8000000000000000"));
  }

  @Test
  void aDeclaredTreasuryOfUint64MaxIsJustNotNothing() {
    String with = contextHex(decoded(true, -1L));
    assertTrue(with.contains("1bffffffffffffffff"), with);
  }

  @Test
  void anUndeclaredTreasuryIsNothingAndCarriesNoInteger() {
    String without = contextHex(decoded(false, 0));
    assertTrue(!without.contains("1b8000000000000000") && !without.contains("1bffffffffffffffff"));
  }
}
