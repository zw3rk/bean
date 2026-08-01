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

import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.Credential;
import java.util.Arrays;
import java.util.Objects;

/**
 * A match selector — the typed form of Kupo's pattern grammar (ADR-0011, Tier&nbsp;1 query layer).
 * {@link IndexQuery} resolves a pattern to a candidate match set using the index's secondary keys;
 * the HTTP surface (Task&nbsp;12) parses Kupo's textual patterns (e.g. {@code *}, {@code addr1…},
 * {@code policy.name}, {@code ix@txid}) into these.
 */
public sealed interface Pattern {

  /** The wildcard {@code *}: every match. */
  record Any() implements Pattern {}

  /** A whole address (raw CIP-19 bytes). */
  record Address(byte[] address) implements Pattern {
    public Address {
      Objects.requireNonNull(address, "address");
      address = address.clone();
    }

    @Override
    public byte[] address() {
      return address.clone();
    }
  }

  /** Every output whose address carries this payment credential. */
  record Payment(Credential credential) implements Pattern {
    public Payment {
      Objects.requireNonNull(credential, "credential");
    }
  }

  /** Every output whose (base) address carries this stake credential. */
  record Stake(Credential credential) implements Pattern {
    public Stake {
      Objects.requireNonNull(credential, "credential");
    }
  }

  /**
   * Every output holding a native asset under {@code policyId}; if {@code assetName} is {@code
   * null} the pattern matches the <em>whole policy</em> (Kupo's {@code policy.*}), otherwise the
   * one asset.
   */
  record Asset(byte[] policyId, byte[] assetName) implements Pattern {
    public Asset {
      Objects.requireNonNull(policyId, "policyId");
      policyId = policyId.clone();
      assetName = assetName == null ? null : assetName.clone();
    }

    public boolean isWholePolicy() {
      return assetName == null;
    }

    @Override
    public byte[] policyId() {
      return policyId.clone();
    }

    @Override
    public byte[] assetName() {
      return assetName == null ? null : assetName.clone();
    }
  }

  /** A single output reference ({@code output_index@transaction_id}). */
  record OutputReference(OutputRef ref) implements Pattern {
    public OutputReference {
      Objects.requireNonNull(ref, "ref");
    }
  }

  static Pattern any() {
    return new Any();
  }

  /**
   * Whether {@code match} satisfies this selector — the per-match predicate (e.g. for UtxoRPC
   * {@code WatchTx}, which filters a stream rather than resolving via the index's secondary keys).
   */
  default boolean matches(Match match) {
    return switch (this) {
      case Any ignored -> true;
      case Address a -> Arrays.equals(match.address(), a.address());
      case Payment p ->
          p.credential().equals(LedgerAddressAdapter.paymentCredentialOf(match.address()));
      case Stake s ->
          s.credential().equals(LedgerAddressAdapter.stakeCredentialOf(match.address()));
      case Asset a ->
          a.isWholePolicy()
              ? hasPolicy(match, a.policyId())
              : match.assets().quantities().containsKey(new AssetId(a.policyId(), a.assetName()));
      case OutputReference o -> match.ref().equals(o.ref());
    };
  }

  private static boolean hasPolicy(Match match, byte[] policyId) {
    for (AssetId id : match.assets().quantities().keySet()) {
      if (Arrays.equals(id.policyId(), policyId)) {
        return true;
      }
    }
    return false;
  }
}
