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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.ledger.conway.Cert;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Projects {@link LedgerProjection}'s registered-pool state into {@code sentry.pool_dim} rows
 * (Workstream A; lode/plan/bean-sentry-enrichment-design.md §A). This is the issuer→pool
 * attribution dimension: a forged block's {@code issuer_vkey_hash} <em>is</em> the pool's operator
 * key-hash (28-byte {@code pool_id}), so a join against this table turns a raw issuer hash into a
 * {@code pool1…} bech32 id, its economic params (pledge / fixed cost / margin), reward account,
 * declared relays, and — once the metadata archive (Workstream E) has fetched + verified the
 * off-chain document — a ticker / name / homepage (filled by the {@code block_header_attributed}
 * view-join, not here). Each row is stamped with the {@code valid_from_epoch} it was dumped at, so
 * the table is a point-in-time history of pool parameters under {@code
 * ReplacingMergeTree(updated_at)}.
 */
public final class PoolDimFeed {

  private static final HexFormat HEX = HexFormat.of();

  private PoolDimFeed() {}

  /**
   * One {@code sentry.pool_dim} row. {@link #toJson()} renders it as a JSONEachRow object whose
   * keys match the schema columns; {@code ticker} / {@code poolName} / {@code homepage} / {@code
   * metadataSource} are left empty here (the metadata-anchor view-join fills them), and {@code
   * retiredEpoch} is {@code null} until a {@code pool_retirement} certificate schedules retirement.
   */
  public record PoolDimRecord(
      String network,
      String poolId,
      String poolIdBech32,
      long validFromEpoch,
      String vrfKeyHash,
      long pledge,
      long fixedCost,
      double margin,
      String rewardAccount,
      List<String> relays,
      String metadataUrl,
      String metadataHash,
      String ticker,
      String poolName,
      String homepage,
      String metadataSource,
      Optional<Long> retiredEpoch,
      long updatedAt) {

    public String toJson() {
      StringBuilder b = new StringBuilder(384).append('{');
      field(b, "network", network).append(',');
      field(b, "pool_id", poolId).append(',');
      field(b, "pool_id_bech32", poolIdBech32).append(',');
      b.append("\"valid_from_epoch\":").append(validFromEpoch).append(',');
      field(b, "vrf_key_hash", vrfKeyHash).append(',');
      b.append("\"pledge\":").append(pledge).append(',');
      b.append("\"fixed_cost\":").append(fixedCost).append(',');
      b.append("\"margin\":").append(margin).append(',');
      field(b, "reward_account", rewardAccount).append(',');
      array(b, "relays", relays).append(',');
      field(b, "metadata_url", metadataUrl).append(',');
      field(b, "metadata_hash", metadataHash).append(',');
      field(b, "ticker", ticker).append(',');
      field(b, "pool_name", poolName).append(',');
      field(b, "homepage", homepage).append(',');
      field(b, "metadata_source", metadataSource).append(',');
      b.append("\"retired_epoch\":")
          .append(retiredEpoch.map(Object::toString).orElse("null"))
          .append(',');
      b.append("\"updated_at\":").append(updatedAt);
      return b.append('}').toString();
    }

    private static StringBuilder field(StringBuilder b, String key, String value) {
      return b.append('"').append(key).append("\":").append(quote(value));
    }

    private static StringBuilder array(StringBuilder b, String key, List<String> values) {
      b.append('"').append(key).append("\":[");
      for (int i = 0; i < values.size(); i++) {
        if (i > 0) {
          b.append(',');
        }
        b.append(quote(values.get(i)));
      }
      return b.append(']');
    }

    private static String quote(String s) {
      StringBuilder b = new StringBuilder(s.length() + 2).append('"');
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"' -> b.append("\\\"");
          case '\\' -> b.append("\\\\");
          case '\n' -> b.append("\\n");
          case '\r' -> b.append("\\r");
          case '\t' -> b.append("\\t");
          default -> {
            if (c < 0x20) {
              b.append(String.format("\\u%04x", (int) c));
            } else {
              b.append(c);
            }
          }
        }
      }
      return b.append('"').toString();
    }
  }

  /**
   * Project every currently-registered (or retirement-scheduled) pool in {@code projection} into a
   * {@code pool_dim} row stamped with {@code epoch} as its {@code valid_from_epoch} and {@code
   * nowEpochSec} as its {@code updated_at} (the {@code ReplacingMergeTree} version). The pool's
   * 28-byte operator key-hash is bech32-encoded to a {@code pool1…} id; its VRF key-hash and
   * on-chain metadata pointer are looked up from the same projection.
   */
  public static List<PoolDimRecord> fromProjection(
      LedgerProjection projection, String network, long epoch, long nowEpochSec) {
    List<PoolDimRecord> out = new ArrayList<>();
    for (Map.Entry<String, LedgerProjection.PoolParams> e : projection.poolParams().entrySet()) {
      String idHex = e.getKey();
      byte[] idBytes = HEX.parseHex(idHex);
      LedgerProjection.PoolParams p = e.getValue();
      String vrfHex = projection.poolVrf(idBytes).map(HEX::formatHex).orElse("");
      Optional<Cert.PoolRegister.MetadataRef> meta = projection.poolMetadata(idBytes);
      String metaUrl = meta.map(Cert.PoolRegister.MetadataRef::url).orElse("");
      String metaHash = meta.map(m -> HEX.formatHex(m.hash())).orElse("");
      out.add(
          new PoolDimRecord(
              network,
              idHex,
              Bech32.encode("pool", idBytes),
              epoch,
              vrfHex,
              p.pledge(),
              p.cost(),
              p.margin(),
              HEX.formatHex(p.rewardAccount()),
              p.relays(),
              metaUrl,
              metaHash,
              "", // ticker — filled by the metadata_anchor view-join
              "", // pool_name — filled by the metadata_anchor view-join
              "", // homepage — filled by the metadata_anchor view-join
              "", // metadata_source — filled by the metadata_anchor view-join
              p.retiredEpoch(),
              nowEpochSec));
    }
    return out;
  }
}
