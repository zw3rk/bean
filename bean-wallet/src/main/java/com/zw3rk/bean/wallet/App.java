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
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.Bip39;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.Signer;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.engine.SyncEngine;
import com.zw3rk.bean.wallet.node.BeanConnection;
import com.zw3rk.bean.wallet.node.LocalStateQueryClient;
import com.zw3rk.bean.wallet.state.WalletState;
import com.zw3rk.bean.wallet.state.WalletStore;
import com.zw3rk.bean.wallet.ui.WalletUiApp;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * Entry point for bean-wallet. The first argument selects the mode:
 *
 * <pre>
 *   bean-wallet mnemonic-gen              # generate a new 24-word mnemonic
 *   bean-wallet mnemonic-info [--mnemonic # derive and print HD addresses
 *   bean-wallet query-balance [--socket] [--mnemonic]  # query UTxO balance
 *   bean-wallet send [--socket] [--mnemonic] --to --amount  # build and submit tx
 *   bean-wallet daemon [--socket] [--mnemonic]  # run headless sync daemon
 *   bean-wallet gui [--socket]            # launch JavaFX GUI (Milestone 5)
 * </pre>
 */
public final class App {

  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;

  public static void main(String[] args) {
    if (args.length == 0) {
      printUsage();
      return;
    }
    String command = args[0];
    switch (command) {
      case "mnemonic-gen" -> mnemonicGen();
      case "mnemonic-info" -> mnemonicInfo(shift(args));
      case "query-balance" -> queryBalance(shift(args));
      case "send" -> send(shift(args));
      case "daemon" -> daemon(shift(args));
      case "gui" -> gui(shift(args));
      default -> {
        System.err.println("unknown command: " + command);
        printUsage();
      }
    }
  }

  private static void printUsage() {
    System.out.println("bean-wallet — Cardano HD wallet for cardano-bean");
    System.out.println();
    System.out.println("  bean-wallet mnemonic-gen");
    System.out.println("  bean-wallet mnemonic-info [--mnemonic <words>]");
    System.out.println("  bean-wallet query-balance [--socket <path>] [--mnemonic <words>]");
    System.out.println("  bean-wallet send [--socket <path>] [--mnemonic <words>] --to <addr> --amount <lovelace>");
    System.out.println("  bean-wallet daemon [--socket <path>] [--mnemonic <words>]");
    System.out.println("  bean-wallet gui [--socket <path>]");
  }

  private static String[] shift(String[] args) {
    String[] rest = new String[args.length - 1];
    System.arraycopy(args, 1, rest, 0, rest.length);
    return rest;
  }

  // --- Milestone 1: crypto core ---

  private static void mnemonicGen() {
    String mnemonic = Bip39.generate();
    System.out.println(mnemonic);
    System.out.println();
    System.out.println("Save these words in order. Anyone with access can spend your funds.");
  }

  private static void mnemonicInfo(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <24 words> is required");
      return;
    }
    if (!Bip39.validate(mnemonic)) {
      System.err.println("Invalid mnemonic");
      return;
    }
    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    HexFormat hex = HexFormat.of();

    System.out.println("Account 0:");
    for (int i = 0; i < 5; i++) {
      byte[] pkHash = wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, i);
      String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
      System.out.printf("  m/1852'/1815'/0'/0/%d  %s  (%s)%n", i, addr, hex.formatHex(pkHash));
    }
    System.out.println();
    byte[] stakeHash = wallet.stakingKeyHash(0);
    String stakeAddr = AddressBuilder.buildStakeAddress(stakeHash, NETWORK);
    System.out.printf("  m/1852'/1815'/0'/2/0  %s  (%s)%n", stakeAddr, hex.formatHex(stakeHash));
  }

  private static String argValue(String[] args, String flag) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(flag)) {
        return args[i + 1];
      }
    }
    return null;
  }

  /**
   * Parse a mnemonic: all words after {@code --mnemonic} until next flag or end.
   * A flag starts with {@code --} and is exactly 2+ chars.
   */
  private static String argMnemonic(String[] args, String flag) {
    int start = -1;
    for (int i = 0; i < args.length; i++) {
      if (args[i].equals(flag)) {
        start = i + 1;
        break;
      }
    }
    if (start < 0 || start >= args.length) {
      return null;
    }
    int end = start;
    while (end < args.length) {
      String s = args[end];
      if (s.startsWith("--") && s.length() > 2) {
        break;
      }
      end++;
    }
    if (end - start != 24) {
      return null;
    }
    return String.join(" ", Arrays.copyOfRange(args, start, end));
  }

  // --- Milestone 2: query balance via N2C ---

  private static void queryBalance(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <24 words> is required");
      return;
    }
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) {
      socketPath = "db/node.socket";
    }

    try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), 2);
         LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      System.out.printf("Connected to bean node at %s%n", socketPath);

      // Query chain point
      byte[] pointResult = qClient.query(LocalStateQueryClient.getChainPointQuery());
      System.out.println("Tip: " + java.util.HexFormat.of().formatHex(pointResult));

      HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
      HexFormat hex = HexFormat.of();

      // Query UTxO for first 5 external addresses
      CborWriter addrSet = new CborWriter();
      addrSet.writeArrayHeader(5);
      for (int i = 0; i < 5; i++) {
        byte[] pkHash = wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, i);
        String addr = AddressBuilder.buildEnterpriseAddress(pkHash, NETWORK);
        Bech32.Bech32Data decoded = Bech32.decode(addr);
        if (decoded != null) {
          addrSet.writeBytes(decoded.data());
        }
      }
      byte[] addrSetCbor = addrSet.toByteArray();
      byte[] utxoResult = qClient.query(
          LocalStateQueryClient.getUtxoByAddressQuery(addrSetCbor));
      System.out.println("UTxO result bytes: " + utxoResult.length);
      System.out.println("  (full UTxO parsing in M3)");
    } catch (Exception e) {
      System.err.println("Error: " + e.getMessage());
      e.printStackTrace();
    }
  }

  // --- Milestone 3: send transaction ---

  private static void send(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <24 words> is required");
      return;
    }
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) {
      socketPath = "db/node.socket";
    }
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
    long amount = Long.parseLong(amountStr);

    try (BeanConnection conn = BeanConnection.connect(Path.of(socketPath), 2);
         LocalStateQueryClient qClient = new LocalStateQueryClient(conn.queryChannel())) {
      System.out.printf("Connected to bean node at %s%n", socketPath);

      HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
      HexFormat hex = HexFormat.of();

      // Query UTxO for the first 20 external addresses
      CborWriter addrSet = new CborWriter();
      addrSet.writeArrayHeader(20);
      for (int i = 0; i < 20; i++) {
        String addr = AddressBuilder.buildEnterpriseAddress(
            wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, i), NETWORK);
        Bech32.Bech32Data decoded = Bech32.decode(addr);
        if (decoded != null) {
          addrSet.writeBytes(decoded.data());
        }
      }
      byte[] utxoResult = qClient.query(
          LocalStateQueryClient.getUtxoByAddressQuery(addrSet.toByteArray()));

      // Parse UTxO result into CoinSelector.Utxo list
      List<CoinSelector.Utxo> utxos = parseUtxos(utxoResult);
      System.out.printf("Found %d UTxOs%n", utxos.size());

      // Decode recipient address
      Bech32.Bech32Data toDecoded = Bech32.decode(toAddr);
      if (toDecoded == null) {
        System.err.println("Invalid recipient address");
        return;
      }
      byte[] toAddrBytes = toDecoded.data();

      // Change address (first internal address)
      String changeAddr = AddressBuilder.buildEnterpriseAddress(
          wallet.paymentKeyHash(0, HdWallet.ROLE_INTERNAL, 0), NETWORK);
      byte[] changeAddrBytes = Bech32.decode(changeAddr).data();

      // Fee parameters (Preview defaults: minFeeA=44, minFeeB=155381)
      long minFeeA = 44;
      long minFeeB = 155381;

      BuiltTransaction built = TransactionBuilder.build(
          utxos, toAddrBytes, amount, changeAddrBytes, minFeeA, minFeeB, System.currentTimeMillis() / 1000 + 7200);
      if (built == null) {
        System.err.println("Insufficient funds");
        return;
      }

      System.out.printf("Fee: %.6f ADA%n", built.fee() / 1_000_000.0);
      System.out.printf("Change: %.6f ADA%n", built.change() / 1_000_000.0);

      // Sign
      byte[] signedTx = Signer.sign(built, wallet, 0);
      byte[] txId = Signer.txId(built.bodyCbor());

      // Era-wrap for submission: [6, tx]
      byte[] genTx = new CborWriter()
          .writeArrayHeader(2).writeUInt(6).writeEncoded(signedTx).toByteArray();

      // Submit
      LocalTxSubmissionMessage msg = LocalTxSubmissionClient.submit(conn.submitChannel(), genTx);
      if (msg instanceof LocalTxSubmissionMessage.AcceptTx) {
        System.out.printf("Transaction submitted: %s%n", hex.formatHex(txId));
      } else {
        System.err.println("Transaction rejected: " + msg);
      }
    } catch (Exception e) {
      System.err.println("Error: " + e.getMessage());
      e.printStackTrace();
    }
  }

  private static List<CoinSelector.Utxo> parseUtxos(byte[] utxoResult) {
    List<CoinSelector.Utxo> utxos = new ArrayList<>();
    if (utxoResult.length == 0) {
      return utxos;
    }
    // UTxO result format: [utxoMap] where utxoMap = { [txid, ix] => txOut }
    CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(utxoResult));
    r.readArrayHeader(); // QueryIfCurrent envelope [result]
    long n = r.readMapHeader();
    boolean indef = n < 0;
    java.lang.foreign.ValueLayout.OfByte BYTE = java.lang.foreign.ValueLayout.JAVA_BYTE;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [txid, ix]
      byte[] txId = r.readByteString().toArray(BYTE);
      int index = (int) r.readUInt();
      long coin = 0;
      // Skip txOut — extract coin only
      if (r.peekMajorType() == 5) {
        long m = r.readMapHeader();
        boolean mindef = m < 0;
        for (long j = 0; mindef ? !r.tryReadBreak() : j < m; j++) {
          long key = r.readUInt();
          if (key == 1) {
            coin = r.readUInt();
          } else {
            r.skipValue();
          }
        }
      } else {
        r.readArrayHeader();
        r.skipValue(); // address
        coin = r.readUInt();
        r.skipValue(); // datum (if present)
      }
      utxos.add(new CoinSelector.Utxo(txId, index, coin, 60));
    }
    return utxos;
  }

  // --- Milestone 4: headless daemon with sync engine ---

  private static void daemon(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic");
    if (mnemonic == null) {
      System.err.println("--mnemonic <24 words> is required");
      return;
    }
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) {
      socketPath = "db/node.socket";
    }

    HdWallet wallet = HdWallet.fromMnemonic(mnemonic);
    WalletStore store = new WalletStore();

    SyncEngine engine = new SyncEngine(store, wallet, socketPath);
    engine.triggerSync();

    // Wait for initial sync
    WalletState state;
    do {
      try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
      state = store.current();
    } while (state.isSyncing());

    if (state.errorMessage() != null) {
      System.err.println("Sync failed: " + state.errorMessage());
      return;
    }

    System.out.printf("Sync complete. Balance: %s%n", state.adaBalanceDisplay());
    System.out.printf("  UTxOs: %d  Tip slot: %d%n", state.utxos().size(), state.tipSlot());
    System.out.printf("  External addresses: %d  Internal: %d%n",
        state.externalAddressCount(), state.internalAddressCount());
  }

  // --- Milestone 5: JavaFX GUI ---

  private static void gui(String[] args) {
    String mnemonic = argMnemonic(args, "--mnemonic"); // may be null
    String socketPath = argValue(args, "--socket");
    if (socketPath == null) {
      socketPath = "db/node.socket";
    }
    WalletUiApp.launch(mnemonic, socketPath);
  }
}
