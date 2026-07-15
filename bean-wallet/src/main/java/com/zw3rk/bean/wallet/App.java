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
package com.zw3rk.bean.wallet;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.Bip39;
import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.Signer;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.core.UtxoParser;
import com.zw3rk.bean.wallet.engine.SyncEngine;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import com.zw3rk.bean.wallet.state.WalletState;
import com.zw3rk.bean.wallet.state.WalletStore;
import com.zw3rk.bean.wallet.ui.WalletUiApp;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

public final class App {

  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;
  private static final HexFormat HEX = HexFormat.of();

  public static void main(String[] args) {
    if (args.length == 0) {
      printUsage();
      return;
    }
    switch (args[0]) {
      case "mnemonic-gen" -> mnemonicGen();
      case "mnemonic-info" -> mnemonicInfo(shift(args));
      case "query-balance" -> queryBalance(shift(args));
      case "query-utxo" -> queryUtxo(shift(args));
      case "send" -> send(shift(args));
      case "daemon" -> daemon(shift(args));
      case "gui" -> gui(shift(args));
      default -> {
        System.err.println("unknown command: " + args[0]);
        printUsage();
      }
    }
  }

  private static void printUsage() {
    System.out.println("bean-wallet — Cardano HD wallet for cardano-bean");
    System.out.println();
    System.out.println("  bean-wallet mnemonic-gen");
    System.out.println("  bean-wallet mnemonic-info [--mnemonic <words>]");
    System.out.println(
        "  bean-wallet query-balance [--socket <path>] [--magic <n>] [--mnemonic <words>]");
    System.out.println(
        "  bean-wallet query-utxo    [--socket <path>] [--magic <n>] --address <bech32 addr>");
    System.out.println(
        "  bean-wallet send [--socket <path>] [--mnemonic <words>] --to <addr> --amount"
            + " <lovelace>");
    System.out.println("  bean-wallet daemon [--socket <path>] [--mnemonic <words>]");
    System.out.println("  bean-wallet gui [--socket <path>]");
  }

  private static String[] shift(String[] args) {
    if (args.length == 0) return new String[0];
    String[] rest = new String[args.length - 1];
    System.arraycopy(args, 1, rest, 0, rest.length);
    return rest;
  }

  // --- mnemonic ---

  private static void mnemonicGen() {
    System.out.println(Bip39.generate());
    System.out.println();
    System.out.println("Save these words in order. Anyone with access can spend your funds.");
  }

  private static void mnemonicInfo(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <12/15/18/21/24 words> is required");
      return;
    }
    if (!Bip39.validate(mnemonic)) {
      System.err.println("Invalid mnemonic");
      return;
    }
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    System.out.println("Account 0:");
    for (int i = 0; i < 5; i++) {
      byte[] pkHash = wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, i);
      String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
      System.out.printf("  m/1852'/1815'/0'/0/%d  %s  (%s)%n", i, addr, HEX.formatHex(pkHash));
    }
    System.out.println();
    byte[] stakeHash = wallet.stakingKeyHash(0);
    String stakeAddr = AddressBuilder.buildStakeAddress(stakeHash, NETWORK);
    System.out.printf("  m/1852'/1815'/0'/2/0  %s  (%s)%n", stakeAddr, HEX.formatHex(stakeHash));
  }

  // --- arg parsing ---

  private static String argValue(String[] args, String flag) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(flag)) return args[i + 1];
    }
    return null;
  }

  /**
   * The N2C network magic to handshake with, from {@code --magic <n>} (default 2 = Preview). Must
   * match the node's network: a stock node / cardano-bean refuses an N2C handshake whose magic
   * differs (e.g. the magic-164 Leios testnet needs {@code --magic 164}).
   */
  static long argMagic(String[] args) {
    String v = argValue(args, "--magic");
    return v == null ? 2 : Long.parseLong(v);
  }

  /**
   * Slots to add to the current tip for a transaction's time-to-live — ~2h at one slot/second
   * (preview/preprod/mainnet Shelley+). A TTL is a slot, not a wall-clock time.
   */
  static final long TTL_SLOTS = 7200;

  /**
   * The tip slot from a GetChainPoint result: the point is {@code []} (origin) or {@code [slot,
   * hash]}. Returns 0 at origin or when the bytes are not a 2-element point.
   */
  static long parseTipSlot(byte[] chainPointCbor) {
    if (chainPointCbor == null || chainPointCbor.length == 0) {
      return 0;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(chainPointCbor));
    if (r.peekMajorType() == 4 && r.readArrayHeader() == 2) {
      return r.readUInt();
    }
    return 0;
  }

  /**
   * A transaction's TTL as a real future slot: the current tip slot plus {@link #TTL_SLOTS}. The
   * TTL field of a Cardano tx body is a slot number; passing wall-clock epoch-seconds (the old bug)
   * put it ~1.78e9 slots ahead — effectively no TTL, so a stuck tx never expired.
   */
  static long ttlForTip(long tipSlot) {
    return tipSlot + TTL_SLOTS;
  }

  private static String argMnemonic(String[] args, String flag) {
    int start = -1;
    for (int i = 0; i < args.length; i++) {
      if (args[i].equals(flag)) {
        start = i + 1;
        break;
      }
    }
    if (start < 0 || start >= args.length) return null;
    int end = start;
    while (end < args.length) {
      if (args[end].startsWith("--") && args[end].length() > 2) break;
      end++;
    }
    for (int valid : new int[] {12, 15, 18, 21, 24}) {
      if (end - start == valid) return String.join(" ", Arrays.copyOfRange(args, start, end));
    }
    return null;
  }

  // --- query-balance ---

  private static void queryBalance(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <12/15/18/21/24 words> is required");
      return;
    }
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) socketPath = "db/node.socket";
    try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), argMagic(args));
        LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      System.out.printf("Connected to bean node at %s%n", socketPath);
      byte[] pointResult = qClient.query(LocalStateQueryClient.getChainPointQuery());
      System.out.println("Tip: " + HEX.formatHex(pointResult));
      HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
      CborWriter addrSet = new CborWriter();
      addrSet.writeArrayHeader(5);
      for (int i = 0; i < 5; i++) {
        byte[] pkHash = wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, i);
        Bech32.Bech32Data decoded =
            Bech32.decode(AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK));
        if (decoded != null) addrSet.writeBytes(decoded.data());
      }
      byte[] utxoResult =
          qClient.query(LocalStateQueryClient.getUtxoByAddressQuery(addrSet.toByteArray()));
      System.out.println("UTxO result bytes: " + utxoResult.length);
      System.out.println("  (full UTxO parsing in M3)");
    } catch (Exception e) {
      System.err.println("Error: " + e.getMessage());
      e.printStackTrace();
    }
  }

  // --- query-utxo (any address; uses the wallet's own query + parse code) ---

  private static void queryUtxo(String[] args) {
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) socketPath = "db/node.socket";
    String address = argValue(args, "--address");
    if (address == null) {
      System.err.println("--address <bech32 addr> is required");
      return;
    }
    Bech32.Bech32Data decoded = Bech32.decode(address);
    if (decoded == null) {
      System.err.println("invalid bech32 address: " + address);
      return;
    }
    try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), argMagic(args));
        LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      System.out.printf("Connected to bean node at %s%n", socketPath);
      CborWriter addrSet = new CborWriter();
      addrSet.writeArrayHeader(1);
      addrSet.writeBytes(decoded.data());
      byte[] utxoResult =
          qClient.query(LocalStateQueryClient.getUtxoByAddressQuery(addrSet.toByteArray()));
      List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(utxoResult);
      long total = 0;
      for (CoinSelector.Utxo u : utxos) {
        System.out.printf(
            "  %s#%d  %.6f ADA%n", HEX.formatHex(u.txId()), u.index(), u.lovelace() / 1_000_000.0);
        total += u.lovelace();
      }
      System.out.printf(
          "Found %d UTxO(s) at %s, total %.6f ADA%n", utxos.size(), address, total / 1_000_000.0);
    } catch (Exception e) {
      System.err.println("Error: " + e.getMessage());
      e.printStackTrace();
    }
  }

  // --- send ---

  private static void send(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <12/15/18/21/24 words> is required");
      return;
    }
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) socketPath = "db/node.socket";
    String toAddr = argValue(args, "--to");
    if (toAddr == null) {
      System.err.println("--to <address> is required");
      return;
    }
    String amountStr = argValue(args, "--amount");
    if (amountStr == null) {
      System.err.println("--amount <lovelace> is required");
      return;
    }
    long amount;
    try {
      amount = Long.parseLong(amountStr);
    } catch (NumberFormatException e) {
      System.err.println("--amount must be a number");
      return;
    }

    try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), argMagic(args));
        LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      System.out.printf("Connected to bean node at %s%n", socketPath);
      HdWallet wallet = HdWallet.fromMnemonic(mnemonic);

      // The TTL is a SLOT: derive it from the node's current tip (tip + ~2h of slots). The old code
      // passed System.currentTimeMillis()/1000 here — epoch-seconds ~1.78e9 — so the TTL sat ~1.7
      // billion slots ahead of the tip and the 2h expiry was a no-op.
      long ttlSlot =
          ttlForTip(parseTipSlot(qClient.query(LocalStateQueryClient.getChainPointQuery())));

      CborWriter addrSet = new CborWriter();
      addrSet.writeArrayHeader(20);
      for (int i = 0; i < 20; i++) {
        Bech32.Bech32Data decoded =
            Bech32.decode(
                AddressBuilder.buildEnterpriseAddress(
                    wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, i), NETWORK));
        if (decoded != null) addrSet.writeBytes(decoded.data());
      }
      byte[] utxoResult =
          qClient.query(LocalStateQueryClient.getUtxoByAddressQuery(addrSet.toByteArray()));

      List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(utxoResult);
      System.out.printf("Found %d UTxOs%n", utxos.size());

      Bech32.Bech32Data toDecoded = Bech32.decode(toAddr);
      if (toDecoded == null) {
        System.err.println("Invalid recipient address");
        return;
      }

      String changeAddr =
          AddressBuilder.buildEnterpriseAddress(
              wallet.paymentKeyHash(0, HdWallet.ROLE_INTERNAL, 0), NETWORK);
      byte[] changeAddrBytes = Bech32.decode(changeAddr).data();

      BuildResult result =
          TransactionBuilder.build(
              utxos,
              toDecoded.data(),
              amount,
              changeAddrBytes,
              TransactionBuilder.DEFAULT_MIN_FEE_A,
              TransactionBuilder.DEFAULT_MIN_FEE_B,
              ttlSlot);
      if (!(result instanceof BuildResult.Built ok)) {
        System.err.println(
            switch (result) {
              case BuildResult.InsufficientFunds f -> "Insufficient funds";
              case BuildResult.FeeDidNotConverge f -> "Could not compute a stable fee";
              case BuildResult.DustChange d -> "Change would be dust (below 1 ADA)";
              case BuildResult.Built b -> ""; // unreachable: handled by the guard above
            });
        return;
      }
      BuiltTransaction built = ok.transaction();

      System.out.printf("Fee: %.6f ADA%n", built.fee() / 1_000_000.0);
      System.out.printf("Change: %.6f ADA%n", built.change() / 1_000_000.0);

      byte[] signedTx = Signer.sign(built, wallet, 0, NETWORK);
      byte[] txId = Signer.txId(built.bodyCbor());

      byte[] genTx =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(Era.CONWAY.telescopeIndex())
              .writeEncoded(signedTx)
              .toByteArray();

      LocalTxSubmissionMessage msg = LocalTxSubmissionClient.submit(conn.submitChannel(), genTx);
      if (msg instanceof LocalTxSubmissionMessage.AcceptTx) {
        System.out.printf("Transaction submitted: %s%n", HEX.formatHex(txId));
      } else {
        System.err.println("Transaction rejected: " + msg);
      }
    } catch (Exception e) {
      System.err.println("Error: " + e.getMessage());
      e.printStackTrace();
    }
  }

  // --- daemon ---

  private static void daemon(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <12/15/18/21/24 words> is required");
      return;
    }
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) socketPath = "db/node.socket";

    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    WalletStore store = new WalletStore();
    SyncEngine engine = new SyncEngine(store, wallet, socketPath, NETWORK);
    engine.triggerSync();

    WalletState state = store.await(s -> !s.isSyncing());

    if (state.errorMessage() != null) {
      System.err.println("Sync failed: " + state.errorMessage());
      return;
    }
    System.out.printf("Sync complete. Balance: %s%n", state.adaBalanceDisplay());
    System.out.printf("  UTxOs: %d  Tip slot: %d%n", state.utxos().size(), state.tipSlot());
    System.out.printf(
        "  External addresses: %d  Internal: %d%n",
        state.externalAddressCount(), state.internalAddressCount());
  }

  // --- gui ---

  private static void gui(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) socketPath = "db/node.socket";
    WalletUiApp.launch(mnemonic, socketPath);
  }
}
