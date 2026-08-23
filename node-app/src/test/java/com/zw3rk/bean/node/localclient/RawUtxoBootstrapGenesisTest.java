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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.genesis.GenesisUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link RawUtxoBootstrap#fromGenesis} — the snapshot-less <b>off-heap</b> UTxO seed for a fresh
 * {@code create-testnet-data} network (e.g. the magic-164 Leios testnet) whose funds live in the
 * Shelley-genesis {@code initialFunds} rather than a Mithril snapshot. This is the off-heap-LSM
 * successor (ADR-0022) to the retired heap {@code SnapshotUtxo.fromGenesis}, ported when the
 * leios-m8 branch was rebased onto master's off-heap-only UTxO path. Proves the genesis seed lands
 * in a {@link RawUtxoStore} that serves the exact {@code query utxo} bytes by {@code (txId, ix)}.
 */
final class RawUtxoBootstrapGenesisTest {

  // A faucet (enterprise) + a base address from a real create-testnet-data genesis — the hex of the
  // raw serialiseAddr bytes, exactly as initialFunds keys appear (GenesisUtxo.fromShelleyInitialFunds).
  private static final String FAUCET_ADDR =
      "60353dfa8f7a333c0f4428730951eb48a0e194a4725616752a079127dd";
  private static final long FAUCET_COIN = 30_000_000_000_000_000L;
  private static final String BASE_ADDR =
      "004b27a251d23c51a361ca99fc6cf088e723cda9ff10cf49b1dfc858f5"
          + "5e83190aa60e7892f18628a79fda535ef804b8e927ce7463224aa567";
  private static final long BASE_COIN = 900_000_000L;

  @Test
  void buildsAQueryableOffHeapStoreFromGenesisInitialFunds(@TempDir Path dir) throws IOException {
    Map<String, Long> funds = new LinkedHashMap<>();
    funds.put(FAUCET_ADDR, FAUCET_COIN);
    funds.put(BASE_ADDR, BASE_COIN);
    List<GenesisUtxo.ShelleyEntry> genesis = GenesisUtxo.fromShelleyInitialFunds(funds);
    assertEquals(2, genesis.size(), "two funded genesis outputs");

    try (RawUtxoStore store = RawUtxoBootstrap.fromGenesis(genesis, dir)) {
      assertEquals(2, store.size(), "both genesis UTxOs are in the off-heap store");

      GenesisUtxo.ShelleyEntry faucet = genesis.get(0);
      Optional<byte[]> got = store.get(faucet.txId(), faucet.outputIndex());
      assertTrue(got.isPresent(), "the faucet genesis UTxO is present by its (txId, ix)");
      assertArrayEquals(
          faucet.conwayTxOut(),
          got.orElseThrow(),
          "and serves its exact Conway TxOut bytes (what query utxo returns)");

      GenesisUtxo.ShelleyEntry base = genesis.get(1);
      assertTrue(
          store.contains(base.txId(), base.outputIndex()), "the base-address genesis UTxO is too");

      // An input that was never funded is absent.
      assertFalse(store.contains(new byte[32], 0), "an unfunded input is absent");
    }
  }
}
