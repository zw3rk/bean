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
package com.zw3rk.bean.wallet.cli;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import com.zw3rk.bean.wallet.reg.RegSigner;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Pure (no I/O) build+sign for the headless CLI's payment shapes, over the proven components:
 * {@link CoinSelector#largestFirst} for input selection, {@link TxCborEncoder#encodeTxBody} for the
 * Conway body, {@link TransactionBuilder} for the exact (size-based) fee fixpoint, and {@link
 * RegSigner} for raw-skey witnessing (the path that landed real txs on magic-164).
 *
 * <p>Two fee modes, one per pair of methods: {@code buildSend}/{@code buildBraid} take a
 * caller-fixed flat fee (a manual {@code --fee} override — selection targets {@code amount + fee}
 * exactly and {@code inputs = outputs + fee} holds by construction); {@code buildSendAuto}/{@code
 * buildBraidAuto} take {@code minFeeA}/{@code minFeeB} and delegate the fee itself to {@link
 * TransactionBuilder}'s size-based fixpoint (select → size → fee → reselect until stable), so the
 * fee exactly covers the built+signed transaction's real byte size — no flat guess.
 *
 * <p><b>Safety by construction:</b> every builder verifies the signing key actually owns the source
 * address (blake2b-224 of the derived vkey must equal the address's payment credential) before
 * anything is signed — a wrong-key invocation fails loudly instead of producing an unspendable or
 * rejected transaction.
 */
public final class PaymentTxBuilder {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Floor for the braid's rolling chain output (output 0), in lovelace. Conway min-UTxO for a plain
   * 29-byte-address output is ~0.86 ADA on the testnets (coinsPerUTxOByte 4310); 1 ADA keeps the
   * final chain output comfortably spendable rather than dust.
   */
  static final long MIN_CHAIN_LOVELACE = 1_000_000;

  private PaymentTxBuilder() {}

  /**
   * A built and signed transaction. {@code body} is the CBOR the txid hashes; {@code fullTx} the
   * 4-element Conway wire form {@code [body, witness_set, true, null]}. Arrays are defensively
   * copied on construction; accessors return internal references (do not mutate).
   */
  public record BuiltTx(
      byte[] txId,
      byte[] body,
      byte[] fullTx,
      List<TxCborEncoder.TxInput> inputs,
      List<TxCborEncoder.Output> outputs,
      long fee) {
    public BuiltTx {
      txId = txId.clone();
      body = body.clone();
      fullTx = fullTx.clone();
      inputs = List.copyOf(inputs);
      outputs = List.copyOf(outputs);
    }
  }

  /**
   * Build a payment of {@code amount} to {@code toAddr}, change back to {@code fromAddr}:
   * largest-first selection over {@code utxos} targeting {@code amount + fee}; output 0 pays the
   * recipient, output 1 (omitted when zero) returns the change.
   *
   * @throws IllegalStateException on insufficient funds or when {@code skey} does not own {@code
   *     fromAddr}
   */
  public static BuiltTx buildSend(
      List<CoinSelector.Utxo> utxos,
      byte[] fromAddr,
      byte[] toAddr,
      long amount,
      long fee,
      byte[] skey) {
    requirePositive(amount, "amount");
    requirePositive(fee, "fee");
    requireKeyOwnsAddress(skey, fromAddr, "--from");

    long available = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
    // Fee is fixed, so select with feePerByte=0 against the full target amount+fee; the selector's
    // sole failure mode (empty) is insufficient funds.
    Optional<CoinSelector.Selection> selection = CoinSelector.largestFirst(utxos, amount + fee, 0);
    if (selection.isEmpty()) {
      throw new IllegalStateException(
          "insufficient funds: have "
              + available
              + " lovelace, need "
              + amount
              + " (amount) + "
              + fee
              + " (fee)");
    }
    List<TxCborEncoder.TxInput> inputs =
        selection.get().inputs().stream()
            .map(u -> new TxCborEncoder.TxInput(u.txId(), u.index()))
            .toList();
    long change = selection.get().totalLovelace() - amount - fee;
    byte[] body =
        TxCborEncoder.encodeTxBody(inputs, toAddr, amount, fromAddr, change, fee, /* ttl= */ 0);
    List<TxCborEncoder.Output> outputs = new ArrayList<>();
    outputs.add(new TxCborEncoder.Output(toAddr, amount));
    if (change > 0) {
      outputs.add(new TxCborEncoder.Output(fromAddr, change));
    }
    return sign(body, inputs, outputs, fee, skey);
  }

  /**
   * Auto-fee variant of {@link #buildSend}: {@code minFeeA}/{@code minFeeB} (from the node's live
   * protocol parameters) replace the flat {@code fee}, and {@link TransactionBuilder#build} — the
   * proven exact-fee fixpoint (select → size the real signed CBOR → {@code fee = minFeeB + minFeeA
   * * size} → reselect if under-covered — {@code TransactionBuilder.java:33-141}) — computes and
   * covers the fee exactly. Output order matches {@link #buildSend}: output 0 pays the recipient,
   * output 1 (omitted when zero) returns the change.
   *
   * @throws IllegalStateException on insufficient funds, dust change, a non-converging fee, or when
   *     {@code skey} does not own {@code fromAddr}
   */
  public static BuiltTx buildSendAuto(
      List<CoinSelector.Utxo> utxos,
      byte[] fromAddr,
      byte[] toAddr,
      long amount,
      long minFeeA,
      long minFeeB,
      byte[] skey) {
    requirePositive(amount, "amount");
    requireKeyOwnsAddress(skey, fromAddr, "--from");

    BuiltTransaction built =
        unwrapOrThrow(
            TransactionBuilder.build(
                utxos, toAddr, amount, fromAddr, minFeeA, minFeeB, /* ttlSlot= */ 0),
            "auto-fee send");

    List<TxCborEncoder.Output> outputs = new ArrayList<>();
    outputs.add(new TxCborEncoder.Output(toAddr, amount));
    if (built.change() > 0) {
      outputs.add(new TxCborEncoder.Output(fromAddr, built.change()));
    }
    return sign(built.bodyCbor(), built.inputs(), outputs, built.fee(), skey);
  }

  /**
   * Build a chain of {@code count} self-payments at {@code addr}: tx_1 spends the largest UTxO;
   * each tx_i then spends tx_{i-1}'s <b>output 0</b> (the rolling remainder), pays {@code amount}
   * to self as output 1, and rolls {@code remainder - amount - fee} forward as output 0. Every txid
   * is computed locally (blake2b-256 of the body), so the whole chain exists before anything is
   * submitted — the load-gen shape for the forge land-proof.
   *
   * @throws IllegalStateException up-front (before building anything) when the largest UTxO cannot
   *     fund {@code count * (amount + fee)} plus the {@link #MIN_CHAIN_LOVELACE} floor, when no
   *     UTxO exists, or when {@code skey} does not own {@code addr}
   */
  public static List<BuiltTx> buildBraid(
      List<CoinSelector.Utxo> utxos, byte[] addr, int count, long amount, long fee, byte[] skey) {
    if (count < 1) {
      throw new IllegalArgumentException("count must be >= 1, got " + count);
    }
    requirePositive(amount, "amount");
    requirePositive(fee, "fee");
    requireKeyOwnsAddress(skey, addr, "--addr");

    CoinSelector.Utxo start =
        utxos.stream()
            .max(Comparator.comparingLong(CoinSelector.Utxo::lovelace))
            .orElseThrow(() -> new IllegalStateException("no UTxO at the braid address"));
    long needed = (long) count * (amount + fee) + MIN_CHAIN_LOVELACE;
    if (start.lovelace() < needed) {
      throw new IllegalStateException(
          "braid chain would run dry: largest UTxO holds "
              + start.lovelace()
              + " lovelace but "
              + count
              + " hops of (amount "
              + amount
              + " + fee "
              + fee
              + ") + "
              + MIN_CHAIN_LOVELACE
              + " chain floor need "
              + needed);
    }

    List<BuiltTx> chain = new ArrayList<>(count);
    byte[] prevTxId = start.txId();
    int prevIx = start.index();
    long prevValue = start.lovelace();
    for (int i = 0; i < count; i++) {
      List<TxCborEncoder.TxInput> inputs = List.of(new TxCborEncoder.TxInput(prevTxId, prevIx));
      long remainder = prevValue - amount - fee; // >= MIN_CHAIN_LOVELACE by the up-front check
      // Output 0 = the rolling chain remainder (what tx_{i+1} spends); output 1 = the self-payment.
      byte[] body =
          TxCborEncoder.encodeTxBody(inputs, addr, remainder, addr, amount, fee, /* ttl= */ 0);
      List<TxCborEncoder.Output> outputs =
          List.of(
              new TxCborEncoder.Output(addr, remainder), new TxCborEncoder.Output(addr, amount));
      BuiltTx tx = sign(body, inputs, outputs, fee, skey);
      chain.add(tx);
      prevTxId = tx.txId();
      prevIx = 0;
      prevValue = remainder;
    }
    return chain;
  }

  /**
   * Auto-fee variant of {@link #buildBraid}: {@code minFeeA}/{@code minFeeB} replace the flat
   * {@code fee}, and each hop's fee is computed by {@link TransactionBuilder#buildExplicit} (the
   * same exact-fee fixpoint {@link #buildSendAuto} uses, over the single known input — no
   * sub-selection needed since a braid hop always spends exactly one UTxO). Feasibility is no
   * longer checked up-front against a flat per-hop cost (the fee varies with each hop's real signed
   * size); instead a hop that cannot cover {@code amount + fee} fails loudly at that hop, naming
   * it.
   *
   * <p><b>Output order differs from {@link #buildBraid}.</b> {@code buildExplicit} always encodes
   * its fixed {@code recipientAmount} first: output 0 is the self-payment ({@code amount}), output
   * 1 (omitted when exactly zero) is the residual — the rolling chain remainder tx_{i+1} spends.
   * This is the <em>opposite</em> position from the manual path's {@code [remainder, amount]}
   * above. Callers must not assume a fixed output index across the two builders; derive "which
   * output is the chain-forward remainder" by value ({@code total - amount}), not position — see
   * {@code WalletCliMain.braid}.
   *
   * @throws IllegalStateException up-front when no UTxO exists or {@code skey} does not own {@code
   *     addr}; per-hop on insufficient funds, dust change, or a non-converging fee (named by hop
   *     index)
   */
  public static List<BuiltTx> buildBraidAuto(
      List<CoinSelector.Utxo> utxos,
      byte[] addr,
      int count,
      long amount,
      long minFeeA,
      long minFeeB,
      byte[] skey) {
    if (count < 1) {
      throw new IllegalArgumentException("count must be >= 1, got " + count);
    }
    requirePositive(amount, "amount");
    requireKeyOwnsAddress(skey, addr, "--addr");

    CoinSelector.Utxo start =
        utxos.stream()
            .max(Comparator.comparingLong(CoinSelector.Utxo::lovelace))
            .orElseThrow(() -> new IllegalStateException("no UTxO at the braid address"));

    List<BuiltTx> chain = new ArrayList<>(count);
    CoinSelector.Utxo prev = start;
    for (int i = 0; i < count; i++) {
      BuiltTransaction built =
          unwrapOrThrow(
              TransactionBuilder.buildExplicit(
                  List.of(prev),
                  addr,
                  amount,
                  addr,
                  /* sendAll= */ false,
                  minFeeA,
                  minFeeB,
                  /* ttlSlot= */ 0),
              "auto-fee braid hop " + (i + 1) + "/" + count);

      List<TxCborEncoder.Output> outputs = new ArrayList<>();
      outputs.add(new TxCborEncoder.Output(addr, amount));
      if (built.change() > 0) {
        outputs.add(new TxCborEncoder.Output(addr, built.change()));
      }
      BuiltTx tx = sign(built.bodyCbor(), built.inputs(), outputs, built.fee(), skey);
      chain.add(tx);

      // The remainder lands at output index 1 when non-zero (the common case — the next hop
      // spends it); a remainder of exactly 0 omits the output, which is only valid as the LAST
      // hop (nothing left to roll forward) — a mid-chain zero-remainder surfaces naturally as
      // InsufficientFunds on the next iteration (0 lovelace cannot cover amount + fee).
      prev = new CoinSelector.Utxo(tx.txId(), built.change() > 0 ? 1 : 0, built.change(), addr);
    }
    return chain;
  }

  /** Sign {@code body} with the single payment key and assemble the wire tx (RegSigner path). */
  private static BuiltTx sign(
      byte[] body,
      List<TxCborEncoder.TxInput> inputs,
      List<TxCborEncoder.Output> outputs,
      long fee,
      byte[] skey) {
    byte[] fullTx = RegSigner.signTx(body, List.of(skey));
    return new BuiltTx(RegSigner.txId(body), body, fullTx, inputs, outputs, fee);
  }

  /**
   * Unwrap a {@link BuildResult} from the exact-fee builders ({@link TransactionBuilder#build}/
   * {@link TransactionBuilder#buildExplicit}) or throw a labelled {@link IllegalStateException} —
   * the same failure taxonomy the GUI's {@code App}/{@code SendPanel} already switch over, reused
   * here rather than re-deriving fee-failure messages.
   */
  private static BuiltTransaction unwrapOrThrow(BuildResult result, String label) {
    if (result instanceof BuildResult.Built ok) {
      return ok.transaction();
    }
    throw new IllegalStateException(
        label
            + ": "
            + switch (result) {
              case BuildResult.InsufficientFunds f ->
                  "insufficient funds: have "
                      + f.available()
                      + " lovelace, need at least "
                      + f.required()
                      + " lovelace (amount + fee)";
              case BuildResult.DustChange d ->
                  "change "
                      + d.change()
                      + " lovelace is below the minimum UTxO "
                      + d.minUtxo()
                      + " lovelace — send more, send all, or select fewer inputs";
              case BuildResult.FeeDidNotConverge ignored -> "fee did not converge";
              case BuildResult.Built ignored -> ""; // unreachable — handled by the guard above
            });
  }

  /**
   * Require that {@code skey}'s derived vkey hashes (blake2b-224) to the payment credential of
   * {@code addrBytes} (bytes 1..29 of a CIP-0019 enterprise/base address). Prevents signing with a
   * key that cannot spend from the address.
   */
  static void requireKeyOwnsAddress(byte[] skey, byte[] addrBytes, String label) {
    if (addrBytes.length < 29) {
      throw new IllegalStateException(
          label + " address payload is " + addrBytes.length + " bytes — not a CIP-0019 address");
    }
    byte[] expected = Blake2b.hash224(Ed25519.derivePublicKey(skey));
    for (int i = 0; i < 28; i++) {
      if (addrBytes[1 + i] != expected[i]) {
        byte[] actual = new byte[28];
        System.arraycopy(addrBytes, 1, actual, 0, 28);
        throw new IllegalStateException(
            "signing key does not own the "
                + label
                + " address: key hash "
                + HEX.formatHex(expected)
                + " != address payment credential "
                + HEX.formatHex(actual));
      }
    }
  }

  private static void requirePositive(long v, String what) {
    if (v <= 0) {
      throw new IllegalArgumentException(what + " must be positive, got " + v);
    }
  }
}
