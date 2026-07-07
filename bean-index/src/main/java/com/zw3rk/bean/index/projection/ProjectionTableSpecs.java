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
package com.zw3rk.bean.index.projection;

import java.util.List;

/** Public Kalxas analytics table contracts currently emitted by bean-index. */
public final class ProjectionTableSpecs {

  private ProjectionTableSpecs() {}

  public static final TableSpec DEX_POOL_STATE =
      new TableSpec(
          "dex_pool_state",
          ReplayMode.REPLACING,
          List.of("network", "dex", "pool_id"),
          List.of(
              "network",
              "dex",
              "pool_id",
              "asset_a",
              "reserve_a",
              "asset_b",
              "reserve_b",
              "fee_numerator",
              "fee_denominator",
              "bid_fee_numerator",
              "bid_fee_denominator",
              "ask_fee_numerator",
              "ask_fee_denominator",
              "slot_no",
              "block_no",
              "tx_id"));

  public static final TableSpec DEX_SWAP =
      new TableSpec(
          "dex_swap",
          ReplayMode.APPEND_ONLY,
          List.of(
              "network",
              "dex",
              "pool_id",
              "tx_id",
              "asset_in",
              "amount_in",
              "asset_out",
              "amount_out",
              "order_ref"),
          List.of(
              "network",
              "dex",
              "pool_id",
              "pair",
              "asset_in",
              "amount_in",
              "asset_out",
              "amount_out",
              "ada_volume",
              "slot_no",
              "block_no",
              "tx_id",
              "order_ref",
              "order_gross_input",
              "order_gross_output",
              "order_min_output",
              "order_payout",
              "order_fee_side"));

  public static final TableSpec DEX_ORDERBOOK_FILL =
      new TableSpec(
          "dex_orderbook_fill",
          ReplayMode.APPEND_ONLY,
          List.of("network", "dex", "pair", "slot_no", "tx_id", "order_ref", "fill_index"),
          List.of(
              "network",
              "dex",
              "tx_id",
              "order_ref",
              "fill_index",
              "order_version",
              "redeemer_action",
              "config_ref",
              "pair",
              "asset_in",
              "amount_in",
              "asset_out",
              "amount_out",
              "ada_volume",
              "maker_fee",
              "taker_fee",
              "contained_fee",
              "payout_address",
              "payout_ref",
              "oracle_ref",
              "oracle_metadata",
              "slot_no",
              "block_no"));

  public static final TableSpec CNT_ASSET =
      new TableSpec(
          "cnt_asset",
          ReplayMode.REPLACING,
          List.of("network", "policy_id", "asset_name"),
          List.of(
              "network",
              "policy_id",
              "asset_name",
              "fingerprint",
              "supply",
              "holder_count",
              "first_mint_slot",
              "ticker",
              "decimals",
              "name"));

  public static final TableSpec CNT_ASSET_METADATA =
      new TableSpec(
          "cnt_asset_metadata",
          ReplayMode.REPLACING,
          List.of("network", "policy_id", "asset_name"),
          List.of(
              "network",
              "policy_id",
              "asset_name",
              "source",
              "metadata_sources",
              "name",
              "name_source",
              "description",
              "description_source",
              "ticker",
              "ticker_source",
              "decimals",
              "decimals_source",
              "url",
              "url_source",
              "logo",
              "logo_source",
              "image",
              "image_source",
              "media_type",
              "media_type_source",
              "properties_sources",
              "slot_no",
              "block_no",
              "tx_id",
              "reference_tx_id",
              "reference_index"));

  public static final TableSpec CNT_ASSET_PUBLIC_TOP =
      new TableSpec(
          "cnt_asset_public_top",
          ReplayMode.REPLACING,
          List.of("network", "rank"),
          List.of(
              "network",
              "rank",
              "policy_id",
              "asset_name",
              "fingerprint",
              "supply",
              "holder_count",
              "first_mint_slot",
              "ticker",
              "decimals",
              "name",
              "metadata_sources",
              "name_source",
              "ticker_source",
              "decimals_source"));

  public static final TableSpec DEX_PAIR_SUMMARY =
      new TableSpec(
          "dex_pair_summary",
          ReplayMode.REPLACING,
          List.of("network", "dex", "rank"),
          List.of(
              "network",
              "dex",
              "rank",
              "asset_a",
              "asset_b",
              "pool_count",
              "reserve_a",
              "reserve_b",
              "dec_a",
              "dec_b",
              "dec_a_approx",
              "dec_b_approx",
              "price_ab",
              "price_ba",
              "price_approx"));

  public static final TableSpec DEX_POOL_PUBLIC_TOP =
      new TableSpec(
          "dex_pool_public_top",
          ReplayMode.REPLACING,
          List.of("network", "dex_filter", "rank"),
          List.of(
              "network",
              "dex_filter",
              "rank",
              "dex",
              "pool_id",
              "asset_a",
              "reserve_a",
              "asset_b",
              "reserve_b",
              "fee_numerator",
              "fee_denominator",
              "bid_fee_numerator",
              "bid_fee_denominator",
              "ask_fee_numerator",
              "ask_fee_denominator",
              "slot_no",
              "block_no",
              "tx_id"));

  public static List<TableSpec> publicAnalyticsTables() {
    return List.of(
        DEX_POOL_STATE,
        DEX_SWAP,
        DEX_ORDERBOOK_FILL,
        CNT_ASSET,
        CNT_ASSET_METADATA,
        CNT_ASSET_PUBLIC_TOP,
        DEX_PAIR_SUMMARY,
        DEX_POOL_PUBLIC_TOP);
  }
}
