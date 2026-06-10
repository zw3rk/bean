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
 * Encodes ledger types as Plutus Data (CBOR) for ScriptContext.
 *
 * <p>ScriptContext = Constr 0 [TxInfo, ScriptPurpose]
 * <p>TxInfo = Constr 0 [inputs, outputs, fee, mint, dcert, wdrl,
 *                        validRange, signatories, redeemers, data, id]
 */
public final class ScriptDataBuilder {

  private ScriptDataBuilder() {}

  // ---- Primitives -----------------------------------------------------------

  static byte[] constr(long tag, List<byte[]> fields) {
    List<UplcAst.Const> consts = new ArrayList<>();
    for (byte[] f : fields) consts.add(new UplcAst.Const.DataValue(f));
    return Builtins.encodeCborConstr(BigInteger.valueOf(tag),
        new UplcAst.Const.ProtoList(consts));
  }
  static byte[] constr0(List<byte[]> fields) { return constr(0, fields); }
  static byte[] constr0(byte[] a) { return constr0(List.of(a)); }

  static byte[] i(long n) { return Builtins.encodeCborInteger(BigInteger.valueOf(n)); }
  static byte[] b(byte[] bytes) { return Builtins.encodeCborByteString(bytes); }

  static byte[] list(List<byte[]> items) {
    List<UplcAst.Const> consts = new ArrayList<>();
    for (byte[] item : items) consts.add(new UplcAst.Const.DataValue(item));
    return Builtins.encodeCborList(new UplcAst.Const.ProtoList(consts));
  }

  static byte[] map(List<byte[]> pairs) {
    List<UplcAst.Const.ProtoPair> pl = new ArrayList<>();
    for (int i = 0; i < pairs.size(); i += 2)
      pl.add(new UplcAst.Const.ProtoPair(
          new UplcAst.Const.DataValue(pairs.get(i)),
          new UplcAst.Const.DataValue(pairs.get(i + 1))));
    return Builtins.encodeCborMap(pl);
  }

  // ---- Address / Credential -------------------------------------------------

  static byte[] credential(Credential cred) {
    return cred.isScript()
        ? constr(1, List.of(b(cred.hash())))
        : constr0(b(cred.hash()));
  }

  static byte[] noStakingCredential() { return constr(1, List.of()); }

  // ---- Value ----------------------------------------------------------------

  /** Encode a TX Value: Map of currencySymbol → Map of tokenName → int. */
  static byte[] value(long adaAmount) {
    byte[] adaMap = map(List.of(b(new byte[0]), i(adaAmount)));
    return map(List.of(b(new byte[0]), adaMap));
  }

  /** Encode a full Value with multi-asset. */
  static byte[] value(Transaction.Value v) {
    List<byte[]> outer = new ArrayList<>();
    outer.add(b(new byte[0]));
    byte[] adaInner = map(List.of(b(new byte[0]), i(v.coin())));
    outer.add(adaInner);
    if (v.multiAsset() != null) {
      for (var e : v.multiAsset().quantities().entrySet()) {
        byte[] policyId = e.getKey().policyId();
        List<byte[]> inner = new ArrayList<>();
        inner.add(b(e.getKey().assetName()));
        inner.add(i(e.getValue().longValue()));
        outer.add(b(policyId));
        outer.add(map(inner));
      }
    }
    return map(outer);
  }

  /** Encode a mint MultiAsset — ADA is always zero for mint. */
  static byte[] valueMultiAsset(MultiAsset ma) {
    List<byte[]> outer = new ArrayList<>();
    outer.add(b(new byte[0]));
    outer.add(map(List.of(b(new byte[0]), i(0))));
    for (var e : ma.quantities().entrySet()) {
      byte[] policyId = e.getKey().policyId();
      List<byte[]> inner = new ArrayList<>();
      inner.add(b(e.getKey().assetName()));
      inner.add(i(e.getValue().longValue()));
      outer.add(b(policyId));
      outer.add(map(inner));
    }
    return map(outer);
  }

  /** Encode DCerts as a list of Constr. Simplified: return empty list. */
  static byte[] encodeCerts(Certificates certs) { return list(List.of()); }

  /** Encode withdrawals as an empty map. Full encoding needs staking credential encoding. */
  static byte[] encodeWithdrawals(long wdrl) { return map(List.of()); }

  /** Encode validity interval as (lower, upper) time bounds. */
  static byte[] encodeValidityInterval(Transaction.ValidityInterval vi) {
    boolean hasLower = vi.start().isPresent();
    boolean hasUpper = vi.end().isPresent();
    byte[] lower = hasLower ? constr(1, List.of(constr0(i(vi.start().getAsLong()))))
        : constr0(List.of(constr0(i(-1))));
    byte[] upper = hasUpper ? constr(1, List.of(constr0(i(vi.end().getAsLong()))))
        : constr0(List.of(constr0(i(-1))));
    return constr0(List.of(lower, upper));
  }

  // ---- TxOutRef / TxInInfo --------------------------------------------------

  static byte[] txOutRef(Transaction.Input input) {
    return constr0(List.of(constr0(b(input.txId())), i(input.index())));
  }

  // ---- ScriptPurpose --------------------------------------------------------

  static byte[] spendingPurpose(Transaction.Input input) {
    return constr0(txOutRef(input));
  }

  static byte[] mintingPurpose(byte[] policyId) {
    return constr(1, List.of(b(policyId)));
  }

  // ---- Full TxInfo ----------------------------------------------------------

  /** Build TxInfo from a real transaction. */
  static byte[] buildTxInfo(Transaction tx) {
    // inputs: [* TxInInfo] — just TxOutRef for simplicity
    List<byte[]> inputs = new ArrayList<>();
    for (Transaction.Input in : tx.inputs()) inputs.add(txOutRef(in));

    // outputs: [* TxOut] — address + value + datum + refScript
    List<byte[]> outputs = new ArrayList<>();
    for (Transaction.Output out : tx.outputs()) {
      byte[] addr = constr0(List.of(
          credential(extractCredential(out)), noStakingCredential()));
      byte[] val = value(out.value());
      byte[] datum = noStakingCredential();
      byte[] refScript = noStakingCredential();
      outputs.add(constr0(List.of(addr, val, datum, refScript)));
    }

    // fee: Value
    byte[] fee = value(tx.fee());

    // mint: MultiAsset value
    byte[] mint = valueMultiAsset(tx.mint());

    // dcert: empty list
    byte[] dcert = list(List.of());

    // wdrl: empty map
    byte[] wdrl = map(List.of());

    // validRange: always true
    byte[] validRange = constr0(List.of(
        constr0(List.of(constr0(i(-1)))), // lower = NegInf
        constr0(List.of(constr0(i(-1)))))); // upper = PosInf

    // signatories: empty list
    byte[] signatories = list(List.of());

    // redeemers: empty map
    byte[] redeemers = map(List.of());

    // data: empty map
    byte[] data = map(List.of());

    // id: TxId (Constr 0 [bytes])
    byte[] id = constr0(b(tx.txId()));

    return constr0(List.of(list(inputs), list(outputs), fee, mint,
        dcert, wdrl, validRange, signatories, redeemers, data, id));
  }

  /** Extract the payment credential from an output address. */
  private static Credential extractCredential(Transaction.Output out) {
    Credential cred = Addresses.paymentCredentialOf(out.address());
    return cred != null ? cred : Credential.keyHash(new byte[28]);
  }

  // ---- ScriptContext --------------------------------------------------------

  /** Build the full ScriptContext for a spending script. */
  public static byte[] buildSpendingContext(Transaction.Input spentInput, Transaction tx) {
    if (tx == null) {
      // Minimal context for testing
      return buildSpendingContextMinimal(spentInput);
    }
    byte[] txInfo = buildTxInfo(tx);
    byte[] purpose = spendingPurpose(spentInput);
    return constr0(List.of(txInfo, purpose));
  }

  /** Minimal ScriptContext without full TxInfo (for testing/bootstrapping). */
  public static byte[] buildSpendingContextMinimal(Transaction.Input spentInput) {
    byte[] purpose = spendingPurpose(spentInput);
    byte[] txInfo = constr0(List.of(
        list(List.of()), list(List.of()), map(List.of()), map(List.of()),
        list(List.of()), map(List.of()),
        constr0(List.of(constr0(List.of(constr0(i(-1)))),
            constr0(List.of(constr0(i(-1)))))),
        list(List.of()), map(List.of()), map(List.of()),
        constr0(b(new byte[32]))));
    return constr0(List.of(txInfo, purpose));
  }

  /** Legacy: minimal context (testing only). */
  public static byte[] buildSpendingContext(Transaction.Input spentInput) {
    return buildSpendingContext(spentInput, null);
  }

  /** Build an empty/minimal context. */
  public static byte[] buildEmptyContext() {
    return buildSpendingContext(new Transaction.Input(new byte[32], 0));
  }
}
