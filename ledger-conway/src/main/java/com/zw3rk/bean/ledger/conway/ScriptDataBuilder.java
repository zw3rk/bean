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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.plutus.uplc.Builtins;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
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

  /**
   * The CBOR head size of a definite major-type {@code major} argument {@code len} (canonical
   * minimal-length encoding).
   */
  private static int cborHeaderSize(int len) {
    return len < 24 ? 1 : len < 256 ? 2 : len < 65536 ? 3 : 5;
  }

  /** Write a definite major-type {@code major} head with argument {@code len} at {@code pos}. */
  private static void writeCborHeader(byte[] buf, int pos, int major, int len) {
    int mt = major << 5;
    if (len < 24) {
      buf[pos] = (byte) (mt | len);
    } else if (len < 256) {
      buf[pos] = (byte) (mt | 24);
      buf[pos + 1] = (byte) len;
    } else if (len < 65536) {
      buf[pos] = (byte) (mt | 25);
      buf[pos + 1] = (byte) (len >> 8);
      buf[pos + 2] = (byte) len;
    } else {
      buf[pos] = (byte) (mt | 26);
      buf[pos + 1] = (byte) (len >> 24);
      buf[pos + 2] = (byte) (len >> 16);
      buf[pos + 3] = (byte) (len >> 8);
      buf[pos + 4] = (byte) len;
    }
  }

  /**
   * {@code Constr tag fields}. Assembles the already-encoded field items directly into one
   * exact-sized array — the same bytes {@code Builtins.encodeCborConstr} emits (compact tag {@code
   * 121+t} for {@code 0 <= t < 7}, two-byte tag {@code 1280+(t-7)} for {@code 7 <= t < 128},
   * general {@code tag 102} form otherwise), without re-scanning the children.
   */
  public static byte[] constr(long tag, List<byte[]> fields) {
    int argsLen = 0;
    for (byte[] f : fields) {
      argsLen += f.length;
    }
    int n = fields.size();
    int arrayHeader = cborHeaderSize(n);
    byte[] cbor;
    int pos;
    if (tag >= 0 && tag < 7) {
      cbor = new byte[2 + arrayHeader + argsLen];
      cbor[0] = (byte) 0xD8; // CBOR tag (1-byte argument)
      cbor[1] = (byte) (121 + tag); // tag 121+t
      writeCborHeader(cbor, 2, 4, n); // array of fields
      pos = 2 + arrayHeader;
    } else if (tag >= 0 && tag < 128) {
      int cborTag = 1280 + ((int) tag - 7);
      cbor = new byte[3 + arrayHeader + argsLen];
      cbor[0] = (byte) 0xD9; // CBOR tag (2-byte argument)
      cbor[1] = (byte) (cborTag >> 8);
      cbor[2] = (byte) cborTag;
      writeCborHeader(cbor, 3, 4, n); // array of fields
      pos = 3 + arrayHeader;
    } else {
      byte[] tagCbor = i(tag);
      cbor = new byte[3 + tagCbor.length + arrayHeader + argsLen];
      cbor[0] = (byte) 0xD8; // CBOR tag
      cbor[1] = (byte) 102; // tag 102
      cbor[2] = (byte) 0x82; // array of 2
      System.arraycopy(tagCbor, 0, cbor, 3, tagCbor.length);
      writeCborHeader(cbor, 3 + tagCbor.length, 4, n); // array of fields
      pos = 3 + tagCbor.length + arrayHeader;
    }
    for (byte[] f : fields) {
      System.arraycopy(f, 0, cbor, pos, f.length);
      pos += f.length;
    }
    return cbor;
  }

  /** Integer ({@code I}). */
  public static byte[] i(long n) {
    return Builtins.encodeCborInteger(BigInteger.valueOf(n));
  }

  /** Integer ({@code I}) from a {@link BigInteger} (asset quantities, large coins). */
  public static byte[] iBig(BigInteger n) {
    return Builtins.encodeCborInteger(n);
  }

  /** Byte string ({@code B}). */
  public static byte[] b(byte[] bytes) {
    return Builtins.encodeCborByteString(bytes);
  }

  /**
   * {@code Data} list node from already-encoded element {@code Data}: the indefinite-length array
   * ({@code 0x9f … 0xff}) the list builtin emits, assembled directly.
   */
  public static byte[] list(List<byte[]> items) {
    int totalLen = 2;
    for (byte[] item : items) {
      totalLen += item.length;
    }
    byte[] cbor = new byte[totalLen];
    int pos = 0;
    cbor[pos++] = (byte) 0x9f; // indefinite array
    for (byte[] item : items) {
      System.arraycopy(item, 0, cbor, pos, item.length);
      pos += item.length;
    }
    cbor[pos] = (byte) 0xff; // break
    return cbor;
  }

  /**
   * {@code Data} map node from already-encoded (key, value) {@code Data} pairs, in caller order:
   * the definite major-type-5 map the map builtin emits, assembled directly.
   */
  public static byte[] map(List<byte[][]> pairs) {
    int n = pairs.size();
    int header = cborHeaderSize(n);
    int totalLen = header;
    for (byte[][] kv : pairs) {
      totalLen += kv[0].length + kv[1].length;
    }
    byte[] cbor = new byte[totalLen];
    writeCborHeader(cbor, 0, 5, n);
    int pos = header;
    for (byte[][] kv : pairs) {
      System.arraycopy(kv[0], 0, cbor, pos, kv[0].length);
      pos += kv[0].length;
      System.arraycopy(kv[1], 0, cbor, pos, kv[1].length);
      pos += kv[1].length;
    }
    return cbor;
  }

  /** {@code Bool}: False=Constr 0, True=Constr 1. */
  public static byte[] bool(boolean v) {
    return constr(v ? 1 : 0, List.of());
  }

  /** {@code Just x} = Constr 0 [x]. */
  public static byte[] just(byte[] x) {
    return constr(0, List.of(x));
  }

  /** {@code Nothing} = Constr 1 []. */
  public static byte[] nothing() {
    return constr(1, List.of());
  }

  // ---- Credential / Address ------------------------------------------------

  /** {@code Credential}: PubKeyCredential=Constr 0, ScriptCredential=Constr 1. */
  public static byte[] credential(Credential c) {
    return c.isScript()
        ? constr(1, List.of(b(c.hashReadOnly())))
        : constr(0, List.of(b(c.hashReadOnly())));
  }

  /** {@code StakingCredential}: StakingHash=Constr 0 [Credential]. */
  static byte[] stakingHash(Credential c) {
    return constr(0, List.of(credential(c)));
  }

  /** {@code StakingCredential}: StakingPtr=Constr 1 [slot, txIx, certIx], three integers. */
  static byte[] stakingPtr(Addresses.StakePointer pointer) {
    return constr(1, List.of(i(pointer.slot()), i(pointer.txIx()), i(pointer.certIx())));
  }

  /**
   * {@code Maybe StakingCredential} for an address's stake reference, as cardano-ledger's {@code
   * transStakeReference} translates it ({@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:133-137}): a base address's {@code
   * stake} credential is {@code Just (StakingHash ..)}, a pointer address's {@code pointer} is
   * {@code Just (StakingPtr ..)}, and an enterprise address (both {@code null}) is {@code Nothing}.
   * An address has at most one of the two.
   */
  static byte[] maybeStaking(Credential stake, Addresses.StakePointer pointer) {
    if (stake != null) {
      return just(stakingHash(stake));
    }
    return pointer == null ? nothing() : just(stakingPtr(pointer));
  }

  /** {@code Address} = Constr 0 [Credential, Maybe StakingCredential]. */
  static byte[] address(Credential payment, Credential stake, Addresses.StakePointer pointer) {
    return constr(0, List.of(credential(payment), maybeStaking(stake, pointer)));
  }

  // ---- DRep / Delegatee / Voter / Vote -------------------------------------

  // The four V3 sums of plutus 1.71 (261766ad) PlutusLedgerApi/V3/Contexts.hs:633-681
  // (makeIsDataSchemaIndexed, the indices below). PlutusV4 reuses them unchanged, so the V3 context
  // (ScriptContextBuilder) and the V4 one share these encoders. Each takes its fields as Data.

  /** {@code DRep} = {@code Constr 0 [DRepCredential]}; the credential is its {@code Data}. */
  public static byte[] drep(byte[] drepCredential) {
    return constr(0, List.of(drepCredential));
  }

  /** {@code DRepAlwaysAbstain} = {@code Constr 1 []}. */
  public static byte[] drepAlwaysAbstain() {
    return constr(1, List.of());
  }

  /** {@code DRepAlwaysNoConfidence} = {@code Constr 2 []}. */
  public static byte[] drepAlwaysNoConfidence() {
    return constr(2, List.of());
  }

  /** {@code DelegStake} = {@code Constr 0 [B poolId]}. */
  public static byte[] delegStake(byte[] poolId) {
    return constr(0, List.of(b(poolId)));
  }

  /** {@code DelegVote} = {@code Constr 1 [DRep]}; the {@code DRep} is its {@code Data}. */
  public static byte[] delegVote(byte[] drep) {
    return constr(1, List.of(drep));
  }

  /** {@code DelegStakeVote} = {@code Constr 2 [B poolId, DRep]}. */
  public static byte[] delegStakeVote(byte[] poolId, byte[] drep) {
    return constr(2, List.of(b(poolId), drep));
  }

  /** {@code CommitteeVoter} = {@code Constr 0 [HotCommitteeCredential]}. */
  public static byte[] committeeVoter(byte[] hotCredential) {
    return constr(0, List.of(hotCredential));
  }

  /** {@code DRepVoter} = {@code Constr 1 [DRepCredential]}. */
  public static byte[] drepVoter(byte[] drepCredential) {
    return constr(1, List.of(drepCredential));
  }

  /** {@code StakePoolVoter} = {@code Constr 2 [B poolId]}. */
  public static byte[] stakePoolVoter(byte[] poolId) {
    return constr(2, List.of(b(poolId)));
  }

  /** {@code Vote}: {@code VoteNo} = {@code Constr 0}, {@code VoteYes} = 1, {@code Abstain} = 2. */
  public static byte[] vote(Governance.Vote vote) {
    return switch (vote) {
      case NO -> constr(0, List.of());
      case YES -> constr(1, List.of());
      case ABSTAIN -> constr(2, List.of());
    };
  }

  // ---- Value ---------------------------------------------------------------

  /**
   * Encode a {@code Value} (nested {@code Map CurrencySymbol (Map TokenName Integer)}) with the
   * consensus ordering: the ada entry ({@code "" -> {"" -> coin}}) first (when {@code includeAda}),
   * then policies ascending by policy-id bytes, asset names ascending by name bytes. {@code
   * includeAda=false} omits the ada entry entirely (the V3 {@code MintValue} shape).
   *
   * <p>Encode a {@code Value} with the ada quantity as an unsigned 64-bit magnitude: a {@code coin}
   * is a uint64 held in a signed {@code long}, so one ≥ 2^63 reads negative and {@code
   * BigInteger.valueOf} would put a negative {@code I} where upstream's unbounded {@code Coin} puts
   * a positive one. Byte-identical for every {@code coin} in {@code [0, 2^63)}.
   */
  public static byte[] value(long coin, MultiAsset assets, boolean includeAda) {
    return value(ValueConservation.u64(coin), assets, includeAda);
  }

  /**
   * {@link #value(long, MultiAsset, boolean)} with the ada quantity as an unbounded integer, for a
   * caller that holds a {@code coin} as its unsigned 64-bit magnitude ({@code
   * ValueConservation.u64}): a coin of 2^63 or more is a positive {@code I}, as upstream's {@code
   * Coin} (an {@code Integer}) gives it.
   */
  public static byte[] value(BigInteger coin, MultiAsset assets, boolean includeAda) {
    List<byte[][]> outer = new ArrayList<>();
    if (includeAda) {
      outer.add(
          new byte[][] {b(EMPTY), map(List.<byte[][]>of(new byte[][] {b(EMPTY), iBig(coin)}))});
    }
    // Group asset quantities by policy id, both levels ascending by unsigned bytes (Plutus
    // consensus order) — via the shared MultiAsset.grouped combinator (one O(n log n) pass, where
    // this previously re-derived the groups with quadratic stream/keySet scans).
    assets
        .groupedReadOnly(java.util.Arrays::compareUnsigned)
        .forEach(
            (policy, names) -> {
              List<byte[][]> inner = new ArrayList<>(names.size());
              names.forEach((name, qty) -> inner.add(new byte[][] {b(name), iBig(qty)}));
              outer.add(new byte[][] {b(policy), map(inner)});
            });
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
  public static byte[] mintValueV3(MultiAsset mint) {
    return value(0, mint, false);
  }

  // ---- Validity interval ---------------------------------------------------

  /**
   * Encode a {@code POSIXTimeRange} from a {@link Transaction.ValidityInterval}, exactly mirroring
   * cardano-ledger's {@code transVITime} (Cardano.Ledger.Alonzo.TxInfo — reused verbatim by
   * Conway). The ledger builds, by interval shape:
   *
   * <ul>
   *   <li>empty ({@code SNothing SNothing}) ⇒ {@code always} = {@code (NegInf, incl)..(PosInf,
   *       incl)};
   *   <li>lower-only ({@code SJust i, SNothing}) ⇒ {@code from t} = {@code (Finite t,
   *       incl)..(PosInf, incl)};
   *   <li>upper-only ({@code SNothing, SJust i}) ⇒ closure of the upper bound is
   *       <b>protocol-version dependent</b>: {@code Finite t} <b>exclusive</b> when {@code
   *       translateUpperBoundFor PlutusScripts pv} (i.e. {@code pvMajor > 8} — Conway/PV9+), else
   *       {@code Finite t} <b>inclusive</b> ({@code PV1.to t}) for Alonzo/Babbage (PV≤8). bean
   *       previously emitted the exclusive Conway form unconditionally, so a pre-Conway {@code
   *       ttl}-checking validator whose deadline equals the upper endpoint took the failure branch
   *       — a single safe-direction divergence in the all-era soak
   *       (Regression_phase2_validrange_upperbound_preconway_inclusive);
   *   <li>both bounds ({@code SJust i, SJust j}) ⇒ lower inclusive, upper <b>always exclusive</b>
   *       in <em>every</em> era (the ledger's intentionally-preserved {@code strictUpperBound}
   *       quirk — its test {@code transVITimeUpperBoundIsClosed} pins that this both-bounds path is
   *       *not* version-gated).
   * </ul>
   *
   * Interval = Constr 0 [lower, upper]; each bound = Constr 0 [Extended, Closure(Bool)]; Extended:
   * NegInf=0, Finite=1[a], PosInf=2; Closure Bool: False=Constr 0 (open), True=Constr 1 (closed).
   *
   * <p>phase-2 sees POSIX <em>time</em>; the ledger converts the slot bounds via the era slot
   * schedule ({@code transValidityInterval} → {@code epochInfoSlotToUTCTime}). When a {@link
   * SlotTime} is supplied the Finite bounds are converted to POSIX milliseconds (begin-of-slot);
   * with {@code null} the raw slot is emitted (legacy — structurally exact, numerically a slot).
   */
  static byte[] validityInterval(Transaction.ValidityInterval vi) {
    return validityInterval(vi, null, ScriptContextBuilder.DEFAULT_PROTOCOL_MAJOR);
  }

  static byte[] validityInterval(Transaction.ValidityInterval vi, SlotTime slotTime) {
    return validityInterval(vi, slotTime, ScriptContextBuilder.DEFAULT_PROTOCOL_MAJOR);
  }

  static byte[] validityInterval(
      Transaction.ValidityInterval vi, SlotTime slotTime, int protocolMajor) {
    boolean hasLower = vi.start().isPresent();
    boolean hasUpper = vi.end().isPresent();
    byte[] lower =
        hasLower
            ? constr(
                0,
                List.of(constr(1, List.of(i(posix(vi.start().getAsLong(), slotTime)))), bool(true)))
            : constr(0, List.of(constr(0, List.of()), bool(true)));
    // Upper-bound closure is era-indexed (the callers pass the judging era's major, the floor
    // above the enacted major on a born-ahead chain), not version-gated: a pre-Conway judging
    // era keeps the inclusive upper-bound-only form (Alonzo PV1.to), while Conway uses
    // strictUpperBound on every interval (unconditional: Conway/TxInfo.hs at a8202cd7f3).
    // Both-bounds intervals are strict in every era. So the upper bound is exclusive whenever
    // a lower bound is also present, or the judging era is Conway or later.
    boolean upperExclusive = hasLower || protocolMajor > 8;
    byte[] upper =
        hasUpper
            ? constr(
                0,
                List.of(
                    constr(1, List.of(i(posix(vi.end().getAsLong(), slotTime)))),
                    bool(!upperExclusive)))
            : constr(0, List.of(constr(2, List.of()), bool(true)));
    return constr(0, List.of(lower, upper));
  }

  static byte[] validityInterval(
      Transaction.ValidityInterval vi,
      SlotTime slotTime,
      ForecastHorizon horizon,
      int protocolMajor) {
    SlotTime effective =
        slotTime != null && horizon != null ? slotTime.withHorizon(horizon) : slotTime;
    if (effective == null && horizon != null) {
      ScriptContextBuilder.guardValidityIntervalHorizon(vi, horizon);
    }
    return validityInterval(vi, effective, protocolMajor);
  }

  /**
   * Slot → POSIX milliseconds via {@code slotTime}, or the raw slot when {@code slotTime} is null.
   * When {@code slotTime} carries a {@link ForecastHorizon}, a slot outside {@code [0,
   * horizon.endSlot())} fails with {@code TimeTranslationPastHorizon} (X67).
   */
  private static long posix(long slot, SlotTime slotTime) {
    if (slotTime == null) {
      return slot;
    }
    ForecastHorizon horizon = slotTime.horizon();
    if (horizon != null && !horizon.isWithinHorizon(slot)) {
      throw ScriptContextBuilder.timeTranslationPastHorizon(horizon.pastHorizonDetail(slot));
    }
    return slotTime.posixMillis(slot);
  }

  // ---- TxOutRef / TxInInfo / TxOut -----------------------------------------

  /**
   * {@code TxOutRef} = Constr 0 [TxId, idx(I)]. The TxId encoding differs by Plutus version: the V3
   * {@code TxId} newtype derives {@code ToData} from its underlying bytestring, so it is a BARE
   * {@code B hash}; V1/V2 use {@code makeIsDataIndexed ''TxId [('TxId,0)]}, so it is wrapped as
   * {@code Constr 0 [B hash]}. Pass {@code wrapTxId=true} for V1/V2 — otherwise a script that
   * {@code unConstrData}s an own-input / purpose TxOutRef's id sees a bytestring (major type 2)
   * where the node has a Constr, and bean's phase-2 falsely fails (self-inflicted divergence).
   *
   * <p>The V3 unwrapping is part of the V3 ScriptContext redesign (CIP-0069, Script Signature
   * Unification) and is recorded in the plutus-ledger-api CHANGELOG ("TxId no longer wraps its
   * bytestring in a Constr in V3"). See PlutusLedgerApi.V1/V3.Tx and
   * lode/research/plutus/phase2-live-differential.md.
   */
  static byte[] txOutRef(Transaction.Input input) {
    return txOutRef(input, false);
  }

  static byte[] txOutRef(Transaction.Input input, boolean wrapTxId) {
    // Read once without the defensive copy: b() only encodes the bytes.
    byte[] rawTxId = input.txIdReadOnly();
    byte[] txId = wrapTxId ? constr(0, List.of(b(rawTxId))) : b(rawTxId);
    return constr(0, List.of(txId, i(input.index())));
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
  public static byte[] noOutputDatum() {
    return constr(0, List.of());
  }

  /** {@code OutputDatum}: OutputDatumHash=Constr 1 [DatumHash]. */
  public static byte[] outputDatumHash(byte[] hash) {
    return constr(1, List.of(b(hash)));
  }

  /** {@code OutputDatum}: OutputDatum (inline)=Constr 2 [Datum]. */
  public static byte[] outputDatumInline(byte[] datumCbor) {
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

  // ---- ChangedParameters (B5b — the ParameterChange gov-action arm) ---------

  /**
   * Translate a Conway {@code protocol_param_update} (the on-chain {@code {uint => value}} map)
   * into the Plutus V3 {@code ChangedParameters} {@code Data}: a {@code Map [(I tag,
   * value-as-Data)]} with one entry per changed parameter, in the wire's ascending-tag order (the
   * ledger {@code eraPParams} order the translation preserves). Each value is re-encoded per the
   * parameter's type, grounded in cardano-ledger {@code ToPlutusData} (the {@code
   * ChangedParameters} newtype wraps this {@code BuiltinData} directly, no constructor):
   *
   * <ul>
   *   <li>scalars (coin / uint / epoch_interval) → {@code I};
   *   <li>{@code unit_interval}/{@code nonnegative_interval} (wire tag 30) → the <b>ledger ratio
   *       form</b> {@code List [I num, I den]} of the reduced value (NOT the tuple {@code Constr 0
   *       [..]} the committee quorum uses);
   *   <li>{@code cost_models} → {@code Map [(I lang, List [I param…])]};
   *   <li>{@code ex_unit_prices} → {@code List [ratio, ratio]};
   *   <li>{@code ex_units} → {@code List [I mem, I steps]};
   *   <li>{@code pool_voting_thresholds} / {@code drep_voting_thresholds} → {@code List [ratio…]}.
   * </ul>
   */
  public static byte[] changedParameters(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    List<Integer> tags = new ArrayList<>();
    List<byte[][]> entries = new ArrayList<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          // The parameter id (key), then dispatch its value's type. Checked before narrowing
          // (D-REFTYPE): 0x1_0000_0000 used to re-encode as parameter 0.
          int tag = new StrictCborReader(r).readSmallTag(Integer.MAX_VALUE);
          tags.add(tag);
          entries.add(new byte[][] {i(tag), paramValue(tag, r)});
        });
    // PLT3-4: upstream cardano-ledger emits ChangedParameters in ascending eraPParams
    // parameter-tag order (Cardano/Ledger/Conway/PParams.hs:193-199,806-840), not wire order.
    List<Integer> order = new ArrayList<>();
    for (int k = 0; k < tags.size(); k++) {
      order.add(k);
    }
    order.sort(Comparator.comparingInt(tags::get));
    List<byte[][]> sorted = new ArrayList<>(entries.size());
    for (int k : order) {
      sorted.add(entries.get(k));
    }
    return map(sorted);
  }

  /**
   * Re-encode one {@code protocol_param_update} value by its parameter tag's type.
   *
   * <p>The {@code default} arm reads a scalar, so every tag whose value is <em>not</em> a plain
   * integer must be listed: an unlisted interval or array makes {@code readBigInteger} throw, and a
   * Plutus script inspecting that proposal then fails phase-2 — bean rejecting a transaction the
   * network accepts. That is why the Dijkstra and Leios types below are here even though bean does
   * not otherwise model those parameters yet.
   *
   * <p>Types are read from the Dijkstra CDDL at cardano-ledger {@code 9bac33a1…}: 34/35/40/41/42/
   * 43/45/46/48 are {@code uint}, 36 is {@code positive_word32} (still a scalar), 37 is {@code
   * positive_interval}, 38 is {@code max_pledge_leverage = nonnegative_interval / nil}, 39 and 44
   * are {@code unit_interval}, and 47 is {@code ex_units}.
   */
  private static byte[] paramValue(int tag, CborReader r) {
    return switch (tag) {
      case 9, 10, 11, 33 -> ratioListData(r); // a0 / rho / tau / minFeeRefScriptCostPerByte
      case 18 -> costModelsData(r); // cost_models
      case 19 -> pricesData(r); // ex_unit_prices = [mem_price, step_price]
      case 20, 21 -> exUnitsData(r); // max tx / max block ex_units
      case 25 -> thresholdsData(r, 5); // pool_voting_thresholds
      case 26 -> thresholdsData(r, 10); // drep_voting_thresholds
      // Dijkstra: refScript cost multiplier (positive_interval), min pool margin (unit_interval).
      case 37, 39 -> ratioListData(r);
      // Leios (cardano-ledger#6002): quorum stake threshold τ (unit_interval), max endorser block
      // ex units (ex_units).
      case 44 -> ratioListData(r);
      case 47 -> exUnitsData(r);
      // Dijkstra max_pledge_leverage = nonnegative_interval / nil. The interval half is the same
      // ledger ratio form as every other interval; the `nil` half has NO settled Plutus form —
      // cardano-ledger#6002's PParams.hs carries no ToPlutusData for it and the type lives
      // elsewhere. Refuse loudly rather than invent an encoding: a guessed one would hand a
      // guardrails script a value that is quietly wrong, which is worse than a visible failure on
      // a proposal nobody has yet made. Settle at the release pin.
      // Peras (cardano-ledger#6002): 50 peras_healing_factor (positive_interval) and 54
      // peras_quorum_threshold_safety_margin (unit_interval) encode as the ledger ratio form;
      // 53 peras_bootstrap_round (StrictMaybe Word32) encodes as Just I / Nothing.
      case 50, 54 -> ratioListData(r);
      case 53 -> {
        if (r.peekMajorType() == 7) {
          r.readNull();
          yield nothing();
        }
        yield just(iBig(r.readBigInteger()));
      }
      case 38 -> {
        if (r.peekMajorType() == 7) {
          throw new IllegalStateException(
              "protocol_param_update key 38 (max_pledge_leverage) is `nil`, whose Plutus"
                  + " ChangedParameters encoding is not pinned at cardano-ledger 9bac33a1 —"
                  + " re-verify at the release pin before enabling this arm");
        }
        yield ratioListData(r);
      }
      default -> iBig(r.readBigInteger()); // scalar coin / uint / epoch_interval
    };
  }

  /**
   * The ledger ratio form of a bounded ratio: wire {@code #6.30([num, den])} → {@code List [I n, I
   * d]} of the <b>reduced</b> value, not of the written terms.
   *
   * <p>A script is handed {@code toPlutusData . unboundRational} of the ratio the ledger decoded
   * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ToPlutusData.hs:86-101} at {@code
   * a8202cd7f3}), and {@code unboundRational} is {@code numerator % denominator} of the stored
   * {@code Ratio Word64} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:303-304,
   * :346-347}), itself {@code n % d} of the two written terms ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}; {@code
   * BaseTypes.hs:349-361, :396-403}). {@code %} divides by the greatest common divisor and puts the
   * sign on the numerator, so {@code 30([2, 4])}, {@code 30([-1, -2])} and a bignum pair of the
   * same value all reach a script as {@code List [I 1, I 2]}. The same text at {@code
   * cardano-ledger-conway-1.22.1.0} ({@code ToPlutusData.hs:73-88}; {@code BaseTypes.hs:287-288,
   * :330-331, :333-345, :380-387}).
   *
   * <p>The pair is read by {@link ConwayCbor#readRationalOfSignedTerms}, the terms of a decoder
   * version below 12: either list form (the indefinite one closed by its break), exactly two
   * integer terms, a bignum included, and the reduced value judged. From version 12 the pin reads
   * {@code Word64} terms ({@code BaseTypes.hs:419-428}), a subset, and translates what it read the
   * same way. Passing the written terms on showed a script a pair the ledger never holds, failed on
   * a bignum, and left the break of an indefinite list to be read as the next key of the update. A
   * pair without the tag is still read, as it was; the transaction gate refuses it first ({@code
   * assertTag 30}, {@code Plain.hs:161}).
   */
  private static byte[] ratioListData(CborReader r) {
    Ratio ratio = ConwayCbor.readRationalOfSignedTerms(r);
    return list(List.of(iBig(ratio.numerator()), iBig(ratio.denominator())));
  }

  /**
   * {@code ex_unit_prices = [mem_price, step_price]} (two ratios) → {@code List [ratio, ratio]}.
   */
  private static byte[] pricesData(CborReader r) {
    long n = r.readArrayHeader(); // [mem_price, step_price]
    byte[] result = list(List.of(ratioListData(r), ratioListData(r)));
    if (n < 0 && !r.tryReadBreak()) {
      throw new CborException("Expected break at end of indefinite array");
    }
    return result;
  }

  /** {@code ex_units = [mem, steps]} → {@code List [I mem, I steps]}. */
  private static byte[] exUnitsData(CborReader r) {
    long n = r.readArrayHeader();
    byte[] result = list(List.of(iBig(r.readBigInteger()), iBig(r.readBigInteger())));
    if (n < 0 && !r.tryReadBreak()) {
      throw new CborException("Expected break at end of indefinite array");
    }
    return result;
  }

  /** A fixed-length array of {@code unit_interval} → {@code List [ratio…]}. */
  private static byte[] thresholdsData(CborReader r, int count) {
    long n = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>(count);
    for (int k = 0; k < count; k++) {
      out.add(ratioListData(r));
    }
    if (n < 0 && !r.tryReadBreak()) {
      throw new CborException("Expected break at end of indefinite array");
    }
    return list(out);
  }

  /** {@code cost_models = {lang => [int64…]}} → {@code Map [(I lang, List [I param…])]}. */
  private static byte[] costModelsData(CborReader r) {
    List<long[]> keys = new ArrayList<>();
    List<byte[][]> langs = new ArrayList<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          long lang = r.readUInt();
          List<byte[]> ps = new ArrayList<>();
          StrictCborReader.forEachItem(
              r, () -> ps.add(iBig(r.readBigInteger()))); // int64 (may be negative)
          keys.add(new long[] {lang});
          langs.add(new byte[][] {i(lang), list(ps)});
        });
    // PLT3-4: upstream CostModels is a Map keyed by ascending Language; the cost vector of one
    // language is positional and stays untouched — only languages are reordered.
    List<Integer> order = new ArrayList<>();
    for (int k = 0; k < keys.size(); k++) {
      order.add(k);
    }
    order.sort(Comparator.comparingLong(k -> keys.get(k)[0]));
    List<byte[][]> sorted = new ArrayList<>(langs.size());
    for (int k : order) {
      sorted.add(langs.get(k));
    }
    return map(sorted);
  }

  static final byte[] EMPTY = new byte[0];
}
