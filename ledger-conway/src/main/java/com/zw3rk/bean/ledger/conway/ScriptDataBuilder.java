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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * Encodes ledger types as Plutus Data (CBOR-tagged structure) for the
 * {@code ScriptContext} argument passed to UPLC scripts during phase-2
 * validation.
 *
 * <p>Plutus Data is a CBOR-based format. This builder uses the Data encoding
 * helpers from {@link Builtins} to produce well-formed {@code DataValue} CBOR.
 *
 * <p>Usage:
 * <pre>{@code
 *   byte[] ctxCbor = ScriptDataBuilder.forSpending(txOutRef, tx, utxo, pparams)
 *       .build();
 * }</pre>
 */
public final class ScriptDataBuilder {

  private ScriptDataBuilder() {}

  // ---- Constr helpers -------------------------------------------------------

  /** Encode a Constr with tag and fields as CBOR. */
  static byte[] constr(long tag, List<byte[]> fields) {
    List<UplcAst.Const> consts = new ArrayList<>();
    for (byte[] field : fields) consts.add(new UplcAst.Const.DataValue(field));
    return Builtins.encodeCborConstr(BigInteger.valueOf(tag),
        new UplcAst.Const.ProtoList(consts));
  }

  /** Encode a Constr with tag 0 and fields. */
  static byte[] constr0(List<byte[]> fields) { return constr(0, fields); }
  static byte[] constr0(byte[] a) { return constr0(List.of(a)); }

  /** Encode an integer as Plutus Data. */
  static byte[] i(long n) { return Builtins.encodeCborInteger(BigInteger.valueOf(n)); }

  /** Encode a bytestring as Plutus Data. */
  static byte[] b(byte[] bytes) { return Builtins.encodeCborByteString(bytes); }

  /** Encode a list of Data values as Plutus Data. */
  static byte[] list(List<byte[]> items) {
    List<UplcAst.Const> consts = new ArrayList<>();
    for (byte[] item : items) consts.add(new UplcAst.Const.DataValue(item));
    return Builtins.encodeCborList(new UplcAst.Const.ProtoList(consts));
  }

  /** Encode a map of Data→Data pairs as Plutus Data. */
  static byte[] map(List<byte[]> pairs) {
    List<UplcAst.Const.ProtoPair> pairList = new ArrayList<>();
    for (int i = 0; i < pairs.size(); i += 2) {
      pairList.add(new UplcAst.Const.ProtoPair(
          new UplcAst.Const.DataValue(pairs.get(i)),
          new UplcAst.Const.DataValue(pairs.get(i + 1))));
    }
    return Builtins.encodeCborMap(pairList);
  }

  // ---- Address / Credential -------------------------------------------------

  /** Encodes a payment credential as Plutus Data. */
  static byte[] credential(Credential cred) {
    return cred.isScript()
        ? constr(1, List.of(b(cred.hash())))
        : constr0(b(cred.hash()));
  }

  /** Build an empty ScriptContext (for non-spending purposes). */
  public static byte[] buildEmptyContext() {
    return buildSpendingContext(new Transaction.Input(new byte[32], 0));
  }
  static byte[] noStakingCredential() { return constr(1, List.of()); }

  // ---- TxOutRef / TxInInfo --------------------------------------------------

  /** Encodes a TxOutRef: Constr 0 [Constr 0 [txId], index]. */
  static byte[] txOutRef(Transaction.Input input) {
    return constr0(List.of(constr0(b(input.txId())), i(input.index())));
  }

  // ---- ScriptPurpose --------------------------------------------------------

  /** Encodes Spending(txOutRef) as Plutus Data. */
  static byte[] spendingPurpose(Transaction.Input input) {
    return constr0(txOutRef(input));
  }

  // ---- ScriptContext --------------------------------------------------------

  /**
   * Build the full ScriptContext for a spending script.
   * ScriptContext = Constr 0 [TxInfo, ScriptPurpose].
   *
   * <p>This is a minimal implementation that provides enough context for
   * simple spending validators. Full TxInfo (with all outputs, mint, certs,
   * etc.) will be added incrementally.
   */
  public static byte[] buildSpendingContext(Transaction.Input spentInput) {
    // Minimal ScriptContext: just the purpose (spending)
    byte[] purpose = spendingPurpose(spentInput);

    // TxInfo: minimal — empty inputs/outputs, zero fee, empty rest
    byte[] txInfo =
        constr0(
            List.of(
                list(List.of()), // inputs (empty)
                list(List.of()), // outputs (empty)
                map(List.of()),  // fee (Value = map of CS→TokenName→Int)
                map(List.of()),  // mint
                list(List.of()), // dcert
                map(List.of()),  // wdrl
                constr0(List.of( // validRange = always true
                    constr0(List.of(constr0(i(-1L)))),  // lower bound NegInf
                    constr0(List.of(constr0(i(-1L))))   // upper bound PosInf
                )),
                list(List.of()), // signatories
                map(List.of()),  // redeemers
                map(List.of()),  // data
                constr0(b(new byte[32])))); // id (zero txId)

    return constr0(List.of(txInfo, purpose));
  }
}
