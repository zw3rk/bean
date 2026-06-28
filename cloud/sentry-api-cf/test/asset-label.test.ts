// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  assetIdLabel,
  assetNameFromHex,
  cntTokenLabel,
  enrichCntRows,
  enrichDexRows,
  pairLabel,
} from "../src/asset-label.ts";

test("assetNameFromHex decodes printable on-chain asset names", () => {
  assert.equal(assetNameFromHex("484f534b59"), "HOSKY");
  assert.equal(assetNameFromHex("504157"), "PAW");
  assert.equal(assetNameFromHex("434849434f494e"), "CHICOIN");
});

test("assetNameFromHex trims edge control bytes but rejects embedded controls", () => {
  assert.equal(assetNameFromHex("50414c4d0a"), "PALM");
  assert.equal(assetNameFromHex("0950414c4d00"), "PALM");
  assert.equal(assetNameFromHex("50410a4c4d"), "");
  assert.equal(
    assetIdLabel("b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50410a4c4d"),
    "b7c5cd5...6c28eaf4d",
  );
});

test("assetNameFromHex strips valid CIP-67 labels before display", () => {
  assert.equal(assetNameFromHex("000de14074657261666162"), "terafab");
  assert.equal(assetNameFromHex("0014df105553444d"), "USDM");
  assert.equal(assetNameFromHex("0014df10686f736b79776966686174"), "hoskywifhat");
});

test("assetNameFromHex keeps malformed CIP-67-looking names on the raw fallback path", () => {
  assert.equal(assetNameFromHex("0014df11686f736b79776966686174"), "0014df1...966686174");
});

test("asset labels render lovelace and policy.asset-name ids for DEX rows", () => {
  assert.equal(assetIdLabel("lovelace"), "ADA");
  assert.equal(
    assetIdLabel("7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157"),
    "PAW",
  );
  assert.equal(
    pairLabel(
      "7ccb5f1c63bd022ba06327c55f48877a1c594a1f162e5af52b1ab742.504157|be18c25cdb2dbe713131a313d257456664d0f3bc9fc316fd256fcf2f.434849434f494e",
    ),
    "PAW/CHICOIN",
  );
  assert.equal(
    pairLabel(
      "c48cbb3d5e57ed56e276bc45f99ab39abe94e6cd7ac39fb402da47ad.0014df105553444d|fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae456.55534441",
    ),
    "USDM/USDA",
  );
  assert.equal(
    pairLabel("ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a"),
    "ADA/PALM",
  );
});

test("CNT labels prefer registry fields, then decoded asset name, then fingerprint", () => {
  assert.equal(cntTokenLabel({ ticker: "MIN", asset_name: "484f534b59", fingerprint: "asset1x" }), "MIN");
  assert.equal(cntTokenLabel({ name: "Token Name", asset_name: "484f534b59", fingerprint: "asset1x" }), "Token Name");
  assert.equal(cntTokenLabel({ asset_name: "484f534b59", fingerprint: "asset17q7" }), "HOSKY");
  assert.equal(
    cntTokenLabel({
      asset_name: "",
      fingerprint: "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
    }),
    "asset17q...03f0d9",
  );
});

test("API enrichers add readable labels without dropping raw fields", () => {
  assert.deepEqual(enrichDexRows([{ asset_a: "lovelace", asset_b: "aa.4e49474854" }]), [
    {
      asset_a: "lovelace",
      asset_b: "aa.4e49474854",
      asset_a_label: "ADA",
      asset_b_label: "NIGHT",
      pair_label: "ADA/NIGHT",
    },
  ]);

  assert.deepEqual(enrichCntRows([{ policy_id: "aa", asset_name: "484f534b59", fingerprint: "asset17q7" }]), [
    {
      policy_id: "aa",
      asset_name: "484f534b59",
      fingerprint: "asset17q7",
      asset_name_label: "HOSKY",
      label: "HOSKY",
    },
  ]);
});
