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
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * A deliberately-scoped, persistent index of the wallet's followed transaction history. It is the
 * wallet's own tiny on-disk store — <em>not</em> a general indexer (that is a separate component):
 * it holds only the {@link TxHistory} the {@link ChainFollower} has accumulated, so the flow graph
 * and confirmations survive a restart instead of resetting to "from now on".
 *
 * <p>Serialized with our own CBOR codec (no extra dependency), keyed per wallet + network. The
 * {@link #encode}/{@link #decode} round trip is the pure, unit-tested core; {@link #load}/{@link
 * #save} add atomic file I/O around it (a corrupt or absent file decodes to {@link TxHistory#EMPTY}
 * rather than failing).
 *
 * <p>Format (CBOR): {@code [ version, tipBlockNo, [tx…], {knownValues} ]} where a tx is {@code
 * [txId, blockNo, fee, net, [accounts], [inputs], [out…]]} and an out is {@code [key, address,
 * lovelace, ours]}. {@code net} is signed (sends are negative); the rest are non-negative.
 */
public final class WalletTxIndex {

  private static final long VERSION = 1;
  private static final Logger LOG = Logger.getLogger(WalletTxIndex.class.getName());

  private WalletTxIndex() {}

  /** Encode a history snapshot to CBOR bytes. */
  public static byte[] encode(TxHistory h) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4);
    w.writeUInt(VERSION);
    w.writeUInt(h.tipBlockNo());

    List<TxHistory.Tx> txs = h.txs();
    w.writeArrayHeader(txs.size());
    for (TxHistory.Tx t : txs) {
      w.writeArrayHeader(7);
      w.writeText(t.txId());
      w.writeUInt(t.blockNo());
      w.writeUInt(t.fee());
      w.writeInt(t.netLovelace()); // signed: a send is negative
      w.writeArrayHeader(t.accounts().size());
      for (int a : t.accounts()) {
        w.writeUInt(a);
      }
      w.writeArrayHeader(t.inputs().size());
      for (String in : t.inputs()) {
        w.writeText(in);
      }
      w.writeArrayHeader(t.outputs().size());
      for (MempoolView.Out o : t.outputs()) {
        w.writeArrayHeader(4);
        w.writeText(o.key());
        w.writeText(o.addressHex());
        w.writeUInt(o.lovelace());
        w.writeBool(o.ours());
      }
    }

    Map<String, Long> known = h.knownValues();
    w.writeMapHeader(known.size());
    for (Map.Entry<String, Long> e : known.entrySet()) {
      w.writeText(e.getKey());
      w.writeUInt(e.getValue());
    }
    return w.toByteArray();
  }

  /** Decode CBOR bytes back into a history snapshot (inverse of {@link #encode}). */
  public static TxHistory decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    r.readArrayHeader(); // top-level [version, tip, txs, known]
    r.readUInt(); // version (only 1 exists today)
    long tip = r.readUInt();

    long n = r.readArrayHeader();
    List<TxHistory.Tx> txs = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader(); // tx tuple
      String txId = r.readTextString();
      long blockNo = r.readUInt();
      long fee = r.readUInt();
      long net = r.readInt();
      Set<Integer> accounts = new LinkedHashSet<>();
      long na = r.readArrayHeader();
      for (long j = 0; j < na; j++) {
        accounts.add((int) r.readUInt());
      }
      List<String> inputs = new ArrayList<>();
      long ni = r.readArrayHeader();
      for (long j = 0; j < ni; j++) {
        inputs.add(r.readTextString());
      }
      List<MempoolView.Out> outputs = new ArrayList<>();
      long no = r.readArrayHeader();
      for (long j = 0; j < no; j++) {
        r.readArrayHeader(); // out tuple
        String key = r.readTextString();
        String address = r.readTextString();
        long lovelace = r.readUInt();
        boolean ours = r.readBool();
        outputs.add(new MempoolView.Out(key, address, lovelace, ours));
      }
      txs.add(new TxHistory.Tx(txId, blockNo, fee, net, accounts, inputs, outputs));
    }

    Map<String, Long> known = new HashMap<>();
    long m = r.readMapHeader();
    for (long i = 0; i < m; i++) {
      String key = r.readTextString();
      known.put(key, r.readUInt());
    }
    return new TxHistory(tip, txs, known);
  }

  /**
   * Load the persisted history from {@code file}, or {@link TxHistory#EMPTY} if absent/unreadable.
   */
  public static TxHistory load(Path file) {
    try {
      if (!Files.isRegularFile(file)) {
        return TxHistory.EMPTY;
      }
      return decode(Files.readAllBytes(file));
    } catch (IOException | RuntimeException e) {
      LOG.warning("wallet index unreadable, starting fresh: " + e.getMessage());
      return TxHistory.EMPTY;
    }
  }

  /**
   * Persist the history to {@code file} atomically (write a temp file, then move it into place).
   */
  public static void save(Path file, TxHistory h) {
    try {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.write(tmp, encode(h));
      try {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException atomicUnsupported) {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException e) {
      LOG.warning("could not persist wallet index: " + e.getMessage());
    }
  }
}
