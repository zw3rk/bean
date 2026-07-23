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
package com.zw3rk.bean.wallet.ui;

import com.zw3rk.bean.cbor.CborDiagnostic;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.Signer;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.node.WalletSubmitter;
import com.zw3rk.bean.wallet.state.MempoolUtxos;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.WalletFxStore;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

final class SendPanel {

  private final WalletFxStore store;
  private final Supplier<HdWallet> walletSupplier;
  private final String socketPath;
  // Run after a tx is accepted: force an immediate sync so the node's mempool (now holding our tx)
  // is re-read promptly — paired with the optimistic insert below to close the submit→poll window.
  private final Runnable onSubmitted;

  private TextField toField;
  private TextField amountField;
  private TextArea logArea;
  private Button sendBtn;
  private Label fromAccountLabel;
  private Label feeLabel;
  private Label newBalanceLabel;

  private static final HexFormat HEX = HexFormat.of();
  private static final int NETWORK = AddressBuilder.NETWORK_TESTNET;
  // Display-only fee estimate (~0.174 ADA); the real fee is computed when the tx is built.
  private static final long ESTIMATED_FEE_LOVELACE = 174_000;

  SendPanel(
      WalletFxStore store,
      Supplier<HdWallet> walletSupplier,
      String socketPath,
      Runnable onSubmitted) {
    this.store = store;
    this.walletSupplier = walletSupplier;
    this.socketPath = socketPath;
    this.onSubmitted = onSubmitted;
  }

  VBox build() {
    VBox box = new VBox(14);
    box.setPadding(new Insets(24));
    box.setStyle("-fx-background-color: #f4f4f6;");
    box.setMaxWidth(620);

    Label title = new Label("Send Funds");
    title.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");

    fromAccountLabel = new Label("—");
    fromAccountLabel.setStyle("-fx-font-size: 13px; -fx-font-weight: 600;");

    toField = new TextField();
    toField.setPromptText("addr_test1…");

    amountField = new TextField();
    amountField.setPromptText("0.000000");
    amountField.textProperty().addListener((o, a, b) -> updateSummary());
    HBox.setHgrow(amountField, Priority.ALWAYS);
    Button maxBtn = new Button("MAX");
    maxBtn.setOnAction(
        e ->
            setAmount(
                Math.max(
                    0,
                    availableBalance(store.current().activeAccount()) - ESTIMATED_FEE_LOVELACE)));
    Button minBtn = new Button("Min");
    minBtn.setOnAction(e -> setAmount(1_000_000)); // 1 ADA — a safe minimum UTxO value
    HBox amountRow = new HBox(8, amountField, maxBtn, minBtn);

    TextArea messageArea = new TextArea();
    messageArea.setPromptText("Message (optional)");
    messageArea.setPrefRowCount(2);

    feeLabel = new Label("—");
    newBalanceLabel = new Label("—");
    HBox summary =
        new HBox(
            12, summaryCell("Network Fee", feeLabel), summaryCell("New Balance", newBalanceLabel));

    sendBtn = new Button("Review Transaction");
    sendBtn.setMaxWidth(Double.MAX_VALUE);
    sendBtn.getStyleClass().add("send-primary-btn");
    sendBtn.setOnAction(e -> reviewTransaction());

    Label feeNote =
        new Label(
            "ⓘ The summary fee is an estimate; Review builds the tx to show the exact fee before"
                + " you confirm. The message is not attached yet.");
    feeNote.setStyle("-fx-font-size: 11px; -fx-text-fill: #60606a;");
    feeNote.setWrapText(true);

    logArea = new TextArea();
    logArea.setEditable(false);
    logArea.setPrefRowCount(7);
    logArea.setWrapText(true);
    logArea.setStyle("-fx-font-family: monospace; -fx-font-size: 11px;");
    VBox.setVgrow(logArea, Priority.ALWAYS);

    box.getChildren()
        .addAll(
            title,
            labeled("Send From", fromAccountLabel),
            labeled("To (Address)", toField),
            labeled("Amount (ADA)", amountRow),
            labeled("Message (Optional)", messageArea),
            labeled("Transaction Summary", summary),
            sendBtn,
            feeNote,
            logArea);

    store
        .stateProperty()
        .addListener(
            (obs, old, s) -> {
              updateFrom(s);
              updateSummary();
            });
    // The spendable balance + coin selection depend on the mempool (our in-flight txs), so refresh
    // when it changes — e.g. right after a send lands in the mempool, or when one confirms/clears.
    store.mempoolProperty().addListener((obs, old, m) -> updateSummary());
    updateFrom(store.current());
    updateSummary();
    return box;
  }

  /** A caption above a control, as a small vertical group. */
  private VBox labeled(String caption, javafx.scene.Node control) {
    Label c = new Label(caption);
    c.setStyle("-fx-font-size: 12px; -fx-font-weight: 600; -fx-text-fill: #475569;");
    VBox v = new VBox(4, c, control);
    return v;
  }

  /** A bordered summary cell stacking a caption over its value (so neither line is clipped). */
  private HBox summaryCell(String caption, Label value) {
    Label cap = new Label(caption);
    cap.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748b;");
    value.setStyle("-fx-font-size: 14px; -fx-font-weight: bold;");
    VBox content = new VBox(2, cap, value);
    HBox cell = new HBox(content);
    cell.setAlignment(Pos.CENTER_LEFT);
    cell.setPadding(new Insets(10, 14, 10, 14));
    cell.setStyle(
        "-fx-background-color: white; -fx-background-radius: 6; -fx-border-color: #e2e8f0;"
            + " -fx-border-radius: 6;");
    HBox.setHgrow(cell, Priority.ALWAYS);
    cell.setMaxWidth(Double.MAX_VALUE);
    return cell;
  }

  private void setAmount(long lovelace) {
    amountField.setText(String.format("%.6f", lovelace / 1_000_000.0));
  }

  private void updateFrom(com.zw3rk.bean.wallet.state.WalletState s) {
    if (s.activeHdWallet() == null) {
      fromAccountLabel.setText("No wallet — import one first");
    } else {
      fromAccountLabel.setText(
          "Account "
              + (s.activeAccount() + 1)
              + "  ·  balance "
              + com.zw3rk.bean.wallet.state.WalletState.formatAda(
                  availableBalance(s.activeAccount())));
    }
  }

  private void updateSummary() {
    long sendLovelace;
    try {
      sendLovelace = adaToLovelace(amountField.getText());
    } catch (NumberFormatException e) {
      feeLabel.setText("~" + ada(ESTIMATED_FEE_LOVELACE));
      newBalanceLabel.setText("—");
      return;
    }
    // Once the form is complete enough to build the real transaction, show its EXACT fee and new
    // balance — the same figures Review will confirm — so the summary never disagrees with Review.
    // Until a valid recipient is entered we can't size the tx, so fall back to the flat estimate.
    int account = store.current().activeAccount();
    // Only a fully Built transaction yields an exact fee; any failure falls back to the estimate.
    if (buildForCurrentForm().orElse(null) instanceof BuildResult.Built ok) {
      long balance = availableBalance(account);
      long newBalance = Math.max(0, balance - sendLovelace - ok.transaction().fee());
      feeLabel.setText(ada(ok.transaction().fee()));
      newBalanceLabel.setText(ada(newBalance));
      return;
    }
    feeLabel.setText("~" + ada(ESTIMATED_FEE_LOVELACE));
    long remaining = availableBalance(account) - sendLovelace - ESTIMATED_FEE_LOVELACE;
    newBalanceLabel.setText(remaining < 0 ? "insufficient" : "~" + ada(remaining));
  }

  /**
   * Build the transaction for the current form fields locally (no network). Empty when the form is
   * not yet buildable (no wallet, no/invalid recipient, a non-positive or unparsable amount, no
   * UTxOs); otherwise the typed {@link BuildResult} — {@code Built} on success, or a specific
   * failure (insufficient funds / dust change / fee did not converge). Shared by the live summary
   * and Review so both show the identical real fee.
   */
  private Optional<BuildResult> buildForCurrentForm() {
    HdWallet wallet = walletSupplier.get();
    if (wallet == null) {
      return Optional.empty();
    }
    var toDecoded = Bech32.decode(toField.getText().trim());
    if (toDecoded == null) {
      return Optional.empty();
    }
    long lovelace;
    try {
      lovelace = adaToLovelace(amountField.getText());
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
    if (lovelace <= 0) {
      return Optional.empty();
    }
    int account = store.current().activeAccount();
    List<CoinSelector.Utxo> utxos = collectUtxos(account);
    if (utxos.isEmpty()) {
      return Optional.empty();
    }
    var changePkHash = wallet.paymentKeyHash(account, HdWallet.ROLE_INTERNAL, 0);
    byte[] changeAddrBytes =
        Bech32.decode(AddressBuilder.buildEnterpriseAddress(changePkHash, NETWORK)).data();
    return Optional.of(
        TransactionBuilder.build(
            utxos,
            toDecoded.data(),
            lovelace,
            changeAddrBytes,
            TransactionBuilder.DEFAULT_MIN_FEE_A,
            TransactionBuilder.DEFAULT_MIN_FEE_B,
            System.currentTimeMillis() / 1000 + 7200));
  }

  /**
   * Build the transaction locally (no network) to compute the exact fee + change, reflect those in
   * the summary, and show a review dialog. The transaction is only signed and submitted if the user
   * confirms — Review never sends on its own.
   */
  private void reviewTransaction() {
    HdWallet wallet = walletSupplier.get();
    if (wallet == null) {
      log("Not connected. Import or unlock a wallet first.");
      return;
    }
    String toAddr = toField.getText().trim();
    if (toAddr.isEmpty()) {
      log("Enter a recipient address.");
      return;
    }
    var toDecoded = Bech32.decode(toAddr);
    if (toDecoded == null) {
      log("Invalid recipient address.");
      return;
    }
    long lovelace;
    try {
      lovelace = adaToLovelace(amountField.getText());
    } catch (NumberFormatException e) {
      log("Invalid amount.");
      return;
    }
    if (lovelace <= 0) {
      log("Amount must be greater than zero.");
      return;
    }

    int account = store.current().activeAccount();
    if (collectUtxos(account).isEmpty()) {
      log("No UTxOs available in Account " + (account + 1) + ".");
      return;
    }

    // Build the same way the live summary does, so the confirmed fee matches what was shown.
    BuildResult result = buildForCurrentForm().orElse(null);
    if (!(result instanceof BuildResult.Built ok)) {
      feeLabel.setText("—");
      // Report the REAL reason — the build pipeline now distinguishes insufficient funds from a
      // dust change and from a fee that did not converge, instead of collapsing all to
      // "insufficient".
      newBalanceLabel.setText(
          result instanceof BuildResult.InsufficientFunds ? "insufficient" : "—");
      log(
          switch (result) {
            case BuildResult.InsufficientFunds f ->
                "Insufficient funds for that amount plus the network fee.";
            case BuildResult.DustChange d ->
                "The change would be dust (below 1 ADA) — send a different amount.";
            case BuildResult.FeeDidNotConverge f ->
                "Could not compute a stable network fee — try a different amount.";
            case null, default -> "Enter a valid recipient and amount first.";
          });
      return;
    }
    BuiltTransaction built = ok.transaction();

    long balance = availableBalance(account);
    long newBalance = Math.max(0, balance - lovelace - built.fee());
    // Reflect the REAL fee + balance in the summary (no longer just the estimate).
    feeLabel.setText(ada(built.fee()));
    newBalanceLabel.setText(ada(newBalance));

    Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
    confirm.setTitle("Review Transaction");
    confirm.setHeaderText("Send " + ada(lovelace) + " from Account " + (account + 1) + "?");
    confirm.setContentText(
        "To:\n"
            + toAddr
            + "\n\nAmount:        "
            + ada(lovelace)
            + "\nNetwork fee:   "
            + ada(built.fee())
            + "\nNew balance:   "
            + ada(newBalance));
    confirm.getDialogPane().setMinWidth(540);
    ButtonType sendType = new ButtonType("Confirm & Send", ButtonBar.ButtonData.OK_DONE);
    confirm.getButtonTypes().setAll(sendType, ButtonType.CANCEL);
    var choice = confirm.showAndWait();
    if (choice.isPresent() && choice.get() == sendType) {
      submit(built, wallet, account, toAddr, lovelace);
    } else {
      log("Cancelled — nothing sent.");
    }
  }

  /** Sign and submit a reviewed transaction (network I/O on a virtual thread). */
  private void submit(
      BuiltTransaction built, HdWallet wallet, int account, String toAddr, long lovelace) {
    sendBtn.setDisable(true);
    log("Submitting…");
    Thread.startVirtualThread(
        () -> {
          try {
            byte[] signedTx = Signer.sign(built, wallet, account, NETWORK);
            // Console-only (verbose): the full signed tx CBOR, so it can be captured and
            // cross-checked against a stock node (`cardano-cli transaction view`) when debugging
            // why
            // a submitted tx is or isn't accepted by the network.
            System.out.println("[send] signed tx (hex): " + HEX.formatHex(signedTx));
            byte[] txId = Blake2b.hash256(built.bodyCbor());
            NodeToClientSession.SubmissionResult result =
                WalletSubmitter.submit(signedTx, Path.of(socketPath));
            String txIdHex = HEX.formatHex(txId);
            Platform.runLater(
                () -> {
                  sendBtn.setDisable(false);
                  if (result instanceof NodeToClientSession.SubmissionResult.Accepted) {
                    log("Submitted " + ada(lovelace) + " → " + toAddr);
                    log("Tx id: " + txIdHex);
                    reflectPending(built, txId, toAddr, wallet, account, lovelace);
                    showResult(
                        "Transaction submitted",
                        "Sent " + ada(lovelace) + " to:\n" + toAddr + "\n\nTx id:\n" + txIdHex);
                  } else if (result
                      instanceof NodeToClientSession.SubmissionResult.Rejected rejected) {
                    String detail = describeReject(rejected.reasonCbor());
                    log("Rejected by node.");
                    showResult(
                        "Transaction rejected", "The node rejected this transaction:\n\n" + detail);
                  } else {
                    log("Unexpected response: " + result);
                    showResult("Transaction not accepted", String.valueOf(result));
                  }
                });
          } catch (Exception e) {
            Platform.runLater(
                () -> {
                  sendBtn.setDisable(false);
                  log("Error: " + e.getMessage());
                  showResult("Send failed", String.valueOf(e.getMessage()));
                });
          }
        });
  }

  /**
   * The UTxOs coin selection may spend: the account's confirmed set reconciled with our pending
   * mempool txs ({@link MempoolUtxos}) — minus what they already spend, plus their change — so a
   * second send while a first is in flight neither re-spends a consumed input (the node would
   * reject it) nor is blocked from chaining off the pending change.
   */
  private List<CoinSelector.Utxo> collectUtxos(int account) {
    List<CoinSelector.Utxo> utxos = new ArrayList<>();
    for (var entry :
        MempoolUtxos.spendable(store.current().account(account).utxos(), pendingFor(account))) {
      byte[] addr =
          (entry.address() != null && !entry.address().isEmpty())
              ? HEX.parseHex(entry.address())
              : null;
      utxos.add(
          new CoinSelector.Utxo(
              HEX.parseHex(entry.txIdHex()), entry.index(), entry.lovelace(), addr));
    }
    return utxos;
  }

  /** Our pending (mempool) transactions that touch {@code account} — drive the spendable view. */
  private List<MempoolView.Entry> pendingFor(int account) {
    MempoolView mempool = store.mempoolProperty().get();
    if (mempool == null) {
      return List.of();
    }
    List<MempoolView.Entry> mine = new ArrayList<>();
    for (MempoolView.Entry e : mempool.entries()) {
      if (e.mine() && e.accounts().contains(account)) {
        mine.add(e);
      }
    }
    return mine;
  }

  /** Spendable balance for an account: confirmed minus in-flight spends plus pending change. */
  private long availableBalance(int account) {
    return MempoolUtxos.balance(store.current().account(account).utxos(), pendingFor(account));
  }

  /**
   * Make a just-accepted transaction visible to coin selection at once. We insert it into the
   * wallet's mempool view optimistically — so a follow-up send already excludes its inputs and can
   * chain off its change — and then force a sync so the node's own mempool (which now holds the tx)
   * reconciles the entry. This closes the window between submit and the next scheduled
   * LocalTxMonitor poll. Must run on the FX thread (it touches the mempool observable).
   */
  private void reflectPending(
      BuiltTransaction built,
      byte[] txId,
      String toAddr,
      HdWallet wallet,
      int account,
      long sendLovelace) {
    Bech32.Bech32Data recipient = Bech32.decode(toAddr);
    if (recipient != null) {
      byte[] changeAddr =
          Bech32.decode(
                  AddressBuilder.buildEnterpriseAddress(
                      wallet.paymentKeyHash(account, HdWallet.ROLE_INTERNAL, 0), NETWORK))
              .data();
      MempoolView.Entry entry =
          pendingEntry(txId, built, recipient.data(), changeAddr, account, sendLovelace);
      MempoolView current = store.mempoolProperty().get();
      List<MempoolView.Entry> entries =
          new ArrayList<>(current != null ? current.entries() : List.of());
      entries.removeIf(e -> e.txIdHex().equals(entry.txIdHex())); // idempotent with a later poll
      entries.add(entry);
      long capacity = current != null ? current.capacityBytes() : 0;
      long size = (current != null ? current.sizeBytes() : 0) + entry.sizeBytes();
      store.setMempool(new MempoolView(capacity, size, entries));
    }
    onSubmitted.run(); // force a sync so the node's actual mempool reconciles the entry
  }

  /**
   * The optimistic mempool entry for a just-accepted send. Outputs follow the body's order
   * (TxCborEncoder): the recipient at index 0 and, when present, the change back to us at index 1 —
   * so a follow-up send can chain off {@code txid#1}. Net is {@code -(sent + fee)} from our view.
   * Pure (no UI / store), so it is unit-testable.
   */
  static MempoolView.Entry pendingEntry(
      byte[] txId,
      BuiltTransaction built,
      byte[] recipient,
      byte[] changeAddr,
      int account,
      long sendLovelace) {
    return pendingEntry(txId, built, recipient, changeAddr, Set.of(account), sendLovelace);
  }

  /**
   * Multi-account variant used by coin control: {@code accounts} are all the accounts whose UTxOs
   * the transaction spends, so the mempool view classifies the entry under each.
   */
  static MempoolView.Entry pendingEntry(
      byte[] txId,
      BuiltTransaction built,
      byte[] recipient,
      byte[] changeAddr,
      Set<Integer> accounts,
      long sendLovelace) {
    String txIdHex = HEX.formatHex(txId);
    List<String> inputs = new ArrayList<>();
    for (CoinSelector.Utxo u : built.selectedUtxos()) {
      inputs.add(HEX.formatHex(u.txId()) + "#" + u.index());
    }
    List<MempoolView.Out> outputs = new ArrayList<>();
    outputs.add(new MempoolView.Out(txIdHex + "#0", HEX.formatHex(recipient), sendLovelace, false));
    if (built.change() > 0) {
      outputs.add(
          new MempoolView.Out(txIdHex + "#1", HEX.formatHex(changeAddr), built.change(), true));
    }
    return new MempoolView.Entry(
        txIdHex,
        built.bodyCbor().length,
        sendLovelace + built.change(),
        -(sendLovelace + built.fee()),
        Set.copyOf(accounts),
        true,
        inputs,
        built.fee(),
        outputs);
  }

  /** A readable, copyable result dialog (the txid is selectable, unlike the small log). */
  private void showResult(String title, String body) {
    Alert alert = new Alert(Alert.AlertType.INFORMATION);
    alert.setTitle(title);
    alert.setHeaderText(title);
    TextArea ta = new TextArea(body);
    ta.setEditable(false);
    ta.setWrapText(true);
    ta.setPrefRowCount(4);
    alert.getDialogPane().setContent(ta);
    alert.getDialogPane().setMinWidth(540);
    alert.showAndWait();
  }

  private static String ada(long lovelace) {
    return com.zw3rk.bean.wallet.state.WalletState.formatAda(lovelace);
  }

  /**
   * Convert an ADA amount (decimal text) to an exact lovelace count. Uses {@link BigDecimal} so no
   * lovelace is lost to binary floating point — {@code
   * (long)(Double.parseDouble("4.10")*1_000_000)} truncates to {@code 4_099_999} because {@code
   * 4.10} has no exact {@code double} — whereas {@code "4.10"} here is exactly {@code 4_100_000}.
   * Rejects an amount finer than one lovelace (more than 6 fractional digits) rather than silently
   * truncating it.
   *
   * @throws NumberFormatException if the text is not a valid decimal, or is not a whole number of
   *     lovelace / is out of {@code long} range (the {@link BigDecimal} {@link ArithmeticException}
   *     is wrapped so callers keep a single {@code catch}).
   */
  static long adaToLovelace(String text) {
    try {
      // movePointRight(6): ADA has 6 decimal places, so shifting the point right by six yields the
      // lovelace count exactly. longValueExact throws if any sub-lovelace remainder survives (>6
      // fractional digits) or the value overflows a long — reject, never truncate.
      return new BigDecimal(text.trim()).movePointRight(6).longValueExact();
    } catch (ArithmeticException e) {
      // Sub-lovelace precision or out-of-range: surface as the same NumberFormatException the
      // callers already handle for malformed input, so there is a single failure path.
      throw new NumberFormatException("amount is not a whole number of lovelace: " + text);
    }
  }

  /**
   * Render a tx-submission reject reason readably. The reason is the era error as raw CBOR; we show
   * a CBOR diagnostic of its structure (e.g. {@code [6, [[0, ...]]]}) plus the raw hex, instead of
   * a meaningless {@code [B@…} array toString.
   */
  static String describeReject(byte[] reason) {
    String diag;
    try {
      diag = CborDiagnostic.toDiagnostic(reason);
    } catch (RuntimeException e) {
      diag = "(could not decode)";
    }
    return diag + "\n\nraw CBOR: " + HEX.formatHex(reason);
  }

  private void log(String message) {
    logArea.appendText(message + "\n");
    // Mirror the send log to the console too, so the submit lifecycle (tx id, accept/reject reason)
    // is visible in the wallet's stdout for debugging, not only in the in-app log pane.
    System.out.println("[send] " + message);
  }
}
