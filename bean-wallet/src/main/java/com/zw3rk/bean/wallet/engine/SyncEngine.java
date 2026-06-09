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
package com.zw3rk.bean.wallet.engine;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import com.zw3rk.bean.wallet.state.WalletAction;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import com.zw3rk.bean.wallet.state.WalletStore;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Syncs wallet state from the node: discovers addresses, fetches UTxOs.
 * Uses a single connection. On failure, closes and reconnects.
 */
public final class SyncEngine {

  private static final int ADDRESS_GAP_LIMIT = 20;
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;

  private final WalletStore headlessStore;
  private final WalletFxStore fxStore;
  private final HdWallet wallet;
  private final String socketPath;
  private boolean running;
  private long lastAttempt;

  public synchronized void triggerSync() {
    if (running) return;
    long now = System.currentTimeMillis();
    if (now - lastAttempt < 5000) return; // 5s backoff
    lastAttempt = now;
    running = true;
    dispatch(new WalletAction.InitiateSync());
    Thread.startVirtualThread(() -> {
      try {
        doSync();
      } catch (Exception e) {
        System.err.println("[wallet] sync failed: " + e.getMessage());
        dispatch(new WalletAction.SyncFailed(e.getMessage()));
      } finally {
        running = false;
      }
    });
  }

  public SyncEngine(WalletStore store, HdWallet wallet, String socketPath) {
    this.headlessStore = store;
    this.fxStore = null;
    this.wallet = wallet;
    this.socketPath = socketPath;
  }

  public SyncEngine(WalletFxStore store, HdWallet wallet, String socketPath) {
    this.headlessStore = null;
    this.fxStore = store;
    this.wallet = wallet;
    this.socketPath = socketPath;
  }

  private void dispatch(WalletAction action) {
    if (fxStore != null) fxStore.dispatch(action);
    else if (headlessStore != null) headlessStore.dispatch(action);
  }

  private void doSync() {
    System.out.printf("[wallet] sync: opening connection to %s...%n", socketPath);
    try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), 2)) {
      System.out.println("[wallet] sync: connected, querying addresses...");
      doSyncWith(conn);
    } catch (IOException e) {
      System.err.println("[wallet] sync: connection failed — " + e.getMessage());
      dispatch(new WalletAction.SyncFailed(e.getMessage()));
    }
  }

  private void doSyncWith(BeanConnection conn) throws IOException {
    try (LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      List<String> addresses = new ArrayList<>();
      List<CoinSelector.Utxo> allUtxos = new ArrayList<>();
      int extCount = discoverBatched(wallet, 0, 0, addresses, allUtxos, ADDRESS_GAP_LIMIT, qClient);
      int intCount = discoverBatched(wallet, 0, 1, addresses, allUtxos, 5, qClient);

      System.out.printf("[wallet] scanned %d addresses, found %d UTxOs%n",
          addresses.size(), allUtxos.size());

      long totalLovelace = 0;
      Set<WalletState.UtxoEntry> entries = new HashSet<>();
      HexFormat hex = HexFormat.of();
      for (CoinSelector.Utxo u : allUtxos) {
        totalLovelace += u.lovelace();
        entries.add(new WalletState.UtxoEntry(
            hex.formatHex(u.txId()), u.index(), u.lovelace(), ""));
      }
      System.out.printf("[wallet] balance: %.6f ADA%n", totalLovelace / 1_000_000.0);

      // Query tip
      long tipSlot = 0;
      try (LocalStateQueryClient tipClient = new LocalStateQueryClient(conn.queryChannel())) {
        byte[] tipResult = tipClient.query(LocalStateQueryClient.getChainPointQuery());
        if (tipResult.length > 0) {
          CborReader r = new CborReader(MemorySegment.ofArray(tipResult));
          if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
            tipSlot = r.readUInt();
          }
        }
      } catch (Exception e) {
        System.out.println("[wallet] tip query failed: " + e.getMessage());
      }

      dispatch(new WalletAction.SyncComplete(
          totalLovelace, entries, tipSlot, extCount, intCount));
      System.out.printf("[wallet] sync complete — slot %d, %d UTxOs%n", tipSlot, entries.size());
    }
  }

  private int discoverBatched(HdWallet w, int acct, int role,
      List<String> addrs, List<CoinSelector.Utxo> allUtxos, int gap, LocalStateQueryClient q) {
    return discoverBatched(w, acct, role, addrs, allUtxos, gap, 0, q);
  }

  private int discoverBatched(HdWallet w, int acct, int role,
      List<String> addrs, List<CoinSelector.Utxo> allUtxos, int gap, int start,
      LocalStateQueryClient q) {
    int count = 0;
    for (int i = start; i < start + gap; i++) {
      byte[] pk = w.paymentKeyHash(acct, role, i);
      addrs.add(AddressBuilder.buildEnterpriseAddress(pk, NETWORK));
      count++;
    }

    CborWriter batch = new CborWriter();
    int valid = 0;
    for (int i = start; i < start + gap; i++) {
      byte[] pk = w.paymentKeyHash(acct, role, i);
      Bech32.Bech32Data d = Bech32.decode(
          AddressBuilder.buildEnterpriseAddress(pk, NETWORK));
      if (d != null) valid++;
    }
    if (valid == 0) return count;
    batch.writeArrayHeader(valid);
    for (int i = start; i < start + gap; i++) {
      byte[] pk = w.paymentKeyHash(acct, role, i);
      Bech32.Bech32Data d = Bech32.decode(
          AddressBuilder.buildEnterpriseAddress(pk, NETWORK));
      if (d != null) batch.writeBytes(d.data());
    }

    try {
      byte[] result = q.query(LocalStateQueryClient.getUtxoByAddressQuery(batch.toByteArray()));
      List<CoinSelector.Utxo> utxos = parseUtxos(result);
      if (!utxos.isEmpty()) {
        allUtxos.addAll(utxos);
        return count + discoverBatched(w, acct, role, addrs, allUtxos, gap, start + gap, q);
      }
    } catch (Exception e) {
      System.err.println("[wallet] batch query failed: " + e.getMessage());
    }
    return count;
  }

  private static List<CoinSelector.Utxo> parseUtxos(byte[] result) {
    List<CoinSelector.Utxo> utxos = new ArrayList<>();
    if (result.length == 0) return utxos;
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader();
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      byte[] txId = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      int index = (int) r.readUInt();
      long coin = extractCoin(r);
      utxos.add(new CoinSelector.Utxo(txId, index, coin, 60));
    }
    return utxos;
  }

  private static long extractCoin(CborReader r) {
    if (r.peekMajorType() == 5) {
      long m = r.readMapHeader();
      boolean mindef = m < 0;
      for (long j = 0; mindef ? !r.tryReadBreak() : j < m; j++) {
        if (r.readUInt() == 1) return r.readUInt();
        r.skipValue();
      }
      return 0;
    }
    r.readArrayHeader();
    r.skipValue();
    return r.readUInt();
  }
}
