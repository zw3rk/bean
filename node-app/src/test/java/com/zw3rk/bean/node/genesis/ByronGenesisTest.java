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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.byron.ByronAddress;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Parse the real Preview byron-genesis funding (M8.8/M8.0c) — the source of the from-genesis
 * initial UTxO. Grounds: the genesis funding total (a known invariant), and that every funded key
 * is a CRC-valid Byron address (exercising the {@link ByronAddress} codec on 8 real genesis
 * addresses).
 */
final class ByronGenesisTest {

  private static String json(String path) throws IOException {
    try (InputStream in = ByronGenesisTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + path + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static ByronGenesis previewByron() throws IOException {
    return ByronGenesis.parse(json("/genesis/preview-byron-genesis.json"));
  }

  @Test
  void parsesFundingTotals() throws IOException {
    ByronGenesis g = previewByron();
    assertEquals(2, g.protocolMagic(), "Preview protocol magic");
    assertEquals(8, g.nonAvvmBalances().size());
    assertEquals(
        30_000_000_000_000_000L, g.totalGenesisLovelace(), "Preview genesis non-AVVM funding");
  }

  @Test
  void everyGenesisAddressIsACrcValidByronAddress() throws IOException {
    var addresses = previewByron().fundedAddresses(); // throws if any is not CRC-valid
    assertEquals(8, addresses.size());
    for (ByronAddress a : addresses) {
      assertTrue(a.crcValid(), "genesis funding address must be a CRC-valid Byron address");
    }
  }

  @Test
  void genesisFundingIsBelowTheMaxLovelaceSupply() throws IOException {
    // 30e15 funded at genesis + the remaining reserves = the 45e15 maxLovelaceSupply (shelley).
    ByronGenesis byron = previewByron();
    ShelleyGenesis shelley = ShelleyGenesis.parse(json("/genesis/preview-shelley-genesis.json"));
    assertTrue(byron.totalGenesisLovelace() < shelley.maxLovelaceSupply());
    assertEquals(45_000_000_000_000_000L, shelley.maxLovelaceSupply());
  }
}
