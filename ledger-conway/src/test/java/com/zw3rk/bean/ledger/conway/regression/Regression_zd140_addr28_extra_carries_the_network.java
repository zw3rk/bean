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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * ZD140: a compact ada-only output (MemPack {@code TxOut} tag 2) packs its network in bit 1 of the
 * {@code Addr28Extra}'s last word: set for Mainnet, clear for Testnet (cardano-ledger {@code
 * 9df9f98c}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:132} {@code
 * decodeAddress28}, {@code :265-268} {@code encodeAddress28}). The decoder ignored it and stamped
 * the caller's network id into the address header.
 */
final class Regression_zd140_addr28_extra_carries_the_network {

  /** tag 2, key staking credential, Addr28Extra with the given w3 low bits, 1 ADA coin. */
  private static MemorySegment output(long w3Low) {
    ByteBuffer out = ByteBuffer.allocate(1 + 1 + 28 + 32 + 1 + 1).order(ByteOrder.LITTLE_ENDIAN);
    out.put((byte) 2);
    out.put((byte) 1); // stake credential tag: KeyHashObj
    out.put(new byte[28]);
    out.putLong(0).putLong(0).putLong(0).putLong(w3Low);
    out.put((byte) 0); // CompactForm Coin tag
    out.put((byte) 0x01); // VarLen 1
    return MemorySegment.ofArray(out.array());
  }

  private static int headerNetwork(MemorySegment output, int callerNetworkId) {
    return MemPackTxOut.addressOf(output, callerNetworkId)[0] & 0x0F;
  }

  @Test
  void theMainnetBitMakesAMainnetAddressWhateverTheCallerSays() {
    MemorySegment mainnet = output(0b11L); // key payment credential + Mainnet
    assertEquals(1, headerNetwork(mainnet, 0));
    assertEquals(1, headerNetwork(mainnet, 1));
  }

  @Test
  void aClearMainnetBitMakesATestnetAddressWhateverTheCallerSays() {
    MemorySegment testnet = output(0b01L); // key payment credential + Testnet
    assertEquals(0, headerNetwork(testnet, 0));
    assertEquals(0, headerNetwork(testnet, 1));
  }
}
