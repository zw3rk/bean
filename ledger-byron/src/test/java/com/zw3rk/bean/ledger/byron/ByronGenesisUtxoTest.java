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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Base64;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The Byron AVVM genesis-UTxO derivation (genesis-sync M8.5). Pins the redeem-address CBOR and the
 * genesis tx id ({@code Blake2b256(CBOR address)}) for the first two <b>mainnet</b> {@code
 * avvmDistr} entries — values cross-checked by the no-dangling replay (the 14,505 AVVM tx ids seed
 * a UTxO that swallows every input of mainnet Byron chunks 0–80). The base64url keys are the
 * literal {@code avvmDistr} map keys from the mainnet byron-genesis.
 */
final class ByronGenesisUtxoTest {

  // Mainnet avvmDistr key #0 and its derived address / genesis tx id.
  private static final String PK0 = "-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=";
  private static final String ADDR0 =
      "82d818582183581cccdf735b7d5cafe44e65e75a82fd4305fe7712924a8e1196fefdbddfa0021a9cbc2ffe";
  private static final String TXID0 =
      "8ee33c9906974706223d7d500d63bbee2369d7150f972757a9fdded2f706b938";

  // Mainnet avvmDistr key #1.
  private static final String PK1 = "-0Np4pyTOWF26iXWVIvu6fhz9QupwWRS2hcCaOEYlw0=";
  private static final String ADDR1 =
      "82d818582183581cb8c55416d1426377481c149101a55e8540d0a0130e8ea4b344c11254a0021a892590f1";
  private static final String TXID1 =
      "2d8208189f58f59c674fbe8f8c421f84c9060aa4b790d498c5f6083819f3e131";

  private static byte[] pk(String base64url) {
    return Base64.getUrlDecoder().decode(base64url);
  }

  @Test
  void derivesTheRedeemAddressCborForMainnetAvvmKeys() {
    assertEquals(ADDR0, HexFormat.of().formatHex(ByronGenesisUtxo.redeemAddress(pk(PK0))));
    assertEquals(ADDR1, HexFormat.of().formatHex(ByronGenesisUtxo.redeemAddress(pk(PK1))));
  }

  @Test
  void derivesTheGenesisTxIdAsBlake2b256OfTheAddress() {
    assertEquals(TXID0, HexFormat.of().formatHex(ByronGenesisUtxo.redeemTxId(pk(PK0))));
    assertEquals(TXID1, HexFormat.of().formatHex(ByronGenesisUtxo.redeemTxId(pk(PK1))));
  }

  @Test
  void buildsTheGenesisEntryWithInputAtIndexZeroAndTheFundedOutput() {
    ByronGenesisUtxo.GenesisEntry e = ByronGenesisUtxo.avvmEntry(pk(PK0), 9_999_300_000_000L);
    assertArrayEquals(HexFormat.of().parseHex(TXID0), e.input().txId(), "genesis input tx id");
    assertEquals(0, e.input().index(), "genesis output index is always 0");
    assertArrayEquals(HexFormat.of().parseHex(ADDR0), e.output().address(), "funded address");
    assertEquals(9_999_300_000_000L, e.output().coin(), "the avvmDistr balance");
  }

  @Test
  void rejectsAWrongLengthRedeemKey() {
    assertThrows(
        IllegalArgumentException.class, () -> ByronGenesisUtxo.redeemAddress(new byte[31]));
  }
}
