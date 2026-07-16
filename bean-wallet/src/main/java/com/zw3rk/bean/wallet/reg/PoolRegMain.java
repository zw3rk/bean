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
package com.zw3rk.bean.wallet.reg;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import com.zw3rk.bean.wallet.core.UtxoParser;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import com.zw3rk.bean.wallet.reg.PoolRegistration.Metadata;
import com.zw3rk.bean.wallet.reg.PoolRegistration.Relay;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Builds, signs, and submits a stake-pool <b>re-registration</b> (metadata/parameter update)
 * transaction over a cardano-bean N2C socket. This is the durable, Dijkstra-native replacement for
 * the retired {@code /tmp/leios-cli} path: bean-wallet is era-agnostic, so it queries the funding
 * UTxO and submits on magic-164 (Musashi Leios testnet) where a stock cardano-api CLI cannot.
 *
 * <p>A re-registration charges <b>no</b> deposit (the pool is already registered), so the balance
 * is simply {@code input = change + fee}. The transaction is submitted Conway-shaped; on a Dijkstra
 * tip the node reshapes it to the native 3-element form at mempool admission and diffuses it on the
 * Dijkstra arm. See {@code lode/runbooks/leios-pool-reregistration.md}.
 *
 * <p>Signing keys are raw cardano-cli {@code *.skey} files (funding payment key, pool cold key,
 * each owner stake key) — not HD-wallet keys — so this uses {@link RegSigner}, not {@code Signer}.
 *
 * <pre>{@code
 * pool-reregister --socket <p> --magic 164
 *   --input <txidHex#ix> --input-value <lovelace>   (or --funding-addr to auto-pick the largest UTxO)
 *   --change-addr <bech32>  --fee <lovelace>
 *   --operator <hex28> --vrf <hex32> --pledge <n> --cost <n> --margin <num>/<den>
 *   --reward-account <hex29> --owner <hex28>[,...] --relay <port>:<dns>[,...]
 *   --metadata-url <url> --metadata-hash <hex32>
 *   --funding-skey <file> --sign-key <file>[,...]
 *   [--ttl <slot> | --ttl-from-tip <slots>] [--dry-run]
 * }</pre>
 */
public final class PoolRegMain {

  private static final HexFormat HEX = HexFormat.of();

  private PoolRegMain() {}

  public static void main(String[] args) {
    try {
      run(args);
    } catch (Exception e) {
      System.err.println("pool-reregister failed: " + e.getMessage());
      e.printStackTrace();
      System.exit(1);
    }
  }

  private static void run(String[] args) throws Exception {
    Args a = new Args(args);

    // --- build the pool_registration certificate from parameters ---
    byte[] operator = HEX.parseHex(a.require("--operator"));
    byte[] vrf = HEX.parseHex(a.require("--vrf"));
    long pledge = Long.parseLong(a.value("--pledge", "0"));
    long cost = Long.parseLong(a.require("--cost"));
    long[] margin = parseMargin(a.require("--margin"));
    byte[] rewardAccount = HEX.parseHex(a.require("--reward-account"));
    List<byte[]> owners = new ArrayList<>();
    for (String o : a.list("--owner")) {
      owners.add(HEX.parseHex(o));
    }
    List<Relay> relays = new ArrayList<>();
    for (String r : a.list("--relay")) {
      int c = r.indexOf(':');
      relays.add(new Relay(Integer.parseInt(r.substring(0, c)), r.substring(c + 1)));
    }
    Optional<Metadata> metadata = Optional.empty();
    if (a.has("--metadata-url")) {
      metadata =
          Optional.of(
              new Metadata(
                  a.require("--metadata-url"), HEX.parseHex(a.require("--metadata-hash"))));
    }
    byte[] cert =
        PoolRegistration.cert(
            operator,
            vrf,
            pledge,
            cost,
            margin[0],
            margin[1],
            rewardAccount,
            owners,
            relays,
            metadata);
    System.out.println("pool_registration cert: " + HEX.formatHex(cert));

    long fee = Long.parseLong(a.value("--fee", "500000"));
    byte[] changeAddr = Bech32.decode(a.require("--change-addr")).data();

    // --- read signing keys (funding payment key + cold/stake keys) ---
    List<byte[]> secretKeys = new ArrayList<>();
    secretKeys.add(TextEnvelope.ed25519SecretKey(Path.of(a.require("--funding-skey"))));
    for (String sk : a.list("--sign-key")) {
      secretKeys.add(TextEnvelope.ed25519SecretKey(Path.of(sk)));
    }

    boolean dryRun = a.has("--dry-run");
    String socket = a.value("--socket", null);
    long magic = Long.parseLong(a.value("--magic", "164"));

    // --- resolve the input UTxO + ttl, building/submitting the tx ---
    if (socket == null && !dryRun) {
      throw new IllegalArgumentException("--socket is required unless --dry-run");
    }

    if (dryRun && socket == null) {
      // Fully offline: caller must pin the input explicitly.
      buildAndReport(a, fee, changeAddr, cert, secretKeys, 0, true, null);
      return;
    }

    try (BeanConnection conn = BeanConnection.connect(Path.of(socket), magic);
        LocalStateQueryClient q = new LocalStateQueryClient(conn.queryChannel())) {
      System.out.printf("connected to %s (magic %d)%n", socket, magic);

      long ttl = resolveTtl(a, q);
      SubmittedTx tx = buildAndReport(a, fee, changeAddr, cert, secretKeys, ttl, dryRun, q);

      if (dryRun) {
        System.out.println("dry-run: not submitting");
        return;
      }
      byte[] genTx =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(Era.CONWAY.telescopeIndex())
              .writeEncoded(tx.fullTx())
              .toByteArray();
      LocalTxSubmissionMessage msg = LocalTxSubmissionClient.submit(conn.submitChannel(), genTx);
      if (msg instanceof LocalTxSubmissionMessage.AcceptTx) {
        System.out.println("SUBMITTED (accepted): txid " + HEX.formatHex(tx.txId()));
      } else if (msg instanceof LocalTxSubmissionMessage.RejectTx rej) {
        System.out.println("REJECTED: reason " + HEX.formatHex(rej.reason()));
        System.exit(2);
      } else {
        System.out.println("unexpected submit response: " + msg);
        System.exit(2);
      }
    }
  }

  /** The largest UTxO at the funding address, or the caller's explicit {@code --input}. */
  private static TxInputRef resolveInput(Args a, LocalStateQueryClient q) {
    if (a.has("--input")) {
      String in = a.require("--input");
      int h = in.indexOf('#');
      byte[] txid = HEX.parseHex(in.substring(0, h));
      int ix = Integer.parseInt(in.substring(h + 1));
      long value = Long.parseLong(a.require("--input-value"));
      return new TxInputRef(txid, ix, value);
    }
    // Query the funding address for its largest UTxO.
    String addr = a.require("--funding-addr");
    Bech32.Bech32Data decoded = Bech32.decode(addr);
    CborWriter set = new CborWriter().writeArrayHeader(1);
    set.writeBytes(decoded.data());
    byte[] res = q.query(LocalStateQueryClient.getUtxoByAddressQuery(set.toByteArray()));
    List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(res);
    CoinSelector.Utxo largest =
        utxos.stream()
            .max(Comparator.comparingLong(CoinSelector.Utxo::lovelace))
            .orElseThrow(() -> new IllegalStateException("no UTxO at funding address " + addr));
    System.out.printf(
        "selected largest UTxO %s#%d = %.6f ADA%n",
        HEX.formatHex(largest.txId()), largest.index(), largest.lovelace() / 1_000_000.0);
    return new TxInputRef(largest.txId(), largest.index(), largest.lovelace());
  }

  private static long resolveTtl(Args a, LocalStateQueryClient q) {
    if (a.has("--ttl")) {
      return Long.parseLong(a.require("--ttl"));
    }
    if (a.has("--ttl-from-tip") && q != null) {
      long window = Long.parseLong(a.require("--ttl-from-tip"));
      long tip = parseTipSlot(q.query(LocalStateQueryClient.getChainPointQuery()));
      return tip + window;
    }
    return 0; // omit ttl (matches the proven JAVA6 re-registration, which had none)
  }

  private static SubmittedTx buildAndReport(
      Args a,
      long fee,
      byte[] changeAddr,
      byte[] cert,
      List<byte[]> secretKeys,
      long ttl,
      boolean dryRun,
      LocalStateQueryClient q) {
    TxInputRef input = (q != null || a.has("--input")) ? resolveInput(a, q) : failNoInput();
    long change = input.value() - fee;
    if (change <= 0) {
      throw new IllegalStateException("input " + input.value() + " does not cover fee " + fee);
    }
    TxCborEncoder.TxInput txIn = new TxCborEncoder.TxInput(input.txId(), input.index());
    TxCborEncoder.Output out = new TxCborEncoder.Output(changeAddr, change);
    byte[] body =
        TxCborEncoder.encodeCertTxBody(List.of(txIn), List.of(out), fee, ttl, List.of(cert));
    byte[] fullTx = RegSigner.signTx(body, secretKeys);
    byte[] txId = RegSigner.txId(body);
    System.out.println("body:  " + HEX.formatHex(body));
    System.out.println("txid:  " + HEX.formatHex(txId));
    System.out.printf(
        "spend %s#%d (%.6f ADA) -> change %.6f ADA, fee %.6f ADA, ttl %d%n",
        HEX.formatHex(input.txId()),
        input.index(),
        input.value() / 1_000_000.0,
        change / 1_000_000.0,
        fee / 1_000_000.0,
        ttl);
    System.out.println("signed tx (" + fullTx.length + " bytes): " + HEX.formatHex(fullTx));
    return new SubmittedTx(txId, fullTx);
  }

  private static TxInputRef failNoInput() {
    throw new IllegalArgumentException(
        "offline dry-run requires --input <txid#ix> --input-value <n>");
  }

  private static long[] parseMargin(String margin) {
    int slash = margin.indexOf('/');
    if (slash < 0) {
      throw new IllegalArgumentException("--margin must be num/den, e.g. 1/1");
    }
    return new long[] {
      Long.parseLong(margin.substring(0, slash)), Long.parseLong(margin.substring(slash + 1))
    };
  }

  /** Tip slot from a GetChainPoint result: {@code []} (origin, slot 0) or {@code [slot, hash]}. */
  static long parseTipSlot(byte[] chainPointCbor) {
    if (chainPointCbor == null || chainPointCbor.length == 0) {
      return 0;
    }
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(chainPointCbor));
    if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
      return r.readUInt();
    }
    return 0;
  }

  private record TxInputRef(byte[] txId, int index, long value) {}

  private record SubmittedTx(byte[] txId, byte[] fullTx) {}

  /** Minimal repeatable-flag argument parser. */
  private static final class Args {
    private final String[] args;

    Args(String[] args) {
      this.args = args;
    }

    boolean has(String flag) {
      for (String s : args) {
        if (s.equals(flag)) {
          return true;
        }
      }
      return false;
    }

    String value(String flag, String dflt) {
      for (int i = 0; i < args.length - 1; i++) {
        if (args[i].equals(flag)) {
          return args[i + 1];
        }
      }
      return dflt;
    }

    String require(String flag) {
      String v = value(flag, null);
      if (v == null) {
        throw new IllegalArgumentException("missing required flag " + flag);
      }
      return v;
    }

    /** All values of a repeatable flag; also splits a single comma-separated value. */
    List<String> list(String flag) {
      List<String> out = new ArrayList<>();
      for (int i = 0; i < args.length - 1; i++) {
        if (args[i].equals(flag)) {
          for (String part : args[i + 1].split(",")) {
            if (!part.isBlank()) {
              out.add(part.trim());
            }
          }
        }
      }
      return out;
    }
  }
}
