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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * CN130: the genesis network magic reaches the Byron redeem-address derivation. Mainnet ({@code
 * RequiresNoMagic}) keeps the empty-attribute arm byte-for-byte; a testnet with an {@code
 * avvmDistr} gets {@code NetworkTestnet}-tagged redeem addresses (hence a different TxId).
 *
 * <p>The testnet vectors use magics that encode as a 4-byte Word32 (the only form the ledger-byron
 * overload emits; see the report: magics below 65536 need the shortest form).
 */
final class Regression_cn130_testnet_avvm_magic {

  private static final byte[] KEY = new byte[32];

  static {
    Arrays.fill(KEY, (byte) 7);
  }

  private static ByronGenesis genesis(long magic) {
    String k = Base64.getUrlEncoder().withoutPadding().encodeToString(KEY);
    return new ByronGenesis(magic, 0L, Map.of(), Map.of(k, 1_000_000L));
  }

  @Test
  void testnetMagicIsEmptyOnlyForMainnet() {
    assertEquals(OptionalLong.empty(), genesis(764_824_073L).testnetMagic());
    assertEquals(OptionalLong.of(2L), genesis(2L).testnetMagic());
    assertEquals(OptionalLong.of(1L), genesis(1L).testnetMagic());
  }

  @Test
  void mainnetAvvmOutputIsByteIdenticalToTheOneArgumentDerivation() {
    List<GenesisUtxo.Entry> es = GenesisUtxo.fromByronGenesis(genesis(764_824_073L));
    assertEquals(1, es.size());
    assertArrayEquals(ByronGenesisUtxo.redeemTxId(KEY), es.get(0).txId());
    assertArrayEquals(ByronGenesisUtxo.redeemAddress(KEY), es.get(0).address().toCbor());
  }

  @Test
  void testnetAvvmOutputCarriesTheMagicAttribute() {
    for (long magic : new long[] {1_097_911_063L, 3_000_000_000L}) {
      List<GenesisUtxo.Entry> es = GenesisUtxo.fromByronGenesis(genesis(magic));
      OptionalLong m = OptionalLong.of(magic);
      assertArrayEquals(ByronGenesisUtxo.redeemTxId(KEY, m), es.get(0).txId());
      assertArrayEquals(ByronGenesisUtxo.redeemAddress(KEY, m), es.get(0).address().toCbor());
      assertFalse(
          Arrays.equals(ByronGenesisUtxo.redeemTxId(KEY), es.get(0).txId()),
          "a testnet redeem address is not the mainnet one");
      assertArrayEquals(Blake2b.hash256(es.get(0).address().toCbor()), es.get(0).txId());
    }
  }

  @Test
  void foldSeedDerivesTheSameTestnetTxId() throws Exception {
    for (long magic : new long[] {764_824_073L, 1_097_911_063L}) {
      GenesisFoldSeed seed = GenesisFoldSeed.of(genesis(magic), null);
      Field f = GenesisFoldSeed.class.getDeclaredField("byron");
      f.setAccessible(true);
      Object entry = ((List<?>) f.get(seed)).get(0);
      Method txId = entry.getClass().getDeclaredMethod("txId");
      txId.setAccessible(true);
      byte[] expected =
          ByronGenesisUtxo.redeemTxId(KEY, genesis(magic).testnetMagic());
      assertArrayEquals(expected, (byte[]) txId.invoke(entry));
    }
    assertNotEquals(
        ByronGenesisUtxo.redeemTxId(KEY), ByronGenesisUtxo.redeemTxId(KEY, OptionalLong.of(2L)));
  }
}
