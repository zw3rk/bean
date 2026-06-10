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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorClient;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.UtxoParser;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import com.zw3rk.bean.wallet.state.MempoolView;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class SyncEngine {

  private static final int ADDRESS_GAP_LIMIT = 20;
  private static final HexFormat HEX = HexFormat.of();
  private static final Logger LOG = Logger.getLogger(SyncEngine.class.getName());

  /** Default cadence for background auto-refresh; matches a few Cardano slots of latency. */
  public static final java.time.Duration AUTO_SYNC_INTERVAL = java.time.Duration.ofSeconds(15);

  private final int network;
  private final WalletStore headlessStore;
  private final WalletFxStore fxStore;
  private final HdWallet wallet;
  private final String socketPath;
  private volatile boolean running;
  private volatile boolean cancelled;
  // A forced sync requested while one was already running — coalesced and run once the current
  // sync finishes (the trailing edge), so an account switch never gets dropped under the run guard.
  private volatile boolean rerunRequested;
  private long lastAttempt;
  private BeanConnection currentConnection;
  // Background auto-refresh scheduler. Confined to this instance; daemon-threaded so it never holds
  // the JVM open. Null until startAutoSync() is called.
  private java.util.concurrent.ScheduledExecutorService scheduler;

  public SyncEngine(WalletStore store, HdWallet wallet, String socketPath, int network) {
    this.headlessStore = store;
    this.fxStore = null;
    this.wallet = wallet;
    this.socketPath = socketPath;
    this.network = network;
  }

  public SyncEngine(WalletFxStore store, HdWallet wallet, String socketPath, int network) {
    this.headlessStore = null;
    this.fxStore = store;
    this.wallet = wallet;
    this.socketPath = socketPath;
    this.network = network;
  }

  public synchronized void cancel() {
    cancelled = true;
    if (currentConnection != null) {
      try {
        currentConnection.close();
      } catch (Exception ignored) {
      }
      currentConnection = null;
    }
  }

  /**
   * Begin background auto-refresh: sync now, then every {@link #AUTO_SYNC_INTERVAL}. Idempotent — a
   * second call is a no-op. Uses {@code scheduleWithFixedDelay} so a slow sync never piles up, and
   * {@link #triggerSync()} already dedups overlapping runs. Stop with {@link #stop()}.
   */
  public synchronized void startAutoSync() {
    triggerSync(); // an immediate first refresh, so the UI isn't blank until the first tick
    if (scheduler != null) return;
    scheduler =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "wallet-auto-sync");
              t.setDaemon(true);
              return t;
            });
    long secs = AUTO_SYNC_INTERVAL.toSeconds();
    scheduler.scheduleWithFixedDelay(
        this::triggerSync, secs, secs, java.util.concurrent.TimeUnit.SECONDS);
  }

  /** Stop auto-refresh and cancel any in-flight sync. Safe to call when not started. */
  public synchronized void stop() {
    if (scheduler != null) {
      scheduler.shutdownNow();
      scheduler = null;
    }
    cancel();
  }

  /** Background-cadence sync: rate-limited, skipped if one is already running. */
  public synchronized void triggerSync() {
    triggerSync(false);
  }

  /**
   * Start a sync. When {@code force} is true the 5s rate-limit is bypassed; if a sync is already
   * running, the request is remembered and re-run once it finishes (so a forced sync is never
   * dropped). Concurrent syncs are still prevented by the run guard.
   */
  public synchronized void triggerSync(boolean force) {
    if (running) {
      if (force) rerunRequested = true;
      return;
    }
    long now = System.currentTimeMillis();
    if (!force && now - lastAttempt < 5000) return;
    cancelled = false;
    lastAttempt = now;
    running = true;
    dispatch(new WalletAction.SyncStarted());
    Thread.startVirtualThread(
        () -> {
          try {
            doSync();
          } catch (Exception e) {
            LOG.log(Level.SEVERE, "sync failed: " + e.getMessage(), e);
            dispatch(new WalletAction.SyncFailed(e.getMessage()));
          } finally {
            boolean rerun;
            synchronized (this) {
              running = false;
              rerun = rerunRequested;
              rerunRequested = false;
            }
            if (rerun) {
              triggerSync(true);
            }
          }
        });
  }

  private void dispatch(WalletAction action) {
    if (fxStore != null) fxStore.dispatch(action);
    else if (headlessStore != null) headlessStore.dispatch(action);
  }

  private void doSync() {
    if (cancelled) return;
    LOG.info(() -> "sync: opening connection to " + socketPath);
    synchronized (this) {
      if (cancelled) return;
      try {
        currentConnection = BeanConnection.connect(Path.of(socketPath), 2);
      } catch (IOException e) {
        LOG.log(Level.SEVERE, "connection failed — " + e.getMessage(), e);
        dispatch(new WalletAction.SyncFailed(e.getMessage()));
        return;
      }
    }
    try (BeanConnection conn = currentConnection) {
      LOG.info("sync: connected, querying addresses...");
      doSyncWith(conn);
    } catch (IOException e) {
      LOG.log(Level.SEVERE, "connection failed — " + e.getMessage(), e);
      dispatch(new WalletAction.SyncFailed(e.getMessage()));
    } finally {
      synchronized (this) {
        currentConnection = null;
      }
    }
  }

  private void doSyncWith(BeanConnection conn) throws IOException {
    try (LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      // Keep every derivation account synced, not just the selected one, so switching accounts in
      // the sidebar is instant (the view reads already-synced data — no per-selection re-sync).
      for (int account = 0; account < WalletState.ACCOUNTS_PER_WALLET; account++) {
        if (cancelled) {
          return;
        }
        syncAccount(account, qClient);
      }
      long tipSlot = queryTipSlot(qClient);
      if (fxStore != null && !cancelled) {
        syncMempool(conn); // read the node's mempool (Pending view); FX-store only
      }
      if (!cancelled) {
        dispatch(new WalletAction.SyncFinished(tipSlot));
      }
    }
  }

  /**
   * Read the node's mempool over LocalTxMonitor and publish it for the Pending view: acquire a
   * snapshot, read its sizes, stream every held transaction, and decode each for display. Best
   * effort — a failure here must not fail the whole sync.
   */
  private void syncMempool(BeanConnection conn) {
    try {
      LocalTxMonitorClient monitor = new LocalTxMonitorClient(conn.monitorChannel());
      monitor.acquire();
      LocalTxMonitorClient.Sizes sizes = monitor.getSizes();
      List<MempoolView.Entry> entries = new ArrayList<>();
      Optional<byte[]> next;
      while ((next = monitor.nextTx()).isPresent() && !cancelled) {
        MempoolView.Entry entry = decodeMempoolEntry(next.get());
        if (entry != null) {
          entries.add(entry);
        }
      }
      monitor.release();
      fxStore.setMempool(new MempoolView(sizes.capacityBytes(), sizes.sizeBytes(), entries));
    } catch (RuntimeException e) {
      LOG.warning("mempool query failed: " + e.getMessage());
    }
  }

  /** Decode an era-wrapped GenTx into a display entry (tx id, on-wire size, total output value). */
  private static MempoolView.Entry decodeMempoolEntry(byte[] genTx) {
    try {
      byte[] standalone = unwrapGenTx(genTx);
      ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(standalone);
      long totalOut = 0;
      for (Transaction.Output output : decoded.body().outputs()) {
        totalOut += output.value().coin();
      }
      return new MempoolView.Entry(
          HEX.formatHex(ConwayTx.txId(decoded.rawBody())), standalone.length, totalOut);
    } catch (RuntimeException e) {
      LOG.warning("mempool tx decode failed: " + e.getMessage());
      return null;
    }
  }

  /**
   * Unwrap a HardFork GenTx {@code [eraIndex, innerTx]} (inner possibly CBOR-in-CBOR, tag 24) to
   * the standalone Conway transaction; a value that is already a bare standalone tx is returned
   * as-is.
   */
  private static byte[] unwrapGenTx(byte[] genTx) {
    CborReader r = new CborReader(MemorySegment.ofArray(genTx));
    if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
      r.readUInt(); // era index
      if (r.peekMajorType() == 6) { // CBOR-in-CBOR (tag 24) inner tx
        return r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
      }
      return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    return genTx;
  }

  /** Discover one account's UTxOs (external + internal chains) and publish its snapshot. */
  private void syncAccount(int account, LocalStateQueryClient qClient) {
    List<String> addresses = new ArrayList<>();
    List<CoinSelector.Utxo> allUtxos = new ArrayList<>();
    int extCount =
        discoverBatched(wallet, account, 0, addresses, allUtxos, ADDRESS_GAP_LIMIT, qClient);
    int intCount = discoverBatched(wallet, account, 1, addresses, allUtxos, 5, qClient);

    long totalLovelace = 0;
    Set<String> seen = new HashSet<>();
    Set<WalletState.UtxoEntry> entries = new LinkedHashSet<>();
    for (CoinSelector.Utxo u : allUtxos) {
      String key = HEX.formatHex(u.txId()) + "#" + u.index();
      if (seen.add(key)) {
        totalLovelace += u.lovelace();
        entries.add(
            new WalletState.UtxoEntry(
                HEX.formatHex(u.txId()),
                u.index(),
                u.lovelace(),
                u.address() != null ? HEX.formatHex(u.address()) : ""));
      }
    }
    long balance = totalLovelace;
    if (LOG.isLoggable(Level.INFO)) {
      LOG.info(
          String.format(
              "account %d: scanned %d addresses, %d UTxOs, %.6f ADA",
              account, addresses.size(), entries.size(), balance / 1_000_000.0));
    }
    if (!cancelled) {
      dispatch(new WalletAction.AccountSynced(account, balance, entries, extCount, intCount));
    }
  }

  /** Query the node's current chain tip slot (0 if unavailable). */
  private long queryTipSlot(LocalStateQueryClient qClient) {
    try {
      byte[] tipResult = qClient.query(LocalStateQueryClient.getChainPointQuery());
      if (tipResult.length > 0) {
        CborReader r = new CborReader(MemorySegment.ofArray(tipResult));
        if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
          return r.readUInt();
        }
      }
    } catch (Exception e) {
      LOG.warning("tip query failed: " + e.getMessage());
    }
    return 0;
  }

  private int discoverBatched(
      HdWallet w,
      int acct,
      int role,
      List<String> addrs,
      List<CoinSelector.Utxo> allUtxos,
      int gap,
      LocalStateQueryClient q) {
    return discoverBatched(w, acct, role, addrs, allUtxos, gap, 0, q);
  }

  private int discoverBatched(
      HdWallet w,
      int acct,
      int role,
      List<String> addrs,
      List<CoinSelector.Utxo> allUtxos,
      int gap,
      int start,
      LocalStateQueryClient q) {
    List<String> batchAddrs = new ArrayList<>(gap);
    List<byte[]> batchPayloads = new ArrayList<>(gap);
    for (int i = start; i < start + gap; i++) {
      byte[] pk = w.paymentKeyHash(acct, role, i);
      String addr = AddressBuilder.buildEnterpriseAddress(pk, network);
      Bech32.Bech32Data d = Bech32.decode(addr);
      if (d != null) {
        batchAddrs.add(addr);
        batchPayloads.add(d.data());
      }
    }

    if (batchPayloads.isEmpty()) {
      addrs.addAll(batchAddrs);
      return batchAddrs.size();
    }

    CborWriter batch = new CborWriter();
    batch.writeArrayHeader(batchPayloads.size());
    for (byte[] payload : batchPayloads) batch.writeBytes(payload);

    addrs.addAll(batchAddrs);

    try {
      byte[] result = q.query(LocalStateQueryClient.getUtxoByAddressQuery(batch.toByteArray()));
      List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(result);
      if (!utxos.isEmpty() && !cancelled) {
        allUtxos.addAll(utxos);
        return batchAddrs.size()
            + discoverBatched(w, acct, role, addrs, allUtxos, gap, start + gap, q);
      }
    } catch (Exception e) {
      LOG.warning("batch query failed: " + e.getMessage());
    }
    return batchAddrs.size();
  }
}
