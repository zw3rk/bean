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
package com.zw3rk.bean.network.protocols.n2c;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.List;
import java.util.Objects;

/**
 * The client-side query-CBOR builders for the N2C LocalStateQuery <b>staking</b> surface
 * (n2c-staking-queries I6 cross-check tooling) — the same nine inner Shelley/Conway query tags a
 * Cardano node answers, encoded into the full {@code BlockQuery → QueryIfCurrent → era → inner}
 * wire envelope so a {@link NodeToClientSession} can ask a bean or stock cardano-node the
 * byte-identical query.
 *
 * <p>The envelope (every query) is {@code [0, [0, [eraIndex, inner]]]} where {@code 0} = {@code
 * BlockQuery}, the next {@code 0} = {@code QueryIfCurrent}, {@code eraIndex} = the deployed era's
 * telescope index (Conway = 6), and {@code inner = [tag]} (no argument) or {@code [tag, arg]} (one
 * pre-encoded CBOR argument). This is the query-building half of the public N2C seam; the retained
 * node's loopback and spec-golden tests verify it byte-for-byte against the server encoder.
 *
 * <p>The two {@code GetCBOR}-wrapped queries — {@code GetPoolState} (19) and {@code
 * GetStakeSnapshots} (20) — nest under the {@code GetCBOR} outer tag 9: {@code inner = [9, [tag,
 * maybeFilter]]} where the filter is {@code null} ({@code Maybe Nothing} = all pools) or a set of
 * pool ids.
 */
public final class StakingLsqQueries {

  private StakingLsqQueries() {}

  // The inner Shelley/Conway LedgerQuery tags this cross-check covers (Ouroboros.Consensus.Shelley
  // .Ledger.Query). Public so the capture tool's per-query manifest and the tests share the
  // constants.
  public static final int GET_FILTERED_DELEGATIONS_AND_REWARDS = 10;
  public static final int GET_STAKE_POOLS = 16;
  public static final int GET_STAKE_POOL_PARAMS = 17;
  public static final int GET_POOL_STATE = 19;
  public static final int GET_STAKE_SNAPSHOTS = 20;
  public static final int GET_STAKE_DELEG_DEPOSITS = 22;
  public static final int GET_FILTERED_VOTE_DELEGATEES = 28;
  public static final int GET_PROPOSALS = 31;
  public static final int GET_STAKE_DISTRIBUTION_2 = 37;

  /** The {@code GetCBOR} outer query tag (wraps GetPoolState / GetStakeSnapshots). */
  public static final int GET_CBOR = 9;

  // ---- the nine staking queries (full BlockQuery → QueryIfCurrent envelope)
  // ----------------------

  /** {@code GetStakePools} (16) — {@code query stake-pools}; no argument. */
  public static byte[] getStakePools(int eraIndex) {
    return simple(eraIndex, GET_STAKE_POOLS);
  }

  /**
   * {@code GetFilteredDelegationsAndRewardAccounts} (10) — {@code query stake-address-info};
   * argument = a {@code Set (Credential Staking)} ({@code credSet}).
   */
  public static byte[] getFilteredDelegationsAndRewards(int eraIndex, byte[] credSetCbor) {
    return withArg(eraIndex, GET_FILTERED_DELEGATIONS_AND_REWARDS, credSetCbor);
  }

  /** {@code GetStakeDelegDeposits} (22) — argument = a {@code Set (Credential Staking)}. */
  public static byte[] getStakeDelegDeposits(int eraIndex, byte[] credSetCbor) {
    return withArg(eraIndex, GET_STAKE_DELEG_DEPOSITS, credSetCbor);
  }

  /** {@code GetFilteredVoteDelegatees} (28) — argument = a {@code Set (Credential Staking)}. */
  public static byte[] getFilteredVoteDelegatees(int eraIndex, byte[] credSetCbor) {
    return withArg(eraIndex, GET_FILTERED_VOTE_DELEGATEES, credSetCbor);
  }

  /**
   * {@code GetStakePoolParams} (17) — argument = a {@code Set (KeyHash StakePool)} ({@code
   * poolIdSet}).
   */
  public static byte[] getStakePoolParams(int eraIndex, byte[] poolIdSetCbor) {
    return withArg(eraIndex, GET_STAKE_POOL_PARAMS, poolIdSetCbor);
  }

  /** {@code GetStakeDistribution2} (37) — {@code query stake-distribution}; no argument. */
  public static byte[] getStakeDistribution2(int eraIndex) {
    return simple(eraIndex, GET_STAKE_DISTRIBUTION_2);
  }

  /**
   * {@code GetProposals} (31) — argument = a {@code Set GovActionId}; {@code cardano-cli} sends the
   * empty set (= "all"), so {@code govActionIdSetCbor} is typically the empty-set CBOR.
   */
  public static byte[] getProposals(int eraIndex, byte[] govActionIdSetCbor) {
    return withArg(eraIndex, GET_PROPOSALS, govActionIdSetCbor);
  }

  /**
   * {@code GetPoolState} (19), {@code GetCBOR}-wrapped — {@code query pool-state}. The inner is
   * {@code [9, [19, maybeFilter]]}: {@code maybePoolIdSetCbor} is {@code null} ({@code Maybe
   * Nothing} = all pools) or a {@code Set (KeyHash StakePool)}.
   */
  public static byte[] getPoolState(int eraIndex, byte[] maybePoolIdSetCbor) {
    return cborWrapped(eraIndex, GET_POOL_STATE, maybePoolIdSetCbor);
  }

  /**
   * {@code GetStakeSnapshots} (20), {@code GetCBOR}-wrapped — {@code query stake-snapshot}. The
   * inner is {@code [9, [20, maybeFilter]]}; {@code maybePoolIdSetCbor} as for {@link
   * #getPoolState}.
   */
  public static byte[] getStakeSnapshots(int eraIndex, byte[] maybePoolIdSetCbor) {
    return cborWrapped(eraIndex, GET_STAKE_SNAPSHOTS, maybePoolIdSetCbor);
  }

  // ---- argument encoders ------------------------------------------------------------------------

  /** The cbor-sets-spec set tag (258), required by the strict {@code fromCBOR} set decoders. */
  private static final int SET_TAG = 258;

  /**
   * A {@code Set (Credential Staking)} query argument: the {@code 258} set tag then a
   * definite-length array of {@code [credType, b28]} credentials ({@code credType} 0 = key hash, 1
   * = script hash), in the order given. The {@code 258} tag is mandatory: the stock node decodes
   * the set-argument queries that go through the plain {@code fromCBOR} path
   * (GetStakePoolParams/GetPoolState/ GetStakeSnapshots/GetStakeDelegDeposits) with the strict
   * cbor-sets-spec decoder, which <em>requires</em> the tag (a plain array fails with "expected
   * tag"); the era-versioned ({@code fromEraCBOR}) queries
   * (GetFilteredDelegationsAndRewardAccounts/GetFilteredVoteDelegatees) permit but do not require
   * it, so a single tagged form is accepted by every staking query. bean's own decoders tolerate
   * the optional tag.
   *
   * <p><b>Canonical order is mandatory.</b> The strict cbor-sets-spec decoder rejects an
   * out-of-order set with "Canonicity violation while decoding Set", so the elements MUST be
   * emitted in Haskell {@code Ord (Credential)} order: <em>all</em> script-hash credentials
   * (constructor 0) before <em>all</em> key-hash credentials (constructor 1), then by the unsigned
   * 28-byte hash. (Note: the credential's {@code [credType, …]} <em>wire</em> tag is
   * 0=key/1=script, the inverse of the {@code Ord} constructor index — script sorts first despite
   * encoding to {@code 1}.)
   */
  public static byte[] credentialSet(List<Credential> creds) {
    List<Credential> sorted = new java.util.ArrayList<>(Objects.requireNonNull(creds, "creds"));
    sorted.sort(CREDENTIAL_ORD);
    CborWriter w = new CborWriter().writeTag(SET_TAG).writeArrayHeader(sorted.size());
    for (Credential c : sorted) {
      w.writeArrayHeader(2).writeUInt(c.script() ? 1 : 0).writeBytes(c.hash());
    }
    return w.toByteArray();
  }

  /**
   * A {@code Set (KeyHash StakePool)} query argument: the {@code 258} set tag then a
   * definite-length array of 28-byte pool ids, in canonical unsigned-hash order (the strict {@code
   * fromCBOR} pool-set decoders require both the tag and the sorted order — see {@link
   * #credentialSet}).
   */
  public static byte[] poolIdSet(List<byte[]> poolIds) {
    List<byte[]> sorted = new java.util.ArrayList<>(Objects.requireNonNull(poolIds, "poolIds"));
    sorted.forEach(StakingLsqQueries::requireHash28);
    sorted.sort(UNSIGNED_BYTES);
    CborWriter w = new CborWriter().writeTag(SET_TAG).writeArrayHeader(sorted.size());
    for (byte[] id : sorted) {
      w.writeBytes(id);
    }
    return w.toByteArray();
  }

  /**
   * Haskell {@code Ord (Credential)}: script (constructor 0) before key (constructor 1), then hash.
   */
  private static final java.util.Comparator<Credential> CREDENTIAL_ORD =
      java.util.Comparator.comparing(Credential::script, java.util.Comparator.reverseOrder())
          .thenComparing(Credential::hash, StakingLsqQueries::compareUnsigned);

  /** Unsigned lexicographic byte-array order. */
  private static final java.util.Comparator<byte[]> UNSIGNED_BYTES =
      StakingLsqQueries::compareUnsigned;

  private static int compareUnsigned(byte[] a, byte[] b) {
    int n = Math.min(a.length, b.length);
    for (int i = 0; i < n; i++) {
      int d = (a[i] & 0xff) - (b[i] & 0xff);
      if (d != 0) {
        return d;
      }
    }
    return a.length - b.length;
  }

  /**
   * A {@code Maybe (Set (KeyHash StakePool))} = {@code Nothing} (all pools). The {@code fromCBOR}
   * {@code Maybe} decoder is list-based ({@code decodeMaybe}), so {@code Nothing} is the empty list
   * {@code []} ({@code 0x80}), <em>not</em> a CBOR {@code null}.
   */
  public static byte[] maybeAllPools() {
    return new CborWriter().writeArrayHeader(0).toByteArray();
  }

  /** A {@code Set GovActionId} query argument; {@code cardano-cli} sends the empty set ("all"). */
  public static byte[] emptyGovActionIdSet() {
    return new CborWriter().writeArrayHeader(0).toByteArray();
  }

  /** A 28-byte {@code [credType, hash]} staking credential — the query argument primitive. */
  public record Credential(boolean script, byte[] hash) {
    public Credential {
      hash = requireHash28(hash).clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    public static Credential keyHash(byte[] hash) {
      return new Credential(false, hash);
    }

    public static Credential scriptHash(byte[] hash) {
      return new Credential(true, hash);
    }
  }

  private static byte[] requireHash28(byte[] hash) {
    Objects.requireNonNull(hash, "hash");
    if (hash.length != 28) {
      throw new IllegalArgumentException("staking credential and pool hashes must be 28 bytes");
    }
    return hash;
  }

  // ---- envelope builders ------------------------------------------------------------------------

  /** A no-argument QueryIfCurrent query: {@code [0, [0, [era, [tag]]]]}. */
  private static byte[] simple(int eraIndex, int tag) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0) // BlockQuery
        .writeArrayHeader(2)
        .writeUInt(0) // QueryIfCurrent
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeArrayHeader(1)
        .writeUInt(tag)
        .toByteArray();
  }

  /**
   * A QueryIfCurrent query carrying one pre-encoded CBOR argument: {@code [0, [0, [era, [tag,
   * arg]]]]}.
   */
  private static byte[] withArg(int eraIndex, int tag, byte[] argCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeEncoded(argCbor)
        .toByteArray();
  }

  /**
   * A {@code GetCBOR}-wrapped query: {@code [0, [0, [era, [9, [tag, maybeFilter]]]]]}. The
   * inner-most {@code [tag, maybeFilter]} is the wrapped query; the dispatcher's {@code getCbor}
   * reads it and returns the inner result as a CBOR bytestring (mkSerialised).
   *
   * <p>{@code GetPoolState}/{@code GetStakeSnapshots} take a {@code Maybe (Set poolId)} filter
   * decoded through the strict {@code fromCBOR} path, where {@code Maybe} is <b>list-encoded</b>
   * ({@code encodeMaybe}/{@code decodeMaybe}, cardano-binary): {@code Nothing} = {@code []} ({@code
   * 0x80}), {@code Just s} = {@code [s]} ({@code 0x81 <s>}) — <em>not</em> a CBOR {@code null}. So
   * {@code maybeFilterCbor == null} (all pools) becomes the empty list and a present set is wrapped
   * in a one-element list.
   */
  private static byte[] cborWrapped(int eraIndex, int wrappedTag, byte[] maybeFilterCbor) {
    byte[] maybeFilter =
        maybeFilterCbor == null
            ? maybeAllPools() // Nothing → []
            : new CborWriter().writeArrayHeader(1).writeEncoded(maybeFilterCbor).toByteArray();
    byte[] innerQuery =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(wrappedTag)
            .writeEncoded(maybeFilter)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeArrayHeader(2)
        .writeUInt(GET_CBOR)
        .writeEncoded(innerQuery)
        .toByteArray();
  }

  /** The deployed Conway era telescope index (6) — the default era for these queries. */
  public static int conwayEra() {
    return Era.CONWAY.telescopeIndex();
  }
}
