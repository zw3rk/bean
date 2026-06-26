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
});

test("CNT labels prefer registry fields, then decoded asset name, then fingerprint", () => {
  assert.equal(cntTokenLabel({ ticker: "MIN", asset_name: "484f534b59", fingerprint: "asset1x" }), "MIN");
  assert.equal(cntTokenLabel({ name: "Token Name", asset_name: "484f534b59", fingerprint: "asset1x" }), "Token Name");
  assert.equal(cntTokenLabel({ asset_name: "484f534b59", fingerprint: "asset17q7" }), "HOSKY");
  assert.equal(cntTokenLabel({ asset_name: "", fingerprint: "asset17q7" }), "asset17q7");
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
