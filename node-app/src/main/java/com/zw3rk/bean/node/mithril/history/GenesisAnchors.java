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
package com.zw3rk.bean.node.mithril.history;

import java.util.HexFormat;
import java.util.Map;

/**
 * The per-network <b>configured genesis hash</b> the history backfill hash-chains its very first
 * downloaded block's {@code prevHash} against (owner decision 1 / REVIEW M1: "verify the first
 * downloaded block against the configured genesis hash, not just the anchor linkage" — {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §2.1, §3).
 *
 * <p>This is deliberately <b>not derived from anything the backfill itself downloads</b> — checking
 * a Byron EBB's {@code prevBlock} against a value read from the same archive would be circular,
 * true of any archive the CDN happened to serve. The value is cardano-node's own public,
 * operator-facing network configuration ({@code ByronGenesisHash} in the node's cardano config),
 * the same value a cardano-node operator pins today.
 *
 * <p>Only mainnet's value is verified here (cited below) and so is the only one hardcoded; preprod
 * and preview require an explicit {@code --genesis-hash} on the backfill CLI rather than a guessed
 * constant — a wrong hardcoded hash would make the whole hash-chain check vacuous for those
 * networks (every first-block comparison would be against a value nobody checked).
 */
public final class GenesisAnchors {

  private GenesisAnchors() {}

  /**
   * Mainnet's Byron genesis hash — verified against {@code
   * configuration/cardano/mainnet-config.json} ({@code "ByronGenesisHash"}) in the local {@code
   * cardano-node} checkout, 2026-10-04. This is the value a mainnet Byron epoch-boundary block 0's
   * {@code prevBlock} field must equal.
   */
  public static final String MAINNET_HEX =
      requireHash32("5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb");

  /**
   * Re-checks a hardcoded hash literal's length at class-init time: a typo dropping or adding one
   * hex digit would otherwise silently produce a hash of the wrong byte length, and every genesis
   * check would throw deep inside {@code BackfillRunner} instead of at this one obvious source.
   */
  private static String requireHash32(String hex) {
    if (hex.length() != 64) {
      throw new ExceptionInInitializerError(
          "genesis hash literal must be 64 hex chars (32 bytes), was " + hex.length());
    }
    return hex;
  }

  private static final Map<String, String> BY_NETWORK = Map.of("mainnet", MAINNET_HEX);

  /**
   * The configured genesis hash (32 raw bytes) for {@code network}, or empty if none is pinned here
   * — the caller must then require an explicit {@code --genesis-hash}.
   */
  public static java.util.Optional<byte[]> forNetwork(String network) {
    String hex = BY_NETWORK.get(network);
    return hex == null
        ? java.util.Optional.empty()
        : java.util.Optional.of(HexFormat.of().parseHex(hex));
  }
}
