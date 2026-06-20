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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves ADA Handles against the index (ADR-0011, Tier&nbsp;1.5). A handle's address is wherever
 * its NFT currently sits, so resolution is pure index lookup — no off-chain registry, no node call:
 *
 * <ul>
 *   <li><b>Forward</b> ({@code $alice → address}): find the unspent UTxO holding the handle NFT and
 *       return its address. The CIP-68 222 user token is tried first, then the classic raw name
 *       ({@link AdaHandle#assetNameCandidates}).
 *   <li><b>Reverse</b> ({@code address → [$handle…]}): the handles among the assets at the
 *       address's unspent UTxOs.
 * </ul>
 *
 * Defaults to the mainnet ADA Handle policy; a different policy (a testnet deployment) can be
 * supplied. Reads use {@link InMemoryIndex}'s by-asset / by-address indexes — O(holders), not a
 * scan.
 */
public final class HandleResolver {

  private final InMemoryIndex index;
  private final byte[] policy;

  public HandleResolver(InMemoryIndex index) {
    this(index, AdaHandle.mainnetPolicy());
  }

  public HandleResolver(InMemoryIndex index, byte[] policy) {
    this.index = Objects.requireNonNull(index, "index");
    this.policy = Objects.requireNonNull(policy, "policy").clone();
  }

  /**
   * The address currently holding {@code handle}'s NFT (the {@code $} prefix is optional), or empty
   * if no live UTxO holds it. Prefers the CIP-68 user token over a classic handle of the same name.
   */
  public Optional<byte[]> resolve(String handle) {
    for (byte[] assetName : AdaHandle.assetNameCandidates(handle)) {
      AssetId id = new AssetId(policy, assetName);
      for (Match m : index.matchesByAsset(id)) {
        if (m.isUnspent()) {
          return Optional.of(m.address());
        }
      }
    }
    return Optional.empty();
  }

  /**
   * The handles (bare, no {@code $}) held at {@code address} — across its unspent UTxOs,
   * de-duplicated.
   */
  public List<String> handlesOf(byte[] address) {
    LinkedHashSet<String> handles = new LinkedHashSet<>();
    for (Match m : index.matchesByAddress(address)) {
      if (!m.isUnspent()) {
        continue;
      }
      for (AssetId asset : m.assets().quantities().keySet()) {
        if (AdaHandle.isHandle(asset, policy)) {
          handles.add(AdaHandle.handleName(asset.assetName()));
        }
      }
    }
    return List.copyOf(handles);
  }
}
