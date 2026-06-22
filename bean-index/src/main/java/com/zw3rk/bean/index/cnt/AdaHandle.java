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

import com.zw3rk.bean.ledger.conway.AssetId;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * ADA Handle ({@code $handle}) name ↔ asset-name encoding (ADR-0011, Tier&nbsp;1.5 CNT). A handle
 * is an NFT under the ADA Handle minting policy; the on-chain asset name encodes the handle string,
 * and the address that resolves a handle is whoever currently holds that NFT (see {@code
 * HandleResolver}).
 *
 * <p>Two on-chain shapes, both observed live (mainnet, epoch 638):
 *
 * <ul>
 *   <li><b>Classic (CIP-25):</b> asset name = the handle's raw UTF-8 bytes (no label prefix). E.g.
 *       {@code $cardano} → {@code 63617264616e6f}.
 *   <li><b>CIP-68:</b> the user-facing token is a CIP-67 <b>222</b> NFT ({@code 000de140 ‖ name});
 *       a sibling CIP-67 <b>100</b> reference NFT ({@code 000643b0 ‖ name}) carries the metadata
 *       datum. Address resolution follows the 222 user token. E.g. {@code $terafab} → {@code
 *       000de14074657261666162}.
 * </ul>
 *
 * <p>The leading {@code $} is an off-chain display convention only — it is not part of the asset
 * name. The encoders are policy-agnostic; callers supply the policy when building an {@link
 * AssetId}. There are <b>two</b> live ADA Handle minting policies, and each is the <b>same on every
 * network</b> (preview / preprod / mainnet — the minting script, hence its hash, is
 * network-agnostic): the original {@link #MAINNET_POLICY_HEX} and the Decentralized-Minting {@link
 * #DEMI_POLICY_HEX} (launched 2025). Source: KoraLabs {@code kora-labs-common} {@code
 * src/handles/policies.ts} (HANDLE_POLICIES). {@link #allPolicies()} returns both — what a handle
 * index should recognise.
 */
public final class AdaHandle {

  /** The ADA Handle mainnet minting-policy id. */
  public static final String MAINNET_POLICY_HEX =
      "f0ff48bbb7bbe9d59a40f1ce90e9e9d0ff5002ec48f232b49ca0fb9a";

  /**
   * The original ADA Handle minting-policy id (28 bytes; same on all networks). <b>Returns a
   * copy.</b>
   */
  public static byte[] mainnetPolicy() {
    return HexFormat.of().parseHex(MAINNET_POLICY_HEX);
  }

  /**
   * The ADA Handle <b>Decentralized-Minting (DeMi)</b> policy id (KoraLabs, 2025) — the second live
   * handle policy, same on every network ({@code isDeMi} in HANDLE_POLICIES).
   */
  public static final String DEMI_POLICY_HEX =
      "6c32db33a422e0bc2cb535bb850b5a6e9a9572222056d6ddc9cbc26e";

  /** The DeMi ADA Handle minting-policy id (28 bytes). <b>Returns a copy.</b> */
  public static byte[] demiPolicy() {
    return HexFormat.of().parseHex(DEMI_POLICY_HEX);
  }

  /**
   * Every known ADA Handle minting policy (original + DeMi). Both are network-agnostic, so this is
   * the full set a handle index should recognise on any network. <b>Returns fresh copies.</b>
   */
  public static List<byte[]> allPolicies() {
    return List.of(mainnetPolicy(), demiPolicy());
  }

  private AdaHandle() {}

  /**
   * Normalise a user handle: drop a leading {@code $} and lower-case (handles are lower-case
   * ASCII).
   */
  public static String normalize(String handle) {
    String h = handle.startsWith("$") ? handle.substring(1) : handle;
    return h.toLowerCase(Locale.ROOT);
  }

  /** The classic (CIP-25) asset name for {@code handle}: its raw UTF-8 bytes. */
  public static byte[] classicAssetName(String handle) {
    return normalize(handle).getBytes(StandardCharsets.UTF_8);
  }

  /**
   * The CIP-68 user-token (222) asset name: the CIP-67 222 prefix followed by the handle's bytes.
   */
  public static byte[] cip68UserAssetName(String handle) {
    return labelled(Cip67.LABEL_NFT, handle);
  }

  /** The CIP-68 reference-token (100) asset name: its UTxO datum holds the handle's metadata. */
  public static byte[] cip68ReferenceAssetName(String handle) {
    return labelled(Cip67.LABEL_REFERENCE_NFT, handle);
  }

  /**
   * The asset names a handle could be registered under, most-specific first: the CIP-68 222 user
   * token, then the classic raw name. A resolver tries these in order.
   */
  public static List<byte[]> assetNameCandidates(String handle) {
    return List.of(cip68UserAssetName(handle), classicAssetName(handle));
  }

  /**
   * Whether {@code asset} is under {@code policy} (the ADA Handle policy the resolver is configured
   * with).
   */
  public static boolean isHandle(AssetId asset, byte[] policy) {
    return Arrays.equals(asset.policyId(), policy);
  }

  /**
   * The handle string an ADA Handle asset name encodes — stripping a CIP-67 222/100 label prefix if
   * present (CIP-68), else the raw bytes (classic). Returns the bare handle (no {@code $}).
   */
  public static String handleName(byte[] assetName) {
    byte[] name = assetName;
    if (hasPrefix(name, Cip67.prefix(Cip67.LABEL_NFT))
        || hasPrefix(name, Cip67.prefix(Cip67.LABEL_REFERENCE_NFT))) {
      name = Arrays.copyOfRange(name, 4, name.length);
    }
    return new String(name, StandardCharsets.UTF_8);
  }

  private static byte[] labelled(int label, String handle) {
    byte[] prefix = Cip67.prefix(label);
    byte[] name = normalize(handle).getBytes(StandardCharsets.UTF_8);
    byte[] out = new byte[prefix.length + name.length];
    System.arraycopy(prefix, 0, out, 0, prefix.length);
    System.arraycopy(name, 0, out, prefix.length, name.length);
    return out;
  }

  private static boolean hasPrefix(byte[] name, byte[] prefix) {
    if (name.length < prefix.length) {
      return false;
    }
    return Arrays.equals(Arrays.copyOfRange(name, 0, prefix.length), prefix);
  }
}
