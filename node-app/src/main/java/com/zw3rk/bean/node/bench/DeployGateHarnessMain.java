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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.deploy.DeployGateCheckMain;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Local proof harness for the deploy-gate check. Not an operator tool. {@code serve} binds a new
 * socket, {@code scan} reads a store, and {@code rebuild} writes a store. {@code serve} refuses a
 * socket path that already exists. {@code rebuild} refuses an {@code --out} that exists and is
 * non-empty. The operator script does not call this class.
 *
 * <p>Usage:
 *
 * <pre>
 *   serve --socket PATH --magic N --store DIR [--slot N] [--reward HEX=LOVELACE]
 *   scan  --store DIR
 *   rebuild --tables T --out DIR [--network-id N]
 * </pre>
 */
public final class DeployGateHarnessMain {

  private static final HexFormat HEX = HexFormat.of();

  private DeployGateHarnessMain() {}

  public static void main(String[] args) throws Exception {
    System.exit(run(args));
  }

  /** Runs one harness mode. Does not call {@link System#exit}. */
  public static int run(String[] args) throws Exception {
    if (args.length == 0) {
      usage();
      return 2;
    }
    try {
      return switch (args[0]) {
        case "serve" -> serve(args);
        case "scan" -> scan(args);
        case "rebuild" -> rebuild(args);
        default -> {
          usage();
          yield 2;
        }
      };
    } catch (IllegalArgumentException e) {
      // AD122: a trailing flag, a malformed value or an unknown flag is the usage error (exit 2).
      System.err.println("error: " + e.getMessage());
      usage();
      return 2;
    }
  }

  private static int serve(String[] args) throws Exception {
    Path socket = null;
    Path store = null;
    long magic = 2;
    long slot = 0;
    Map<String, Long> rewards = new LinkedHashMap<>();
    for (int i = 1; i < args.length; i++) {
      switch (args[i]) {
        case "--socket" -> socket = Path.of(CliArgs.value(args, ++i));
        case "--store" -> store = Path.of(CliArgs.value(args, ++i));
        case "--magic" -> magic = Long.parseLong(CliArgs.value(args, ++i));
        case "--slot" -> slot = Long.parseLong(CliArgs.value(args, ++i));
        case "--reward" -> {
          String[] parts = CliArgs.value(args, ++i).split("=");
          if (parts.length != 2) {
            throw new IllegalArgumentException("--reward expects HEX=LOVELACE, got " + args[i]);
          }
          rewards.put(parts[0].toLowerCase(Locale.ROOT), Long.parseLong(parts[1]));
        }
        default -> throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    if (socket == null || store == null) {
      usage();
      return 2;
    }
    // Refuse before open or bind. An existing path may be a live node's socket.
    if (Files.exists(socket) || Files.isSymbolicLink(socket)) {
      System.err.println("refusing to bind: socket path already exists: " + socket);
      return 2;
    }
    RawUtxoStore utxo = RawUtxoStore.open(store);
    long epoch = EpochSchedule.forMagic(magic).epochOf(slot);
    try (NodeToClientServer server = serveStore(socket, magic, utxo, slot, rewards)) {
      server.start();
      System.out.println("READY socket=" + socket.toAbsolutePath() + " epoch=" + epoch);
      System.out.flush();
      Thread.currentThread().join();
    } finally {
      utxo.close();
    }
    return 0;
  }

  private static int scan(String[] args) throws Exception {
    Path store = null;
    for (int i = 1; i < args.length; i++) {
      if ("--store".equals(args[i])) {
        store = Path.of(CliArgs.value(args, ++i));
      } else {
        throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    if (store == null) {
      usage();
      return 2;
    }
    try (RawUtxoStore utxo = RawUtxoStore.open(store)) {
      Optional<String> line = firstDatumHash(utxo);
      if (line.isEmpty()) {
        System.out.println("no tag-3 datum hash");
        return 1;
      }
      System.out.println(line.get());
      return 0;
    }
  }

  /**
   * Rebuild a raw store with the fixed tag-3 reader ({@code tables-v2}). Writes only {@code out},
   * and only when that path is missing or is an empty directory.
   */
  private static int rebuild(String[] args) throws Exception {
    Path tables = null;
    Path out = null;
    int networkId = 0;
    for (int i = 1; i < args.length; i++) {
      switch (args[i]) {
        case "--tables" -> tables = Path.of(CliArgs.value(args, ++i));
        case "--out" -> out = Path.of(CliArgs.value(args, ++i));
        case "--network-id" -> networkId = Integer.parseInt(CliArgs.value(args, ++i));
        default -> throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    if (tables == null || out == null) {
      usage();
      return 2;
    }
    if (outExistsAndIsNonEmpty(out)) {
      System.err.println("refusing to write: --out exists and is non-empty: " + out);
      return 2;
    }
    try (RawUtxoStore store =
        com.zw3rk.bean.node.localclient.RawUtxoBootstrap.fromTables(tables, networkId, out)) {
      System.out.println("rebuilt entries=" + store.size() + " dir=" + out.toAbsolutePath());
    }
    return 0;
  }

  /** True when {@code out} is a directory that already has an entry, or a non-empty file. */
  private static boolean outExistsAndIsNonEmpty(Path out) throws IOException {
    if (!Files.exists(out)) {
      return false;
    }
    if (Files.isDirectory(out)) {
      try (var children = Files.list(out)) {
        return children.findAny().isPresent();
      }
    }
    return Files.size(out) > 0;
  }

  /** {@code txid#ix hexhash} for the first Conway output that carries a datum hash. */
  static Optional<String> firstDatumHash(RawUtxoStore utxo) {
    final String[] found = {null};
    utxo.forEach(
        (txId, ix, value) -> {
          if (found[0] != null) {
            return;
          }
          String hash = DeployGateCheckMain.datumHashOf(value);
          if (hash != null) {
            found[0] = HEX.formatHex(txId) + "#" + ix + " " + hash;
          }
        });
    return Optional.ofNullable(found[0]);
  }

  /** A local N2C node over {@code utxo}. The caller closes {@code utxo}. */
  public static NodeToClientServer serveStore(
      Path socket, long magic, RawUtxoStore utxo, long slot, Map<String, Long> rewards)
      throws IOException {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    return new NodeToClientServer(
        socket,
        magic,
        mempool,
        new LocalStateQueryDispatcher(magic, new StoreQueryState(utxo, slot, rewards)));
  }

  private static void usage() {
    System.err.println(
        "DeployGateHarnessMain serve|scan|rebuild  (bench only; not the operator check)");
  }

  /** Serves one raw store and a fixed reward map. The tip slot selects the epoch. */
  static final class StoreQueryState implements NodeQueryState {
    private final RawUtxoStore utxo;
    private final long slot;
    private final Map<String, Long> rewards;

    StoreQueryState(RawUtxoStore utxo, long slot, Map<String, Long> rewards) {
      this.utxo = utxo;
      this.slot = slot;
      this.rewards = rewards;
    }

    @Override
    public Optional<Tip> tip() {
      return Optional.of(new Tip(Point.at(slot, new byte[32]), 1));
    }

    @Override
    public byte[] utxoByTxInCbor(byte[] txInSetCbor) {
      CborReader r = new CborReader(MemorySegment.ofArray(txInSetCbor));
      if (r.peekMajorType() == 6) {
        r.readTag();
      }
      long n = r.readArrayHeader();
      boolean indef = n < 0;
      List<byte[]> pairs = new ArrayList<>();
      // The production reply is a map, so a repeated txin answers once (ZD172).
      java.util.Set<String> seen = new java.util.HashSet<>();
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        r.readArrayHeader();
        byte[] txId = CborSegments.bytes(r.readByteString());
        long ix = r.readUInt();
        if (!seen.add(java.util.HexFormat.of().formatHex(txId) + "#" + ix)) {
          continue;
        }
        utxo.get(txId, ix)
            .ifPresent(
                value -> {
                  pairs.add(
                      new CborWriter()
                          .writeArrayHeader(2)
                          .writeBytes(txId)
                          .writeUInt(ix)
                          .toByteArray());
                  pairs.add(value);
                });
      }
      CborWriter out = new CborWriter().writeMapHeader(pairs.size() / 2);
      for (int i = 0; i < pairs.size(); i += 2) {
        out.writeEncoded(pairs.get(i)).writeEncoded(pairs.get(i + 1));
      }
      return out.toByteArray();
    }

    @Override
    public byte[] delegationsAndRewardsCbor(byte[] stakeCredSetCbor) {
      CborReader r = new CborReader(MemorySegment.ofArray(stakeCredSetCbor));
      if (r.peekMajorType() == 6) {
        r.readTag();
      }
      long n = r.readArrayHeader();
      boolean indef = n < 0;
      List<byte[]> creds = new ArrayList<>();
      List<Long> coins = new ArrayList<>();
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        byte[] cred = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        CborReader c = new CborReader(MemorySegment.ofArray(cred));
        c.readArrayHeader();
        c.readUInt();
        String hex = HEX.formatHex(CborSegments.bytes(c.readByteString()));
        Long coin = rewards.get(hex);
        if (coin != null) {
          creds.add(cred);
          coins.add(coin);
        }
      }
      CborWriter w = new CborWriter().writeArrayHeader(2);
      w.writeMapHeader(0);
      w.writeMapHeader(creds.size());
      for (int i = 0; i < creds.size(); i++) {
        w.writeEncoded(creds.get(i)).writeUInt(coins.get(i));
      }
      return w.toByteArray();
    }
  }
}
