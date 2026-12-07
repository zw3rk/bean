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
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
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
import java.util.List;

/**
 * Read-only deploy gate. {@code check} queries a node's N2C socket and Koios, then prints AFFECTED
 * or NOT AFFECTED. This class does not bind a socket and does not write a store. {@code serve},
 * {@code scan}, and {@code rebuild} are not accepted here. They live on the bench harness.
 *
 * <p>Usage:
 *
 * <pre>
 *   check --socket PATH --network preview|preprod|mainnet
 *         --stake-address ADDR --tx-in TXID#IX [--era 6|7] [--koios URL] [--magic N]
 * </pre>
 */
public final class DeployGateCheckMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final int CONWAY_ERA = 6;

  private DeployGateCheckMain() {}

  public static void main(String[] args) throws Exception {
    System.exit(run(args));
  }

  /** Runs {@code check} only. Any other verb, including serve, scan, and rebuild, is usage. */
  static int run(String[] args) throws Exception {
    if (args.length == 0 || !"check".equals(args[0])) {
      usage();
      return 2;
    }
    return check(args);
  }

  private static int check(String[] args) throws Exception {
    Path socket = null;
    String network = "preview";
    long magic = -1;
    int era = CONWAY_ERA;
    String koios = null;
    List<String> stakes = new ArrayList<>();
    List<String> txIns = new ArrayList<>();
    try {
      for (int i = 1; i < args.length; i++) {
        switch (args[i]) {
          case "--socket" -> socket = Path.of(value(args, ++i));
          case "--network" -> network = value(args, ++i);
          case "--magic" -> magic = Long.parseLong(value(args, ++i));
          case "--era" -> era = Integer.parseInt(value(args, ++i));
          case "--koios" -> koios = value(args, ++i);
          case "--stake-address" -> stakes.add(value(args, ++i));
          case "--tx-in" -> txIns.add(value(args, ++i));
          default -> throw new IllegalArgumentException("unknown argument " + args[i]);
        }
      }
      for (String txIn : txIns) {
        parseTxIn(txIn); // AD128: refuse a typo'd tx-in before any query
      }
    } catch (IllegalArgumentException e) {
      // AD130: a trailing flag, a bad number or a bad tx-in is the usage error (exit 2).
      System.err.println("error: " + e.getMessage());
      usage();
      return 2;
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
        byte[] txId = parseTxIn(txIn);
        long ix = Long.parseLong(parts[1]);
        String nodeHash = readDatumHash(session, era, txId, ix);
        String koiosHash = koiosDatumHash(koios, parts[0], ix);
        data.add(new DeployGateCheck.DatumSample(txIn, nodeHash, koiosHash));
      }
      return report(epoch, rewards, data, mainnet);
    }
  }

  /**
   * The 32-byte transaction id of {@code txid#ix}; the index must be in {@code [0, 65535]}. A typo
   * degraded into an empty UTxO answer and a misleading verdict before (AD128).
   */
  static byte[] parseTxIn(String txIn) {
    String[] parts = txIn.split("#");
    if (parts.length != 2) {
      throw new IllegalArgumentException("tx-in must be txid#ix: " + txIn);
    }
    byte[] txId = HEX.parseHex(parts[0]);
    if (txId.length != 32) {
      throw new IllegalArgumentException("tx-in txid must be 32 bytes: " + txIn);
    }
    long ix = Long.parseLong(parts[1]);
    if (ix < 0 || ix > 65535) {
      throw new IllegalArgumentException("tx-in index must be in [0, 65535]: " + txIn);
    }
    return txId;
  }

  private static String value(String[] args, int i) {
    if (i >= args.length) {
      throw new IllegalArgumentException("missing value for " + args[args.length - 1]);
    }
    return args[i];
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
      if (sample.nodeHash() == null && sample.koiosHash() == null) {
        note = "no datum hash on either side";
      } else if (sample.nodeHash() != null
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

  public static String datumHashOf(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    if (r.peekMajorType() == 4) {
      // CN46: the legacy (Shelley/Alonzo) TxOut, [addr, value] or [addr, value, datumHash]: the
      // Babbage decoder accepts it (Babbage/TxOut.hs decodeBabbageTxOut, 2- and 3-element arrays)
      // and a script-less datum-hash output is served in that compact form.
      long len = r.readArrayHeader();
      if (len != 3) {
        return null; // [addr, value] carries no datum hash
      }
      r.skipValue(); // address
      r.skipValue(); // value
      byte[] hash = CborSegments.bytes(r.readByteString());
      return hash.length == 32 ? HEX.formatHex(hash) : null;
    }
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

  /**
   * WS38 L1: {@link #readReward} answers the account's WHOLE spendable reward balance (the node's
   * {@code query stake-address-info}, tag 10). {@code account_reward_history}'s row for one epoch
   * is that epoch's INCREMENTAL credit, not the balance — comparing the two made any account
   * carrying an earlier unwithdrawn balance read "node is high" against a perfectly correct node,
   * and the gate recommended a re-seed (on mainnet, a full refold that risks missing the epoch's
   * one elected slot). {@code account_info}'s {@code rewards_available} is the account's whole
   * spendable balance — the same quantity the node answers — so it is the only figure compared
   * here; {@code epoch} is kept for the call site's shape but not otherwise used, since {@code
   * account_info} has no epoch parameter.
   */
  static long koiosReward(String base, String stakeAddress, long epoch) throws Exception {
    String info = post(base + "/account_info", "{\"_stake_addresses\":[\"" + stakeAddress + "\"]}");
    return jsonLong(info, "rewards_available");
  }

  static String koiosDatumHash(String base, String txId, long ix) throws Exception {
    String body =
        post(
            base + "/tx_info",
            "{\"_tx_hashes\":[\""
                + txId
                + "\"],\"_inputs\":false,\"_assets\":false,\"_metadata\":false}");
    int at = 0;
    String keyName = "\"tx_index\"";
    while (at < body.length()) {
      int hit = body.indexOf(keyName, at);
      if (hit < 0) {
        return null;
      }
      int i = hit + keyName.length();
      while (i < body.length()
          && (body.charAt(i) == ':' || Character.isWhitespace(body.charAt(i)))) {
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
        if (value >= window.length()) {
          // AD129: the window ends right after the colon; not "no datum hash".
          throw new IllegalStateException("Koios reply truncated inside datum_hash: " + window);
        }
        if (!window.startsWith("null", value) && window.charAt(value) == '"') {
          int end = window.indexOf('"', value + 1);
          if (end < 0) {
            // AD129: the window cut the value; a clean error, not StringIndexOutOfBounds.
            throw new IllegalStateException("Koios reply truncated inside datum_hash: " + window);
          }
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
      // A missing figure is not zero: 0 would clear a node that was never compared, or flag a
      // healthy one (ZD72).
      throw new IllegalStateException("Koios reply has no \"" + field + "\" figure: " + json);
    }
    int i = at + key.length();
    while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
      i++;
    }
    int start = i < json.length() && json.charAt(i) == '"' ? i + 1 : i;
    int end = start;
    while (end < json.length() && Character.isDigit(json.charAt(end))) {
      end++;
    }
    if (end == start) {
      throw new IllegalStateException(
          "Koios \"" + field + "\" is not a number (null or malformed): " + json);
    }
    return Long.parseLong(json.substring(start, end));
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
      throw new IOException(
          "Koios " + response.statusCode() + " from " + url + ": " + response.body());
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
        "DeployGateCheckMain check  (read-only; does not bind a socket or write a store)");
  }
}
