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
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import com.zw3rk.bean.wallet.state.TxHistory;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import com.zw3rk.bean.wallet.state.WalletState;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Follows the node's chain over N2C LocalChainSync (mux 5) to build the wallet's confirmed
 * transaction history ({@link ChainHistory}) — so the Transactions view can show live confirmation
 * depth and the flow graph can show multi-hop chains. Reuses the chain-sync {@link
 * ChainSyncClient}; LocalChainSync's RollForward carries the whole block (tag-24 wrapped) rather
 * than a header.
 *
 * <p>Runs its own long-lived connection on a daemon thread (the protocol holds the connection open,
 * following the tip), independent of {@link SyncEngine}'s short per-sync connections. It intersects
 * at the node's current tip and follows forward, so it captures the wallet's activity from now on
 * (confirmations for new transactions, the forward flow graph); pre-existing UTxOs remain roots
 * from the network until deeper history is fetched. Reconnects with a backoff; {@link #stop} ends
 * it.
 */
public final class ChainFollower {

  private static final int ADDRESS_GAP = 20;
  private static final int MAX_BLOCKS = 4096; // bounded window of wallet-active blocks of history
  private static final long RECONNECT_MS = 5000;
  private static final HexFormat HEX = HexFormat.of();
  private static final Logger LOG = Logger.getLogger(ChainFollower.class.getName());

  private final WalletFxStore store;
  private final HdWallet wallet;
  private final String socketPath;
  private final int network;

  private final Map<String, Integer> ourAddrToAccount = new HashMap<>();
  // Owned across reconnects: a connection drop must not wipe the accumulated history. Touched only
  // on the single follow thread.
  private ChainHistory history;
  private int lastSavedTxCount = -1; // persist only when the transaction set actually changes
  private volatile boolean running;
  private volatile BeanConnection connection;
  private Thread thread;
  // Per-wallet, per-network on-disk index, so history survives a restart (see WalletTxIndex). Keyed
  // by the first payment key hash — stable for a given wallet seed, independent of the network.
  private final Path indexPath;

  public ChainFollower(WalletFxStore store, HdWallet wallet, String socketPath, int network) {
    this.store = store;
    this.wallet = wallet;
    this.socketPath = socketPath;
    this.network = network;
    this.indexPath =
        Path.of(
            System.getProperty("user.home"),
            ".cardano-bean",
            "wallet-index",
            network + "-" + HEX.formatHex(wallet.paymentKeyHash(0, 0, 0)) + ".cbor");
  }

  /** Derive our addresses and start following on a daemon thread. Idempotent. */
  public synchronized void start() {
    if (running) {
      return;
    }
    deriveAddresses();
    running = true;
    thread = new Thread(this::followLoop, "wallet-chain-follower");
    thread.setDaemon(true);
    thread.start();
  }

  /** Stop following and close the connection. Safe to call when not started. */
  public synchronized void stop() {
    running = false;
    BeanConnection c = connection;
    if (c != null) {
      try {
        c.close();
      } catch (RuntimeException ignored) {
        // already closing
      }
    }
  }

  private void deriveAddresses() {
    for (int account = 0; account < WalletState.ACCOUNTS_PER_WALLET; account++) {
      for (int role = 0; role <= 1; role++) {
        for (int i = 0; i < ADDRESS_GAP; i++) {
          Bech32.Bech32Data d =
              Bech32.decode(
                  AddressBuilder.buildEnterpriseAddress(
                      wallet.paymentKeyHash(account, role, i), network));
          if (d != null) {
            ourAddrToAccount.putIfAbsent(HEX.formatHex(d.data()), account);
          }
        }
      }
    }
  }

  private void followLoop() {
    while (running) {
      try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), 2)) {
        connection = conn;
        Point tip = queryChainPoint(conn);
        if (tip == null) {
          sleep();
          continue;
        }
        // Create the history once and reuse it across reconnects so a dropped connection keeps the
        // accumulated transactions; on reconnect we re-intersect at the current tip and append (any
        // gap during the outage is skipped — acceptable over the stable local socket). On first
        // creation, resume from the persisted index so history survives a wallet restart too (the
        // gap since the last run is skipped — to be backfilled later via the bean-index).
        if (history == null) {
          TxHistory preloaded = WalletTxIndex.load(indexPath);
          LOG.info(
              "wallet history index: path="
                  + indexPath
                  + " exists="
                  + java.nio.file.Files.isRegularFile(indexPath)
                  + " preloaded="
                  + preloaded.txs().size()
                  + " txs, "
                  + preloaded.knownValues().size()
                  + " known");
          history = new ChainHistory(ourAddrToAccount, seedUtxoValues(), MAX_BLOCKS, preloaded);
          lastSavedTxCount = preloaded.txs().size();
          if (!preloaded.txs().isEmpty()) {
            store.setTxHistory(history.snapshot()); // show the persisted history immediately
          }
        }
        ChainSyncClient cs = new ChainSyncClient(conn.chainSyncChannel());
        if (!(cs.findIntersect(List.of(tip)) instanceof ChainSyncMessage.IntersectFound)) {
          sleep(); // the node doesn't have our tip point (rare); retry
          continue;
        }
        boolean positioned = false;
        while (running) {
          ChainSyncMessage msg = cs.requestNext();
          if (msg instanceof ChainSyncMessage.RollForward rf) {
            onRollForward(rf);
          } else if (msg instanceof ChainSyncMessage.RollBackward rb) {
            if (positioned) {
              history.rollbackTo(rb.point().slotNo());
              TxHistory snap = history.snapshot();
              store.setTxHistory(snap);
              persistIfChanged(snap);
            } else {
              positioned = true; // initial cursor rollback to the intersection — not a reorg
            }
          } else if (msg instanceof ChainSyncMessage.Done) {
            break;
          }
        }
      } catch (Exception e) {
        if (!running) {
          return;
        }
        LOG.warning("chain follower (reconnecting): " + e.getMessage());
        sleep();
      } finally {
        connection = null;
      }
    }
  }

  private void onRollForward(ChainSyncMessage.RollForward rf) {
    byte[] block = unwrapBlock(rf.header());
    BlockView view = BlockView.decode(block);
    if (!view.isConway()) {
      return; // only the Conway tip is followed
    }
    history.applyBlock(
        view.header().blockNo(),
        view.header().slot(),
        ConwayBlockBody.decode(view.bodySegments()),
        rf.tip().blockNo());
    TxHistory snap = history.snapshot();
    store.setTxHistory(snap);
    persistIfChanged(snap);
  }

  /**
   * Persist the index only when the set of transactions changed (a new wallet-relevant tx, or a
   * rollback dropping one) — not on every block, whose only change is the advancing tip. Runs on
   * the follow thread, so the immutable snapshot is read without contention.
   */
  private void persistIfChanged(TxHistory snap) {
    if (snap.txs().size() != lastSavedTxCount) {
      WalletTxIndex.save(indexPath, snap);
      lastSavedTxCount = snap.txs().size();
    }
  }

  /** The node's current chain point, to intersect at, or {@code null} if unavailable/at origin. */
  private static Point queryChainPoint(BeanConnection conn) {
    try (LocalStateQueryClient q = new LocalStateQueryClient(conn.queryChannel())) {
      byte[] res = q.query(LocalStateQueryClient.getChainPointQuery());
      CborReader r = new CborReader(MemorySegment.ofArray(res));
      if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
        long slot = r.readUInt();
        byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
        return Point.at(slot, hash);
      }
    } catch (Exception e) {
      LOG.warning("chain-point query failed: " + e.getMessage());
    }
    return null;
  }

  /** Seed the history's known-UTxO set from the wallet's current UTxOs across all accounts. */
  private Map<String, Long> seedUtxoValues() {
    Map<String, Long> seed = new HashMap<>();
    WalletState s = store.current();
    for (int account = 0; account < WalletState.ACCOUNTS_PER_WALLET; account++) {
      for (WalletState.UtxoEntry u : s.account(account).utxos()) {
        seed.put(u.txIdHex() + "#" + u.index(), u.lovelace());
      }
    }
    return seed;
  }

  /** Unwrap a CBOR-in-CBOR (tag 24) wrapped block; a bare block is returned unchanged. */
  private static byte[] unwrapBlock(byte[] payload) {
    CborReader r = new CborReader(MemorySegment.ofArray(payload));
    if (r.peekMajorType() == 6) {
      return r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
    }
    return payload;
  }

  private void sleep() {
    try {
      Thread.sleep(RECONNECT_MS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
