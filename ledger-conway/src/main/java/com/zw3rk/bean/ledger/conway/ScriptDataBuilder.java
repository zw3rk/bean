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
 * Byte-exact encoders for the constituent types of a Plutus {@code ScriptContext}, emitting each as
 * Plutus {@code Data} (CBOR). These are the shared primitives; the per-version {@code TxInfo} /
 * {@code ScriptContext} assembly lives in {@link ScriptContextBuilder}.
 *
 * <p><b>Correctness is byte-for-byte.</b> A script sees the context as {@code Data}; any difference
 * in Constr tag, field order, or map ordering changes what the script inspects (and its ex-units),
 * so this mirrors {@code IntersectMBO/plutus} ({@code PlutusLedgerApi.{V1,V2,V3}}) and the ledger's
 * construction exactly. See <a
 * href="../../../../../../../../../lode/research/plutus/scriptcontext-encoding.md">scriptcontext-encoding.md</a>.
 *
 * <p>Key invariants enforced here: the Plutus {@code ToData} encoder does <b>not</b> sort maps —
 * all ordering is imposed by the caller (the ledger). {@code Bool}: False=Constr&nbsp;0,
 * True=Constr&nbsp;1. {@code Maybe}: Just=Constr&nbsp;0&nbsp;[x], Nothing=Constr&nbsp;1&nbsp;[].
 * {@code TxId} and all hash/bytes newtypes encode as a <b>bare</b> bytestring (not {@code Constr 0
 * [B]}); {@code Lovelace}/ {@code POSIXTime} as a bare integer; {@code Value} as a bare nested map.
 */
public final class ScriptDataBuilder {

  private ScriptDataBuilder() {}

  // ---- Plutus Data primitives ----------------------------------------------

  /** {@code Constr tag fields}. */
  static byte[] constr(long tag, List<byte[]> fields) {
    List<UplcAst.Const> consts = new ArrayList<>(fields.size());
    for (byte[] f : fields) {
      consts.add(new UplcAst.Const.DataValue(f));
    }
    return Builtins.encodeCborConstr(BigInteger.valueOf(tag), new UplcAst.Const.ProtoList(consts));
  }

  /** Integer ({@code I}). */
  static byte[] i(long n) {
    return Builtins.encodeCborInteger(BigInteger.valueOf(n));
  }

  /** Integer ({@code I}) from a {@link BigInteger} (asset quantities, large coins). */
  static byte[] iBig(BigInteger n) {
    return Builtins.encodeCborInteger(n);
  }

  /** Byte string ({@code B}). */
  static byte[] b(byte[] bytes) {
    return Builtins.encodeCborByteString(bytes);
  }

  /** {@code Data} list node from already-encoded element {@code Data}. */
  static byte[] list(List<byte[]> items) {
    List<UplcAst.Const> consts = new ArrayList<>(items.size());
    for (byte[] item : items) {
      consts.add(new UplcAst.Const.DataValue(item));
    }
    return Builtins.encodeCborList(new UplcAst.Const.ProtoList(consts));
  }

  /**
   * {@code Data} map node from already-encoded (key, value) {@code Data} pairs, in caller order.
   */
  static byte[] map(List<byte[][]> pairs) {
    List<UplcAst.Const.ProtoPair> pl = new ArrayList<>(pairs.size());
    for (byte[][] kv : pairs) {
      pl.add(
          new UplcAst.Const.ProtoPair(
              new UplcAst.Const.DataValue(kv[0]), new UplcAst.Const.DataValue(kv[1])));
    }
    return Builtins.encodeCborMap(pl);
  }

  /** {@code Bool}: False=Constr 0, True=Constr 1. */
  static byte[] bool(boolean v) {
    return constr(v ? 1 : 0, List.of());
  }

  /** {@code Just x} = Constr 0 [x]. */
  static byte[] just(byte[] x) {
    return constr(0, List.of(x));
  }

  /** {@code Nothing} = Constr 1 []. */
  static byte[] nothing() {
    return constr(1, List.of());
  }

  // ---- Credential / Address ------------------------------------------------

  /** {@code Credential}: PubKeyCredential=Constr 0, ScriptCredential=Constr 1. */
  static byte[] credential(Credential c) {
    return c.isScript() ? constr(1, List.of(b(c.hash()))) : constr(0, List.of(b(c.hash())));
  }

  /**
   * {@code StakingCredential}: StakingHash=Constr 0 [Credential]. (StakingPtr unhandled — rare.)
   */
  static byte[] stakingHash(Credential c) {
    return constr(0, List.of(credential(c)));
  }

  /**
   * {@code Maybe StakingCredential} for an address's optional stake part ({@code null} ⇒ Nothing).
   */
  static byte[] maybeStaking(Credential stake) {
    return stake == null ? nothing() : just(stakingHash(stake));
  }

  /** {@code Address} = Constr 0 [Credential, Maybe StakingCredential]. */
  static byte[] address(Credential payment, Credential stake) {
    return constr(0, List.of(credential(payment), maybeStaking(stake)));
  }

  // ---- Value ---------------------------------------------------------------

  /**
   * Encode a {@code Value} (nested {@code Map CurrencySymbol (Map TokenName Integer)}) with the
   * consensus ordering: the ada entry ({@code "" -> {"" -> coin}}) first (when {@code includeAda}),
   * then policies ascending by policy-id bytes, asset names ascending by name bytes. {@code
   * includeAda=false} omits the ada entry entirely (the V3 {@code MintValue} shape).
   */
  static byte[] value(long coin, MultiAsset assets, boolean includeAda) {
    List<byte[][]> outer = new ArrayList<>();
    if (includeAda) {
      outer.add(new byte[][] {b(EMPTY), map(List.<byte[][]>of(new byte[][] {b(EMPTY), i(coin)}))});
    }
    // Group asset quantities by policy id, both levels ascending by unsigned bytes.
    List<byte[]> policies = new ArrayList<>();
    for (AssetId aid : assets.quantities().keySet()) {
      if (policies.stream().noneMatch(p -> java.util.Arrays.equals(p, aid.policyId()))) {
        policies.add(aid.policyId());
      }
    }
    policies.sort((x, y) -> java.util.Arrays.compareUnsigned(x, y));
    for (byte[] policy : policies) {
      List<AssetId> names = new ArrayList<>();
      for (AssetId aid : assets.quantities().keySet()) {
        if (java.util.Arrays.equals(aid.policyId(), policy)) {
          names.add(aid);
        }
      }
      names.sort((x, y) -> java.util.Arrays.compareUnsigned(x.assetName(), y.assetName()));
      List<byte[][]> inner = new ArrayList<>(names.size());
      for (AssetId aid : names) {
        inner.add(new byte[][] {b(aid.assetName()), iBig(assets.quantities().get(aid))});
      }
      outer.add(new byte[][] {b(policy), map(inner)});
    }
    return map(outer);
  }

  /**
   * V1/V2 {@code txInfoMint}: a {@code Value} that always carries a leading {@code "" -> {"" ->
   * 0}}.
   */
  static byte[] mintValueV1V2(MultiAsset mint) {
    return value(0, mint, true);
  }

  /** V3 {@code txInfoMint} ({@code MintValue}): the multi-asset map with <b>no</b> ada entry. */
  static byte[] mintValueV3(MultiAsset mint) {
    return value(0, mint, false);
  }

  // ---- Validity interval ---------------------------------------------------

  /**
   * Encode a {@code POSIXTimeRange} from a {@link Transaction.ValidityInterval}. The ledger builds:
   * empty ⇒ {@code (NegInf, incl)..(PosInf, incl)}; lower {@code t} ⇒ {@code Finite t} inclusive;
   * upper {@code t} (Conway) ⇒ {@code Finite t} <b>exclusive</b>. Interval = Constr 0 [lower,
   * upper]; each bound = Constr 0 [Extended, Closure(Bool)]; Extended: NegInf=0, Finite=1[a],
   * PosInf=2.
   *
   * <p>Note: phase-2 sees POSIX <em>time</em>; the ledger converts slots via the epoch/slot
   * schedule. bean stores slot bounds, so a precise encoding needs that conversion ({@code TODO} —
   * until then the structural shape and present/absent bounds are exact, the Finite values are
   * slots).
   */
  static byte[] validityInterval(Transaction.ValidityInterval vi) {
    byte[] lower =
        vi.start().isPresent()
            ? constr(0, List.of(constr(1, List.of(i(vi.start().getAsLong()))), bool(true)))
            : constr(0, List.of(constr(0, List.of()), bool(true)));
    byte[] upper =
        vi.end().isPresent()
            ? constr(0, List.of(constr(1, List.of(i(vi.end().getAsLong()))), bool(false)))
            : constr(0, List.of(constr(2, List.of()), bool(true)));
    return constr(0, List.of(lower, upper));
  }

  // ---- TxOutRef / TxInInfo / TxOut -----------------------------------------

  /** {@code TxOutRef} = Constr 0 [TxId(bare B), idx(I)]. */
  static byte[] txOutRef(Transaction.Input input) {
    return constr(0, List.of(b(input.txId()), i(input.index())));
  }

  /** {@code TxInInfo} = Constr 0 [TxOutRef, resolved TxOut]. */
  static byte[] txInInfo(byte[] outRef, byte[] resolvedTxOut) {
    return constr(0, List.of(outRef, resolvedTxOut));
  }

  /** V1 {@code TxOut} = Constr 0 [Address, Value, Maybe DatumHash]. */
  static byte[] txOutV1(byte[] addr, byte[] val, byte[] maybeDatumHash) {
    return constr(0, List.of(addr, val, maybeDatumHash));
  }

  /** V2/V3 {@code TxOut} = Constr 0 [Address, Value, OutputDatum, Maybe ScriptHash]. */
  static byte[] txOutV2(byte[] addr, byte[] val, byte[] outputDatum, byte[] maybeRefScript) {
    return constr(0, List.of(addr, val, outputDatum, maybeRefScript));
  }

  /** {@code OutputDatum}: NoOutputDatum=Constr 0 []. */
  static byte[] noOutputDatum() {
    return constr(0, List.of());
  }

  /** {@code OutputDatum}: OutputDatumHash=Constr 1 [DatumHash]. */
  static byte[] outputDatumHash(byte[] hash) {
    return constr(1, List.of(b(hash)));
  }

  /** {@code OutputDatum}: OutputDatum (inline)=Constr 2 [Datum]. */
  static byte[] outputDatumInline(byte[] datumCbor) {
    return constr(2, List.of(datumCbor));
  }

  // ---- ScriptContext shells ------------------------------------------------

  /** V1/V2 {@code ScriptContext} = Constr 0 [TxInfo, ScriptPurpose]. */
  static byte[] scriptContextV1V2(byte[] txInfo, byte[] purpose) {
    return constr(0, List.of(txInfo, purpose));
  }

  /** V3 {@code ScriptContext} = Constr 0 [TxInfo, Redeemer, ScriptInfo]. */
  static byte[] scriptContextV3(byte[] txInfo, byte[] redeemer, byte[] scriptInfo) {
    return constr(0, List.of(txInfo, redeemer, scriptInfo));
  }

  static final byte[] EMPTY = new byte[0];
}
