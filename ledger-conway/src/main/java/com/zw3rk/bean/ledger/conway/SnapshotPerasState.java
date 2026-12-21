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
package com.zw3rk.bean.ledger.conway;

import java.util.Arrays;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * The {@code PerasState} carried as the third element of a snapshot's {@code ExtLedgerState},
 * verified against ouroboros-consensus {@code Ouroboros.Consensus.Ledger.Peras} ({@code
 * PerasState}) and {@code ...Ledger.Extended} ({@code decodeExtLedgerState}): the CBOR form is the
 * 2-element array {@code [perasEpochContextResolver, StrictMaybe(latestPerasCertOnChainRound)]}.
 * A legacy arity-2 {@code ExtLedgerState} has no such element; upstream substitutes a default
 * {@code PerasState} (resolver {@code NoPerasEnabled} in both epochs, no cert round on chain).
 *
 * <p>The epoch-context resolver is kept as its verbatim encoded CBOR item: reconstructing the
 * two-epoch committee contexts from it is Wave P1 work, and keeping the bytes verbatim means a
 * snapshot written by a newer consensus round-trips through this reader without invention. The
 * {@code StrictMaybe} uses upstream {@code encodeStrictMaybe} (= {@code encodeMaybe}): {@code
 * SNothing} is {@code []} ({@code 0x80}) and {@code SJust r} is {@code [r]} ({@code 0x81 <uint64>});
 * it is rollback-coupled ledger state (the youngest Peras certificate round on the preferred
 * chain), not a monotonic side variable.
 *
 * @param resolverRaw the verbatim CBOR encoding of {@code PerasEpochContextResolver} (never null)
 * @param latestPerasCertOnChainRound the youngest on-chain Peras certificate round, if any
 */
public record SnapshotPerasState(byte[] resolverRaw, OptionalLong latestPerasCertOnChainRound) {

  /**
   * The upstream default {@code PerasState} for a legacy arity-2 {@code ExtLedgerState}:
   * {@code PerasEpochContextResolver NoPerasEnabled NoPerasEnabled} — CBOR {@code [1, [], []]}
   * ({@code 83 01 80 80}; tag 1 = the resolver's two-epoch form; each {@code PerasEnabled} is
   * {@code encodeMaybe} of a {@code Maybe}: {@code NoPerasEnabled} = {@code []}, {@code
   * PerasEnabled ctx} = {@code [ctx]}) — and no cert round on chain (the {@code StrictMaybe}
   * {@code SNothing} = {@code []}, giving the golden trailing {@code 82 83 01 80 80 80}).
   */
  public static final SnapshotPerasState DEFAULT =
      new SnapshotPerasState(new byte[] {(byte) 0x83, 0x01, (byte) 0x80, (byte) 0x80},
          OptionalLong.empty());

  public SnapshotPerasState {
    Objects.requireNonNull(resolverRaw, "resolverRaw");
    Objects.requireNonNull(latestPerasCertOnChainRound, "latestPerasCertOnChainRound");
    resolverRaw = resolverRaw.clone();
  }

  /** A fresh copy; callers must not mutate the returned array. */
  @Override
  public byte[] resolverRaw() {
    return resolverRaw.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof SnapshotPerasState that
        && Arrays.equals(resolverRaw, that.resolverRaw)
        && latestPerasCertOnChainRound.equals(that.latestPerasCertOnChainRound);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(resolverRaw) + latestPerasCertOnChainRound.hashCode();
  }
}
