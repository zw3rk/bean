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
package com.zw3rk.bean.node.deploy;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only deploy gate. {@code check} queries a node's N2C socket and Koios, then prints AFFECTED
 * or NOT AFFECTED. {@code serve} is a local node over a raw UTxO store, used to prove the check. It
 * does not submit, and it does not re-seed.
 *
 * <p>Usage:
 *
 * <pre>
 *   check --socket PATH --network preview|preprod|mainnet
 *         --stake-address ADDR --tx-in TXID#IX [--era 6|7] [--koios URL] [--magic N]
 *   serve --socket PATH --magic N --store DIR [--slot N] [--reward HEX=LOVELACE]
 *   scan  --store DIR
 * </pre>
 */
public final class DeployGateCheckMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final int CONWAY_ERA = 6;

  private DeployGateCheckMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      usage();
      System.exit(2);
    }
    int code =
        switch (args[0]) {
          case "check" -> check(args);
          case "serve" -> serve(args);
          case "scan" -> scan(args);
          case "rebuild" -> rebuild(args);
          default -> {
            usage();
            yield 2;
          }
        };
    System.exit(code);
  }

  private static int check(String[] args) throws Exception {
    Path socket = null;
    String network = "preview";
    long magic = -1;
    int era = CONWAY_ERA;
    String koios = null;
    List<String> stakes = new ArrayList<>();
    List<String> txIns = new ArrayList<>();
    for (int i = 1; i < args.length; i++) {
      switch (args[i]) {
        case "--socket" -> socket = Path.of(args[++i]);
        case "--network" -> network = args[++i];
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--era" -> era = Integer.parseInt(args[++i]);
        case "--koios" -> koios = args[++i];
        case "--stake-address" -> stakes.add(args[++i]);
        case "--tx-in" -> txIns.add(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    if (socket == null || stakes.isEmpty() || txIns.isEmpty()) {
      usage();
      return 2;
    }
    if (magic < 0) {
      magic = defaultMagic(network);
    }
    if (koios == null) {
      koios = defaultKoios(network);
    }
    boolean mainnet = magic == 764824073L;
    List<byte[]> stakeHashes = new ArrayList<>();
    for (String stake : stakes) {
      byte[] hash =
          StakeAddress.keyHash(stake)
              .orElseThrow(() -> new IllegalArgumentException("not a key stake address: " + stake));
      stakeHashes.add(hash);
    }
    try (NodeToClientSession session =
        NodeToClientSession.connect(socket, magic, Duration.ofSeconds(10))) {
      long epoch = readEpoch(session, era);
      List<DeployGateCheck.RewardSample> rewards = new ArrayList<>();
      for (int i = 0; i < stakes.size(); i++) {
        long node = readReward(session, era, stakeHashes.get(i));
        long expected = koiosReward(koios, stakes.get(i), epoch);
        rewards.add(new DeployGateCheck.RewardSample(stakes.get(i), node, expected));
      }
      List<DeployGateCheck.DatumSample> data = new ArrayList<>();
      for (String txIn : txIns) {
        String[] parts = txIn.split("#");
        if (parts.length != 2) {
          throw new IllegalArgumentException("tx-in must be txid#ix: " + txIn);
        }
        byte[] txId = HEX.parseHex(parts[0]);
        long ix = Long.parseLong(parts[1]);
        String nodeHash = readDatumHash(session, era, txId, ix);
        String koiosHash = koiosDatumHash(koios, parts[0], ix);
        data.add(new DeployGateCheck.DatumSample(txIn, nodeHash, koiosHash));
      }
      return report(epoch, rewards, data, mainnet);
    }
  }

  static int report(
      long epoch,
      List<DeployGateCheck.RewardSample> rewards,
      List<DeployGateCheck.DatumSample> data,
      boolean ignored) {
    DeployGateCheck.Status rewardStatus = DeployGateCheck.rewards(rewards);
    DeployGateCheck.Status datumStatus = DeployGateCheck.datumHashes(data);
    System.out.println("epoch " + epoch);
    System.out.println("FEE-POT-UNDERCREDIT: " + rewardStatus.label());
    for (DeployGateCheck.RewardSample sample : rewards) {
      String shape =
          sample.nodeLovelace() < sample.koiosLovelace()
              ? "node is low (re-seed)"
              : sample.nodeLovelace() == sample.koiosLovelace() ? "match" : "node is high";
      System.out.println(
          "  account "
              + sample.account()
              + " node="
              + sample.nodeLovelace()
              + " koios="
              + sample.koiosLovelace()
              + " "
              + shape);
    }
    System.out.println("SNAPSHOT-DATAHASH32: " + datumStatus.label());
    for (DeployGateCheck.DatumSample sample : data) {
      String note = "differ";
      if (sample.nodeHash() != null
          && sample.koiosHash() != null
          && sample.nodeHash().equalsIgnoreCase(sample.koiosHash())) {
        note = "match";
      } else if (sample.nodeHash() != null
          && sample.koiosHash() != null
          && sample.nodeHash().length() == 64
          && sample.koiosHash().length() == 64
          && DeployGateCheck.isWordSwapped(
              HEX.parseHex(sample.nodeHash()), HEX.parseHex(sample.koiosHash()))) {
        note = "differ (tag-3 word swap)";
      } else if (sample.nodeHash() == null) {
        note = "node has no datum hash";
      } else if (sample.koiosHash() == null) {
        note = "koios has no datum hash";
      }
      System.out.println(
          "  tx-in "
              + sample.txIn()
              + " node="
              + sample.nodeHash()
              + " koios="
              + sample.koiosHash()
              + " "
              + note);
    }
    return rewardStatus == DeployGateCheck.Status.NOT_AFFECTED
            && datumStatus == DeployGateCheck.Status.NOT_AFFECTED
        ? 0
        : 1;
  }

  private static int serve(String[] args) throws Exception {
    Path socket = null;
    Path store = null;
    long magic = 2;
    long slot = 0;
    Map<String, Long> rewards = new LinkedHashMap<>();
    for (int i = 1; i < args.length; i++) {
      switch (args[i]) {
        case "--socket" -> socket = Path.of(args[++i]);
        case "--store" -> store = Path.of(args[++i]);
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--slot" -> slot = Long.parseLong(args[++i]);
        case "--reward" -> {
          String[] parts = args[++i].split("=");
          rewards.put(parts[0].toLowerCase(Locale.ROOT), Long.parseLong(parts[1]));
        }
        default -> throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    if (socket == null || store == null) {
      usage();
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
        store = Path.of(args[++i]);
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
   * Rebuild a raw store with the fixed tag-3 reader ({@code tables-v2}). Writes only {@code out}.
   * Does not touch the source tables file.
   */
  private static int rebuild(String[] args) throws Exception {
    Path tables = null;
    Path out = null;
    int networkId = 0;
    for (int i = 1; i < args.length; i++) {
      switch (args[i]) {
        case "--tables" -> tables = Path.of(args[++i]);
        case "--out" -> out = Path.of(args[++i]);
        case "--network-id" -> networkId = Integer.parseInt(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument " + args[i]);
      }
    }
    if (tables == null || out == null) {
      usage();
      return 2;
    }
    try (RawUtxoStore store =
        com.zw3rk.bean.node.localclient.RawUtxoBootstrap.fromTables(tables, networkId, out)) {
      System.out.println("rebuilt entries=" + store.size() + " dir=" + out.toAbsolutePath());
    }
    return 0;
  }

  /** {@code txid#ix hexhash} for the first Conway output that carries a datum hash. */
  static Optional<String> firstDatumHash(RawUtxoStore utxo) {
    final String[] found = {null};
    utxo.forEach(
        (txId, ix, value) -> {
          if (found[0] != null) {
            return;
          }
          String hash = datumHashOf(value);
          if (hash != null) {
            found[0] = HEX.formatHex(txId) + "#" + ix + " " + hash;
          }
        });
    return Optional.ofNullable(found[0]);
  }

  static long readEpoch(NodeToClientSession session, int era) {
    byte[] reply = query(session, eraQuery(era, 1, null));
    CborReader r = new CborReader(MemorySegment.ofArray(reply));
    r.readArrayHeader();
    return r.readUInt();
  }

  static long readReward(NodeToClientSession session, int era, byte[] stakeKey) {
    CborWriter creds = new CborWriter();
    creds.writeTag(258).writeArrayHeader(1);
    creds.writeArrayHeader(2).writeUInt(0).writeBytes(stakeKey);
    byte[] reply = query(session, eraQuery(era, 10, creds.toByteArray()));
    CborReader r = new CborReader(MemorySegment.ofArray(reply));
    r.readArrayHeader(); // envelope
    r.readArrayHeader(); // [delegations, rewards]
    r.skipValue(); // delegations
    return rewardOf(r, stakeKey);
  }

  static String readDatumHash(NodeToClientSession session, int era, byte[] txId, long ix) {
    CborWriter set = new CborWriter();
    set.writeTag(258).writeArrayHeader(1);
    set.writeArrayHeader(2).writeBytes(txId).writeUInt(ix);
    byte[] reply = query(session, eraQuery(era, 15, set.toByteArray()));
    CborReader r = new CborReader(MemorySegment.ofArray(reply));
    r.readArrayHeader();
    long n = r.readMapHeader();
    if (n == 0) {
      return null;
    }
    r.skipValue(); // txin key
    return datumHashOf(r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  private static byte[] query(NodeToClientSession session, byte[] queryCbor) {
    NodeToClientSession.QueryResult result = session.query(queryCbor);
    if (result instanceof NodeToClientSession.QueryResult.Success ok) {
      return ok.resultCbor();
    }
    throw new IllegalStateException("query failed: " + result);
  }

  static byte[] eraQuery(int era, int tag, byte[] arg) {
    CborWriter inner = new CborWriter();
    if (arg == null) {
      inner.writeArrayHeader(1).writeUInt(tag);
    } else {
      inner.writeArrayHeader(2).writeUInt(tag).writeEncoded(arg);
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeEncoded(inner.toByteArray())
        .toByteArray();
  }

  static String datumHashOf(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    if (r.peekMajorType() != 5) {
      return null;
    }
    long n = r.readMapHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == 2) {
        long len = r.readArrayHeader();
        if (len < 1) {
          return null;
        }
        long kind = r.readUInt();
        if (kind != 0) {
          return null;
        }
        return HEX.formatHex(CborSegments.bytes(r.readByteString()));
      }
      r.skipValue();
    }
    return null;
  }

  private static long rewardOf(CborReader r, byte[] stakeKey) {
    long n = r.readMapHeader();
    boolean indef = n < 0;
    long balance = -1;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      r.readUInt();
      byte[] hash = CborSegments.bytes(r.readByteString());
      long coin = r.readUInt();
      if (java.util.Arrays.equals(hash, stakeKey)) {
        balance = coin;
      }
    }
    return balance < 0 ? 0 : balance;
  }

  static long koiosReward(String base, String stakeAddress, long epoch) throws Exception {
    String history =
        post(
            base + "/account_reward_history",
            "{\"_stake_addresses\":[\""
                + stakeAddress
                + "\"],\"_epoch_no\":"
                + (epoch - 2)
                + "}");
    long sum = 0;
    boolean any = false;
    int from = 0;
    while (true) {
      int spendable = history.indexOf("\"spendable_epoch\":", from);
      if (spendable < 0) {
        break;
      }
      int colon = history.indexOf(':', spendable);
      int end = colon + 1;
      while (end < history.length() && Character.isWhitespace(history.charAt(end))) {
        end++;
      }
      int stop = end;
      while (stop < history.length() && Character.isDigit(history.charAt(stop))) {
        stop++;
      }
      long spendableEpoch = Long.parseLong(history.substring(end, stop));
      int amountKey = history.indexOf("\"amount\":", spendable);
      int aq = history.indexOf('"', amountKey + 9);
      int aq2 = history.indexOf('"', aq + 1);
      long amount = Long.parseLong(history.substring(aq + 1, aq2));
      if (spendableEpoch == epoch) {
        sum += amount;
        any = true;
      }
      from = aq2 + 1;
    }
    if (any) {
      return sum;
    }
    String info =
        post(base + "/account_info", "{\"_stake_addresses\":[\"" + stakeAddress + "\"]}");
    return jsonLong(info, "rewards_available");
  }

  static String koiosDatumHash(String base, String txId, long ix) throws Exception {
    String body =
        post(base + "/tx_info", "{\"_tx_hashes\":[\"" + txId + "\"],\"_inputs\":false,\"_assets\":false,\"_metadata\":false}");
    int at = 0;
    String keyName = "\"tx_index\"";
    while (at < body.length()) {
      int hit = body.indexOf(keyName, at);
      if (hit < 0) {
        return null;
      }
      int i = hit + keyName.length();
      while (i < body.length() && (body.charAt(i) == ':' || Character.isWhitespace(body.charAt(i)))) {
        i++;
      }
      int stop = i;
      while (stop < body.length() && Character.isDigit(body.charAt(stop))) {
        stop++;
      }
      if (stop == i || Long.parseLong(body.substring(i, stop)) != ix) {
        at = hit + keyName.length();
        continue;
      }
      int next = body.indexOf("\"tx_index\"", stop);
      int windowEnd = next < 0 ? Math.min(body.length(), stop + 2000) : next;
      String window = body.substring(hit, windowEnd);
      int key = window.indexOf("\"datum_hash\"");
      if (key >= 0) {
        int value = window.indexOf(':', key);
        value++;
        while (value < window.length() && Character.isWhitespace(window.charAt(value))) {
          value++;
        }
        if (!window.startsWith("null", value) && window.charAt(value) == '"') {
          int end = window.indexOf('"', value + 1);
          return window.substring(value + 1, end);
        }
      }
      at = stop;
    }
    return null;
  }

  private static long jsonLong(String json, String field) {
    String key = "\"" + field + "\":";
    int at = json.indexOf(key);
    if (at < 0) {
      return 0;
    }
    int i = at + key.length();
    while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
      i++;
    }
    if (json.charAt(i) == '"') {
      int end = json.indexOf('"', i + 1);
      return Long.parseLong(json.substring(i + 1, end));
    }
    int end = i;
    while (end < json.length() && Character.isDigit(json.charAt(end))) {
      end++;
    }
    return Long.parseLong(json.substring(i, end));
  }

  private static String post(String url, String json) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
    HttpResponse<String> response =
        HttpClient.newHttpClient()
            .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    if (response.statusCode() / 100 != 2) {
      throw new IOException("Koios " + response.statusCode() + " from " + url + ": " + response.body());
    }
    return response.body();
  }

  private static long defaultMagic(String network) {
    return switch (network) {
      case "preprod" -> 1L;
      case "mainnet" -> 764824073L;
      case "preview" -> 2L;
      default -> throw new IllegalArgumentException("unknown network " + network);
    };
  }

  private static String defaultKoios(String network) {
    return switch (network) {
      case "preprod" -> "https://preprod.koios.rest/api/v1";
      case "mainnet" -> "https://api.koios.rest/api/v1";
      case "preview" -> "https://preview.koios.rest/api/v1";
      default -> throw new IllegalArgumentException("unknown network " + network);
    };
  }

  private static void usage() {
    System.err.println(
        "DeployGateCheckMain check|serve|scan|rebuild  (read-only; does not submit or re-seed)");
  }

  /** A local N2C node over {@code utxo}. The caller closes {@code utxo}. */
  static NodeToClientServer serveStore(
      Path socket, long magic, RawUtxoStore utxo, long slot, Map<String, Long> rewards)
      throws IOException {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    return new NodeToClientServer(
        socket,
        magic,
        mempool,
        new LocalStateQueryDispatcher(magic, new StoreQueryState(utxo, slot, rewards)));
  }

  /** Serves one raw store and a fixed reward map. The tip slot selects the epoch. */
  private static final class StoreQueryState implements NodeQueryState {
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
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        r.readArrayHeader();
        byte[] txId = CborSegments.bytes(r.readByteString());
        long ix = r.readUInt();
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
