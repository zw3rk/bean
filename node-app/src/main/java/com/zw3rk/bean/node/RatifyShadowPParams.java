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
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The positional Conway {@code PParams} array (the snapshot and N2C encoding, 31 elements; a
 * Dijkstra array is longer) as the RATIFY-enact shadow reads it: which positions two arrays differ
 * in, and one flat column per value for the offline check against Koios {@code epoch_params}.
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

  /**
   * Positions whose value the chain evidence ({@link RatifyShadowEvidence}) can test in-node: fee
   * coefficients, sizes, deposits, cost models, prices and execution-unit caps. A change in any
   * other position is visible only to the offline check.
   */
  static final Set<Integer> OBSERVABLE = Set.of(0, 1, 3, 5, 15, 16, 17, 18, 21, 27, 28);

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
   * The raw CBOR of each top-level element of {@code pp}.
   *
   * @throws RuntimeException when {@code pp} is not a definite CBOR array
   */
  static List<byte[]> elements(byte[] pp) {
    CborReader r = new CborReader(MemorySegment.ofArray(pp));
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalArgumentException("not a definite array");
    }
    List<byte[]> out = new ArrayList<>((int) Math.min(n, 128));
    for (long i = 0; i < n; i++) {
      long start = r.position();
      r.skipValue();
      out.add(r.copyBytes(start, r.position()));
    }
    return out;
  }

  /**
   * The positions in which {@code a} and {@code b} differ, by byte comparison of each element; a
   * position present in only one counts. Null when either is unreadable.
   */
  static List<Integer> differingPositions(byte[] a, byte[] b) {
    if (a == null || b == null) {
      return null;
    }
    try {
      List<byte[]> x = elements(a);
      List<byte[]> y = elements(b);
      List<Integer> out = new ArrayList<>();
      for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
        if (i >= x.size() || i >= y.size() || !Arrays.equals(x.get(i), y.get(i))) {
          out.add(i);
        }
      }
      return out;
    } catch (RuntimeException unreadable) {
      return null;
    }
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
          v = render(el.get(path[0]), path.length > 1 ? path[1] : -1, path[0] == 15);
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
      for (long i = 0; i < pairs; i++) {
        long lang = r.readUInt();
        if (lang == sub) {
          long n = r.readArrayHeader();
          StringBuilder s = new StringBuilder();
          for (long j = 0; j < n; j++) {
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
    for (long i = 0; i < n; i++) {
      if (i == sub) {
        return value(r);
      }
      r.skipValue();
    }
    return "";
  }

  /** An unsigned or negative integer in decimal, or a tag-30 rational as {@code n/d}. */
  private static String value(CborReader r) {
    int major = r.peekMajorType();
    if (major == 0) {
      return Long.toUnsignedString(r.readUInt());
    }
    if (major == 1) {
      return Long.toString(r.readInt());
    }
    if (major == 6) {
      long tag = r.readTag();
      if (tag == 30) {
        r.readArrayHeader();
        String n = Long.toUnsignedString(r.readUInt());
        String d = Long.toUnsignedString(r.readUInt());
        return n + "/" + d;
      }
    }
    throw new IllegalArgumentException("not a scalar (major " + major + ")");
  }
}
