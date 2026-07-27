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
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Input;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Output;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.TransactionView;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.UtxoParser;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class SyncEngine {

  private static final int ADDRESS_GAP_LIMIT = 20;
  private static final HexFormat HEX = HexFormat.of();
  private static final Logger LOG = Logger.getLogger(SyncEngine.class.getName());

  /** Default cadence for background auto-refresh; matches a few Cardano slots of latency. */
  public static final java.time.Duration AUTO_SYNC_INTERVAL = java.time.Duration.ofSeconds(15);

  private final int network;
  private final Consumer<WalletAction> actionSink;
  private final Consumer<MempoolView> mempoolSink;
  private final Runnable beforeMempoolPublish;
  private final HdWallet wallet;
  private final String socketPath;
  private volatile boolean running;
  private volatile boolean cancelled;
  // A forced sync requested while one was already running — coalesced and run once the current
  // sync finishes (the trailing edge), so an account switch never gets dropped under the run guard.
  private volatile boolean rerunRequested;
  private long lastAttempt;
  private NodeToClientSession currentConnection;
  // Background auto-refresh scheduler. Confined to this instance; daemon-threaded so it never holds
  // the JVM open. Null until startAutoSync() is called.
  private java.util.concurrent.ScheduledExecutorService scheduler;

  public SyncEngine(WalletStore store, HdWallet wallet, String socketPath, int network) {
    this(store::dispatch, null, () -> {}, wallet, socketPath, network);
  }

  public SyncEngine(WalletFxStore store, HdWallet wallet, String socketPath, int network) {
    this(store::dispatch, store::setMempool, () -> {}, wallet, socketPath, network);
  }

  SyncEngine(
      Consumer<WalletAction> actionSink,
      Consumer<MempoolView> mempoolSink,
      Runnable beforeMempoolPublish,
      HdWallet wallet,
      String socketPath,
      int network) {
    this.actionSink = actionSink;
    this.mempoolSink = mempoolSink;
    this.beforeMempoolPublish = beforeMempoolPublish;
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
    actionSink.accept(action);
  }

  private void doSync() {
    if (cancelled) return;
    LOG.info(() -> "sync: opening connection to " + socketPath);
    synchronized (this) {
      if (cancelled) return;
      try {
        currentConnection = NodeToClientSession.connect(Path.of(socketPath), 2);
      } catch (IOException e) {
        LOG.log(Level.SEVERE, "connection failed — " + e.getMessage(), e);
        dispatch(new WalletAction.SyncFailed(e.getMessage()));
        return;
      }
    }
    try (NodeToClientSession session = currentConnection) {
      LOG.info("sync: connected, querying addresses...");
      doSyncWith(session);
    } catch (IOException e) {
      LOG.log(Level.SEVERE, "connection failed — " + e.getMessage(), e);
      dispatch(new WalletAction.SyncFailed(e.getMessage()));
    } finally {
      synchronized (this) {
        currentConnection = null;
      }
    }
  }

  private void doSyncWith(NodeToClientSession session) throws IOException {
    // Discover every account in ONE by-address query (not ~2 per account). The node's by-address
    // lookup is a full table scan whose cost is independent of how many addresses are queried, so
    // one combined query turns a multi-second sync (a scan per account/chain) into a single scan.
    WalletScan scan = syncAllAccounts(session);
    long tipSlot = queryTipSlot(session);
    if (mempoolSink != null && !cancelled) {
      syncMempool(session, scan); // read the node's mempool (Pending view); FX-store only
    }
    if (!cancelled) {
      dispatch(new WalletAction.SyncFinished(tipSlot));
    }
  }

  /**
   * Read the node's mempool over LocalTxMonitor and publish it for the Pending view: acquire a
   * snapshot, read its sizes, stream every held transaction, and decode each for display. Best
   * effort — a failure here must not fail the whole sync.
   */
  private void syncMempool(NodeToClientSession session, WalletScan scan) {
    NodeToClientSession.Monitor monitor = session.monitor();
    boolean acquired = false;
    try {
      monitor.acquire();
      acquired = true;
      NodeToClientSession.MempoolSize sizes = monitor.size();
      List<MempoolView.Entry> entries = new ArrayList<>();
      Optional<byte[]> next;
      while ((next = monitor.nextTransaction()).isPresent() && !cancelled) {
        MempoolView.Entry entry = decodeMempoolEntry(next.get(), scan);
        if (entry != null) {
          entries.add(entry);
        }
      }
      beforeMempoolPublish.run();
      if (!cancelled) {
        mempoolSink.accept(new MempoolView(sizes.capacityBytes(), sizes.sizeBytes(), entries));
      }
    } catch (RuntimeException e) {
      LOG.warning("mempool query failed: " + e.getMessage());
    } finally {
      if (acquired) {
        try {
          monitor.release();
        } catch (RuntimeException ignored) {
          // Cancellation closes the owning session and unblocks an in-flight monitor receive.
        }
      }
    }
  }

  /**
   * Decode an era-wrapped GenTx into a mempool display entry, classified against the wallet: total
   * output value (whole tx), and — from the wallet's perspective — the net lovelace ({@code
   * +received} or {@code -(sent+fee)}), the accounts it touches, and whether it is ours at all.
   */
  private static MempoolView.Entry decodeMempoolEntry(byte[] genTx, WalletScan scan) {
    try {
      byte[] standalone = unwrapGenTx(genTx);
      TransactionView body = LedgerTransactionProjection.fromStandalone(standalone);
      String txId = HEX.formatHex(body.txId());

      long totalOut = 0;
      long myOut = 0;
      long myIn = 0;
      Set<Integer> accounts = new HashSet<>();
      // Outputs paying our addresses are value coming in; keep all outputs for the flow graph.
      List<MempoolView.Out> outputs = new ArrayList<>();
      List<Output> txOutputs = body.outputs();
      for (int i = 0; i < txOutputs.size(); i++) {
        Output output = txOutputs.get(i);
        totalOut += output.value().lovelace();
        String addrHex = HEX.formatHex(output.address());
        Integer account = scan.addrToAccount().get(addrHex);
        boolean ours = account != null;
        if (ours) {
          myOut += output.value().lovelace();
          accounts.add(account);
        }
        outputs.add(new MempoolView.Out(txId + "#" + i, addrHex, output.value().lovelace(), ours));
      }
      // Inputs that are our UTxOs are value going out; keep all input keys for the flow graph.
      List<String> inputs = new ArrayList<>();
      for (Input input : body.inputs()) {
        String key = HEX.formatHex(input.txId()) + "#" + input.index();
        inputs.add(key);
        Owned owned = scan.utxoIndex().get(key);
        if (owned != null) {
          myIn += owned.value();
          accounts.add(owned.account());
        }
      }
      boolean mine = myIn > 0 || myOut > 0;
      return new MempoolView.Entry(
          txId,
          standalone.length,
          totalOut,
          myOut - myIn, // net: + received, - (sent + fee)
          accounts,
          mine,
          inputs,
          body.fee(),
          outputs);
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

  /**
   * Discover every account's UTxOs (external + internal chains) in ONE GetUTxOByAddress query and
   * publish each account's snapshot. The node serves by-address with a full table scan whose cost
   * is independent of the number of queried addresses, so batching all accounts and both chains
   * into a single query replaces ~2 scans per account (plus gap-recursion) with one scan — the fix
   * for multi-second syncs. Covers the BIP44 gap-20 window per chain ({@link #ADDRESS_GAP_LIMIT});
   * receive indices stay low and change is always internal index 0, so this suffices for a wallet
   * that does not leave a 20-address gap of unused addresses.
   */
  private WalletScan syncAllAccounts(NodeToClientSession session) {
    // Derive every candidate address, remembering which account owns it.
    Map<String, Integer> addrToAccount = new HashMap<>();
    List<byte[]> payloads = new ArrayList<>();
    for (int account = 0; account < WalletState.ACCOUNTS_PER_WALLET; account++) {
      for (int role = 0; role <= 1; role++) {
        for (int i = 0; i < ADDRESS_GAP_LIMIT; i++) {
          Bech32.Bech32Data d =
              Bech32.decode(
                  AddressBuilder.buildEnterpriseAddress(
                      wallet.paymentKeyHash(account, role, i), network));
          if (d != null) {
            addrToAccount.putIfAbsent(HEX.formatHex(d.data()), account);
            payloads.add(d.data());
          }
        }
      }
    }

    // One query for all addresses → one node table scan.
    List<CoinSelector.Utxo> utxos;
    try {
      CborWriter batch = new CborWriter().writeArrayHeader(payloads.size());
      for (byte[] p : payloads) {
        batch.writeBytes(p);
      }
      byte[] result =
          LocalStateQueryClient.query(
              session, LocalStateQueryClient.getUtxoByAddressQuery(batch.toByteArray()));
      utxos = UtxoParser.parseUtxos(result);
    } catch (Exception e) {
      LOG.warning("address query failed: " + e.getMessage());
      return new WalletScan(addrToAccount, Map.of());
    }

    // Attribute each UTxO back to its account (by address); accumulate balances + a UTxO index
    // (key -> owning account + value) so mempool transactions can be classified against the wallet.
    Map<Integer, Set<WalletState.UtxoEntry>> byAccount = new HashMap<>();
    Map<Integer, Long> balanceByAccount = new HashMap<>();
    Map<String, Owned> utxoIndex = new HashMap<>();
    Set<String> seen = new HashSet<>();
    for (CoinSelector.Utxo u : utxos) {
      String addrHex = u.address() != null ? HEX.formatHex(u.address()) : "";
      Integer account = addrToAccount.get(addrHex);
      if (account == null) {
        continue; // not one of our addresses (defensive — the node only returns queried addresses)
      }
      String key = HEX.formatHex(u.txId()) + "#" + u.index();
      if (!seen.add(key)) {
        continue;
      }
      byAccount
          .computeIfAbsent(account, k -> new LinkedHashSet<>())
          .add(
              new WalletState.UtxoEntry(HEX.formatHex(u.txId()), u.index(), u.lovelace(), addrHex));
      balanceByAccount.merge(account, u.lovelace(), Long::sum);
      utxoIndex.put(key, new Owned(account, u.lovelace()));
    }
    LOG.info(
        "sync: queried "
            + addrToAccount.size()
            + " addresses (gap="
            + ADDRESS_GAP_LIMIT
            + "), node returned "
            + utxos.size()
            + " UTxOs, matched "
            + utxoIndex.size()
            + " to our addresses; per-account="
            + balanceByAccount);

    // Publish each account's snapshot — including empty ones, so a drained account resets to zero.
    for (int account = 0; account < WalletState.ACCOUNTS_PER_WALLET; account++) {
      if (cancelled) {
        return new WalletScan(addrToAccount, utxoIndex);
      }
      Set<WalletState.UtxoEntry> entries = byAccount.getOrDefault(account, Set.of());
      long balance = balanceByAccount.getOrDefault(account, 0L);
      dispatch(
          new WalletAction.AccountSynced(
              account, balance, entries, ADDRESS_GAP_LIMIT, ADDRESS_GAP_LIMIT));
    }
    return new WalletScan(addrToAccount, utxoIndex);
  }

  /** What a sync learned about the wallet, used to classify mempool transactions against it. */
  private record WalletScan(Map<String, Integer> addrToAccount, Map<String, Owned> utxoIndex) {}

  /** A UTxO the wallet owns: which account it belongs to and its lovelace value. */
  private record Owned(int account, long value) {}

  /** Query the node's current chain tip slot (0 if unavailable). */
  private long queryTipSlot(NodeToClientSession session) {
    try {
      byte[] tipResult =
          LocalStateQueryClient.query(session, LocalStateQueryClient.getChainPointQuery());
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
}
