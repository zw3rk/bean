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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The positional Conway {@code PParams} array (the snapshot and N2C encoding, 31 elements; a
 * Dijkstra array is longer and keeps positions 0 to 30) as the RATIFY-enact shadow reads it: which
 * positions two arrays differ in, and one flat column per value for the offline check against Koios
 * {@code epoch_params}.
 *
 * <p>Every container may be definite- or indefinite-length: the Haskell node writes the cost-model
 * lists indefinite ({@code 0x9f ... 0xff}), bean may write them definite. Two arrays are compared
 * by value; an encoding-only difference is reported apart.
 *
 * <p>The column names are Koios's ({@code epoch_params}, which follows db-sync's {@code
 * epoch_param} table). The offline checker reports a column Koios does not return as unchecked, so
 * a name that is wrong here can not pass as an agreement.
 */
final class RatifyShadowPParams {

  private RatifyShadowPParams() {}

  /** Conway positions 0 to 30 (cardano-ledger {@code ConwayPParams} {@code EncCBOR} order). */
  static final String[] NAMES = {
    "txFeePerByte",
    "txFeeFixed",
    "maxBlockBodySize",
    "maxTxSize",
    "maxBlockHeaderSize",
    "keyDeposit",
    "poolDeposit",
    "eMax",
    "nOpt",
    "a0",
    "rho",
    "tau",
    "protocolVersion",
    "minPoolCost",
    "coinsPerUTxOByte",
    "costModels",
    "prices",
    "maxTxExUnits",
    "maxBlockExUnits",
    "maxValSize",
    "collateralPercentage",
    "maxCollateralInputs",
    "poolVotingThresholds",
    "dRepVotingThresholds",
    "committeeMinSize",
    "committeeMaxTermLength",
    "govActionLifetime",
    "govActionDeposit",
    "dRepDeposit",
    "dRepActivity",
    "minFeeRefScriptCostPerByte"
  };

  static final int KEY_DEPOSIT = 5;
  static final int COST_MODELS = 15;
  static final int GOV_ACTION_DEPOSIT = 27;
  static final int DREP_DEPOSIT = 28;

  /**
   * Positions the chain evidence ({@link RatifyShadowEvidence}) can confirm EXACTLY in-node:
   * keyDeposit, the cost models (per language), govActionDeposit and dRepDeposit. The bounds (fee
   * coefficients, sizes, prices, execution-unit caps) are one-sided: they catch a too-strict value
   * but never confirm one. A change in any position outside this set is confirmed only by the
   * offline check.
   */
  static final Set<Integer> EXACT =
      Set.of(KEY_DEPOSIT, COST_MODELS, GOV_ACTION_DEPOSIT, DREP_DEPOSIT);

  /** The Koios column names, in CSV order, each with the position it is read from. */
  static final List<String> COLUMNS;

  private static final Map<String, int[]> COLUMN_PATH = new LinkedHashMap<>();

  static {
    String[] scalar = {
      "min_fee_a",
      "min_fee_b",
      "max_block_size",
      "max_tx_size",
      "max_bh_size",
      "key_deposit",
      "pool_deposit",
      "max_epoch",
      "optimal_pool_count",
      "influence",
      "monetary_expand_rate",
      "treasury_growth_rate"
    };
    for (int i = 0; i < scalar.length; i++) {
      COLUMN_PATH.put(scalar[i], new int[] {i});
    }
    COLUMN_PATH.put("protocol_major", new int[] {12, 0});
    COLUMN_PATH.put("protocol_minor", new int[] {12, 1});
    COLUMN_PATH.put("min_pool_cost", new int[] {13});
    COLUMN_PATH.put("coins_per_utxo_size", new int[] {14});
    COLUMN_PATH.put("cost_model_plutusv1", new int[] {15, 0});
    COLUMN_PATH.put("cost_model_plutusv2", new int[] {15, 1});
    COLUMN_PATH.put("cost_model_plutusv3", new int[] {15, 2});
    COLUMN_PATH.put("price_mem", new int[] {16, 0});
    COLUMN_PATH.put("price_step", new int[] {16, 1});
    COLUMN_PATH.put("max_tx_ex_mem", new int[] {17, 0});
    COLUMN_PATH.put("max_tx_ex_steps", new int[] {17, 1});
    COLUMN_PATH.put("max_block_ex_mem", new int[] {18, 0});
    COLUMN_PATH.put("max_block_ex_steps", new int[] {18, 1});
    COLUMN_PATH.put("max_val_size", new int[] {19});
    COLUMN_PATH.put("collateral_percent", new int[] {20});
    COLUMN_PATH.put("max_collateral_inputs", new int[] {21});
    String[] pvt = {
      "pvt_motion_no_confidence",
      "pvt_committee_normal",
      "pvt_committee_no_confidence",
      "pvt_hard_fork_initiation",
      "pvtpp_security_group"
    };
    for (int i = 0; i < pvt.length; i++) {
      COLUMN_PATH.put(pvt[i], new int[] {22, i});
    }
    String[] dvt = {
      "dvt_motion_no_confidence",
      "dvt_committee_normal",
      "dvt_committee_no_confidence",
      "dvt_update_to_constitution",
      "dvt_hard_fork_initiation",
      "dvt_p_p_network_group",
      "dvt_p_p_economic_group",
      "dvt_p_p_technical_group",
      "dvt_p_p_gov_group",
      "dvt_treasury_withdrawal"
    };
    for (int i = 0; i < dvt.length; i++) {
      COLUMN_PATH.put(dvt[i], new int[] {23, i});
    }
    COLUMN_PATH.put("committee_min_size", new int[] {24});
    COLUMN_PATH.put("committee_max_term_length", new int[] {25});
    COLUMN_PATH.put("gov_action_lifetime", new int[] {26});
    COLUMN_PATH.put("gov_action_deposit", new int[] {27});
    COLUMN_PATH.put("drep_deposit", new int[] {28});
    COLUMN_PATH.put("drep_activity", new int[] {29});
    COLUMN_PATH.put("min_fee_ref_script_cost_per_byte", new int[] {30});
    COLUMNS = List.copyOf(COLUMN_PATH.keySet());
  }

  /** The name of position {@code i}. */
  static String name(int i) {
    return i >= 0 && i < NAMES.length ? NAMES[i] : "idx" + i;
  }

  /**
   * The raw CBOR of each top-level element of {@code pp}, definite- or indefinite-length.
   *
   * @throws RuntimeException when {@code pp} is not a CBOR array
   */
  static List<byte[]> elements(byte[] pp) {
    CborReader r = new CborReader(MemorySegment.ofArray(pp));
    long n = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long start = r.position();
      r.skipValue();
      out.add(r.copyBytes(start, r.position()));
    }
    return out;
  }

  /**
   * The positions whose VALUES differ between {@code a} and {@code b} (each element re-encoded in
   * one canonical form first, so an indefinite and a definite list of the same numbers are equal);
   * a position present in only one counts. Null when either is unreadable.
   */
  static List<Integer> differingPositions(byte[] a, byte[] b) {
    return compare(a, b, true);
  }

  /**
   * The positions whose BYTES differ while their values agree: an encoding difference only. Null
   * when either is unreadable.
   */
  static List<Integer> encodingOnlyPositions(byte[] a, byte[] b) {
    return compare(a, b, false);
  }

  private static List<Integer> compare(byte[] a, byte[] b, boolean byValue) {
    if (a == null || b == null) {
      return null;
    }
    try {
      List<byte[]> x = elements(a);
      List<byte[]> y = elements(b);
      List<Integer> out = new ArrayList<>();
      for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
        if (i >= x.size() || i >= y.size()) {
          if (byValue) {
            out.add(i);
          }
          continue;
        }
        boolean sameBytes = Arrays.equals(x.get(i), y.get(i));
        boolean sameValue = sameBytes || Arrays.equals(canonical(x.get(i)), canonical(y.get(i)));
        if (byValue ? !sameValue : sameValue && !sameBytes) {
          out.add(i);
        }
      }
      return out;
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  /**
   * {@code item} re-encoded with definite lengths everywhere, integers in their shortest form and
   * indefinite strings joined. Map entries keep their wire order. Floats and the other simple
   * values keep their raw bytes.
   */
  static byte[] canonical(byte[] item) {
    CborReader r = new CborReader(MemorySegment.ofArray(item));
    CborWriter w = new CborWriter();
    canonical(r, w);
    return w.toByteArray();
  }

  private static void canonical(CborReader r, CborWriter w) {
    switch (r.peekMajorType()) {
      case 0, 1 -> w.writeInteger(r.readBigInteger());
      case 2 -> w.writeBytes(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      case 3 -> w.writeText(r.readTextString());
      case 4 -> {
        long n = r.readArrayHeader();
        List<byte[]> items = new ArrayList<>();
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          items.add(canonicalItem(r));
        }
        w.writeArrayHeader(items.size());
        items.forEach(w::writeEncoded);
      }
      case 5 -> {
        long n = r.readMapHeader();
        List<byte[]> items = new ArrayList<>();
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          items.add(canonicalItem(r));
          items.add(canonicalItem(r));
        }
        w.writeMapHeader(items.size() / 2);
        items.forEach(w::writeEncoded);
      }
      case 6 -> {
        w.writeTag(r.readTag());
        canonical(r, w);
      }
      default -> {
        long start = r.position();
        r.skipValue();
        w.writeEncoded(r.copyBytes(start, r.position()));
      }
    }
  }

  private static byte[] canonicalItem(CborReader r) {
    CborWriter inner = new CborWriter();
    canonical(r, inner);
    return inner.toByteArray();
  }

  /** {@code positions} as names joined by {@code |}, {@code none} when empty. */
  static String names(List<Integer> positions) {
    if (positions == null) {
      return "unknown";
    }
    if (positions.isEmpty()) {
      return "none";
    }
    StringBuilder s = new StringBuilder();
    for (int p : positions) {
      if (s.length() > 0) {
        s.append('|');
      }
      s.append(name(p));
    }
    return s.toString();
  }

  /**
   * The Koios columns that carry {@code positions}, joined by {@code |}. A position with no column
   * (a Dijkstra key beyond 30) is named {@code idx<n>}, which Koios never returns, so the offline
   * check can not pass it as compared. {@code none} when empty, {@code unknown} when null.
   */
  static String columnsOf(List<Integer> positions) {
    if (positions == null) {
      return "unknown";
    }
    if (positions.isEmpty()) {
      return "none";
    }
    List<String> out = new ArrayList<>();
    for (int p : positions) {
      boolean any = false;
      for (Map.Entry<String, int[]> c : COLUMN_PATH.entrySet()) {
        if (c.getValue()[0] == p) {
          out.add(c.getKey());
          any = true;
        }
      }
      if (!any) {
        out.add("idx" + p);
      }
    }
    return String.join("|", out);
  }

  /**
   * One value per {@link #COLUMNS} entry: an integer in decimal, a rational as {@code n/d}, a cost
   * model as its coefficients joined by spaces, empty when the array does not carry it. All empty
   * when {@code pp} is unreadable.
   */
  static List<String> columns(byte[] pp) {
    List<String> out = new ArrayList<>(COLUMNS.size());
    List<byte[]> el;
    try {
      el = pp == null ? List.of() : elements(pp);
    } catch (RuntimeException unreadable) {
      el = List.of();
    }
    for (String c : COLUMNS) {
      int[] path = COLUMN_PATH.get(c);
      String v = "";
      if (path[0] < el.size()) {
        try {
          v = render(el.get(path[0]), path.length > 1 ? path[1] : -1, path[0] == COST_MODELS);
        } catch (RuntimeException unreadable) {
          v = "";
        }
      }
      out.add(v);
    }
    return out;
  }

  /**
   * Render {@code element}; with {@code sub >= 0}, its {@code sub}-th array item, or for the cost
   * models ({@code map}) the model of language {@code sub}.
   */
  private static String render(byte[] element, int sub, boolean map) {
    CborReader r = new CborReader(MemorySegment.ofArray(element));
    if (sub < 0) {
      return value(r);
    }
    if (map) {
      long pairs = r.readMapHeader();
      for (long i = 0; pairs < 0 ? !r.tryReadBreak() : i < pairs; i++) {
        long lang = r.readUInt();
        if (lang == sub) {
          long n = r.readArrayHeader();
          StringBuilder s = new StringBuilder();
          for (long j = 0; n < 0 ? !r.tryReadBreak() : j < n; j++) {
            if (j > 0) {
              s.append(' ');
            }
            s.append(r.readInt());
          }
          return s.toString();
        }
        r.skipValue();
      }
      return "";
    }
    long n = r.readArrayHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (i == sub) {
        return value(r);
      }
      r.skipValue();
    }
    return "";
  }

  /** An integer in decimal, or a tag-30 rational as {@code n/d}. */
  private static String value(CborReader r) {
    int major = r.peekMajorType();
    if (major == 0 || major == 1) {
      return r.readBigInteger().toString();
    }
    if (major == 6) {
      long tag = r.readTag();
      if (tag == 30) {
        long n = r.readArrayHeader();
        String num = r.readBigInteger().toString();
        String den = r.readBigInteger().toString();
        if (n < 0 && !r.tryReadBreak()) {
          throw new IllegalArgumentException("a rational of more than two items");
        }
        return num + "/" + den;
      }
    }
    throw new IllegalArgumentException("not a scalar (major " + major + ")");
  }
}
