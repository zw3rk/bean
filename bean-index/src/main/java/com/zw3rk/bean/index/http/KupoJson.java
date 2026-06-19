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
package com.zw3rk.bean.index.http;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.ScriptEntry;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Render index values into Kupo's JSON wire shapes (ADR-0011, Kupo-compatible surface) — the {@code
 * match} object of {@code GET /matches}, plus {@code /datums}, {@code /scripts}, {@code /health}.
 */
public final class KupoJson {

  private static final HexFormat HEX = HexFormat.of();

  private KupoJson() {}

  /** A Kupo {@code match} object. */
  public static String match(Match m) {
    return Json.obj()
        .num("transaction_index", m.transactionIndex())
        .str("transaction_id", m.ref().txIdHex())
        .num("output_index", m.ref().index())
        .str("address", CardanoAddress.toBech32(m.address()))
        .raw("value", value(m.coin(), m.assets().quantities()))
        .str("datum_hash", datumHash(m))
        .str("datum_type", datumType(m))
        .str("script_hash", m.hasReferenceScript() ? HEX.formatHex(m.scriptHash()) : null)
        .raw("created_at", point(m.createdAt()))
        .raw("spent_at", spentAt(m))
        .build();
  }

  /** A JSON array of {@code match} objects. */
  public static String matches(List<Match> ms) {
    Json.Arr arr = Json.arr();
    for (Match m : ms) {
      arr.raw(match(m));
    }
    return arr.build();
  }

  /** {@code GET /datums/{hash}} body. */
  public static String datum(byte[] datumBytes) {
    return Json.obj().str("datum", HEX.formatHex(datumBytes)).build();
  }

  /** {@code GET /scripts/{hash}} body. */
  public static String script(ScriptEntry entry) {
    return Json.obj()
        .str("language", entry.language())
        .str("script", HEX.formatHex(entry.bytes()))
        .build();
  }

  /** {@code GET /health} body. */
  public static String health(IndexPoint tip, boolean connected) {
    Json.Obj o = Json.obj().bool("connected", connected);
    if (tip == null) {
      o.nul("most_recent_checkpoint");
    } else {
      o.num("most_recent_checkpoint", tip.slot());
    }
    return o.build();
  }

  private static String value(long coin, Map<AssetId, BigInteger> assets) {
    Json.Obj v = Json.obj().num("coins", coin);
    Json.Obj a = Json.obj();
    for (Map.Entry<AssetId, BigInteger> e : assets.entrySet()) {
      AssetId id = e.getKey();
      a.num(HEX.formatHex(id.policyId()) + "." + HEX.formatHex(id.assetName()), e.getValue());
    }
    return v.raw("assets", a.build()).build();
  }

  private static String point(IndexPoint p) {
    return Json.obj().num("slot_no", p.slot()).str("header_hash", p.hashHex()).build();
  }

  private static String spentAt(Match m) {
    if (m.isUnspent()) {
      return "null";
    }
    Match.Spend s = m.spent().orElseThrow();
    return Json.obj()
        .num("slot_no", s.point().slot())
        .str("header_hash", s.point().hashHex())
        .str("transaction_id", HEX.formatHex(s.spendingTxId()))
        .num("input_index", s.inputIndex())
        .str("redeemer", s.hasRedeemer() ? HEX.formatHex(s.redeemer()) : null)
        .build();
  }

  private static String datumHash(Match m) {
    return m.datum().kind() == Match.DatumRef.Kind.NONE ? null : HEX.formatHex(m.datum().hash());
  }

  private static String datumType(Match m) {
    return switch (m.datum().kind()) {
      case NONE -> null;
      case HASH -> "hash";
      case INLINE -> "inline";
    };
  }
}
