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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Asset;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Components;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Input;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Output;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.TransactionView;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Value;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The Dijkstra body format for {@code ledger-conway}'s owner-neutral transaction-value projection
 * ({@link LedgerTransactionProjection}) — WS79 (WS75-REVIEW / WS77-REVIEW F4).
 *
 * <p>{@link LedgerTransactionProjection} exposes a {@code fromBody(byte[], boolean, BodyFormat)}
 * entry whose {@code BodyFormat} is {@code CONWAY} or {@code PRE_CONWAY} only, both read at decoder
 * version 9. It cannot gain a Dijkstra value directly: {@code ledger-conway} sits at module layer 3
 * and {@code ledger-dijkstra} at layer 4 (ADR-0009, {@code config/architecture/module-layers.tsv}),
 * so {@code ledger-conway} must not depend back on the decoder that actually knows how to read a
 * Dijkstra body (key 14 {@code guards}, 23 {@code sub_transactions}, 25 {@code direct_deposits}, 26
 * {@code account_balance_intervals} — {@link DijkstraTx#decodeBody(byte[])}, decoder version 12,
 * WS75/WS77 RecD framing). Nor can {@code ledger-conway} add a reuse point that accepts an
 * already-decoded {@code Transaction}: {@code LedgerTransactionProjectionTest
 * .publicApiDoesNotExposeMutableLedgerImplementationFamilies} fail-closed asserts that no provider
 * type (incl. {@code Transaction}) ever appears in this facade's public signatures — a boundary
 * this class must respect too, not route around.
 *
 * <p>This class is therefore the Dijkstra-side counterpart: it decodes at version 12 through {@link
 * DijkstraTx#decodeBody(byte[])} (which already reuses {@code ConwayTx.decodeBody} for every
 * Conway-shared field after splitting its own keys off) and maps the embedded {@link
 * DijkstraTransaction#conway()} view's inputs/outputs/fee/txid into {@code
 * LedgerTransactionProjection}'s OWN owner-neutral value types ({@link TransactionView}, {@link
 * Input}, {@link Output}, {@link Value}, {@link Asset}, {@link Components} — all public records
 * with public constructors), by the identical mapping {@code LedgerTransactionProjection.project}
 * applies for every other format, so a consumer sees byte-identical field semantics across every
 * era. The Dijkstra-only fields (guards, sub-transactions, direct deposits, account-balance
 * intervals) carry no projected value in this facade and are not exposed here; neither is the
 * certificate/governance event projection ({@code LedgerStateEventProjection}) — mapping its full
 * certificate set for Dijkstra (tags 0/1 removed, tag 19 added) is a larger lift left for a
 * separate owner decision.
 */
public final class DijkstraTransactionProjection {

  private static final Comparator<Asset> ASSET_ORDER =
      (left, right) -> {
        int policy = Arrays.compareUnsigned(left.policyId(), right.policyId());
        return policy != 0 ? policy : Arrays.compareUnsigned(left.assetName(), right.assetName());
      };

  private DijkstraTransactionProjection() {}

  /**
   * Project one exact Dijkstra transaction body ({@code transaction_body}, decoder version 12) —
   * the Dijkstra counterpart of {@link LedgerTransactionProjection#fromBody(byte[], boolean,
   * com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.BodyFormat)}.
   *
   * <p>The transaction carries no decoded witness set or auxiliary data (neither does the
   * Conway/pre-Conway {@code fromBody}), so {@link TransactionView#standaloneCbor()} is synthetic
   * (an empty witness set, no auxiliary data), not the original envelope.
   *
   * @param bodyCbor the exact {@code transaction_body} bytes
   * @param phase2Valid the transaction's phase-2 validity
   * @return its owner-neutral value projection
   * @throws RuntimeException if the body is malformed, carries trailing bytes, or an out-of-level
   *     Dijkstra key (see {@link DijkstraTx#decodeBody(byte[])})
   */
  public static TransactionView fromBody(byte[] bodyCbor, boolean phase2Valid) {
    byte[] body = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
    // ZD144: judge the ORIGINAL bytes at decoder version 12 first. decodeBody reads the body
    // normalized, and the normalization silently rewrites the header-first record framing
    // (`9f ff f1 ...`) that version 12 refuses, so the refusal would never fire below.
    TxPartGrammar.check(body, TxPartGrammar.Part.BODY, TxEnvelope.DIJKSTRA_DECODER_VERSION);
    DijkstraTransaction decoded = DijkstraTx.decodeBody(body);
    Transaction transaction = decoded.conway();

    List<Input> inputs =
        transaction.inputs().stream().map(in -> new Input(in.txId(), in.index())).toList();
    List<Input> referenceInputs =
        transaction.referenceInputs().stream().map(in -> new Input(in.txId(), in.index())).toList();
    List<Output> outputs =
        transaction.outputs().stream().map(DijkstraTransactionProjection::projectOutput).toList();

    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(phase2Valid)
            .writeNull()
            .toByteArray();

    return new TransactionView(
        decoded.txId(),
        inputs,
        referenceInputs,
        outputs,
        transaction.fee(),
        phase2Valid,
        new Components(body, witnesses, null),
        standalone);
  }

  private static Output projectOutput(Transaction.Output output) {
    List<Asset> assets =
        output.value().multiAsset().quantities().entrySet().stream()
            .map(DijkstraTransactionProjection::projectAsset)
            .sorted(ASSET_ORDER)
            .toList();
    return new Output(output.address(), new Value(output.value().coin(), assets));
  }

  private static Asset projectAsset(Map.Entry<AssetId, BigInteger> entry) {
    return new Asset(entry.getKey().policyId(), entry.getKey().assetName(), entry.getValue());
  }
}
