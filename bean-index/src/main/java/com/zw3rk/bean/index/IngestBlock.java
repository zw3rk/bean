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

import com.zw3rk.bean.index.leios.RbLeios;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One block handed to the index for folding (ADR-0011, Tier&nbsp;0 ingest): its hash-bearing {@link
 * IndexPoint} (slot + block hash — the resume checkpoint and rollback anchor), its block number,
 * and its already-decoded, validity-tagged owner-neutral transaction views. The ingest driver
 * (chain-sync / ImmutableDb backfill) produces these; the fold is pure with respect to the network.
 */
public record IngestBlock(
    IndexPoint point,
    long blockNo,
    List<LedgerIndexingProjection.IndexingView> transactions,
    int protoMajor,
    int protoMinor,
    byte[] issuerPoolId,
    Optional<RbLeios> rbLeios) {

  /**
   * Sentinel for "header protocol version not captured at this ingest site" (e.g. from-genesis).
   */
  public static final int UNKNOWN_PROTO = -1;

  public IngestBlock {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(transactions, "transactions");
    if (blockNo < 0) {
      throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
    }
    Objects.requireNonNull(rbLeios, "rbLeios");
    transactions = List.copyOf(transactions);
    issuerPoolId = issuerPoolId == null ? new byte[0] : issuerPoolId.clone();
  }

  /**
   * Compatibility boundary for provider-owned decoded values. Only their immutable neutral views
   * are retained.
   */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> transactions,
      int protoMajor,
      int protoMinor,
      byte[] issuerPoolId,
      Optional<RbLeios> rbLeios) {
    this(point, blockNo, project(transactions), protoMajor, protoMinor, issuerPoolId, rbLeios);
  }

  /** Convenience: with the header protocol version but no captured block issuer or Leios RB. */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> transactions,
      int protoMajor,
      int protoMinor) {
    this(point, blockNo, transactions, protoMajor, protoMinor, new byte[0], Optional.empty());
  }

  /** Convenience: with a captured block issuer pool id (accounting reward-calc input). */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> transactions,
      int protoMajor,
      int protoMinor,
      byte[] issuerPoolId) {
    this(point, blockNo, transactions, protoMajor, protoMinor, issuerPoolId, Optional.empty());
  }

  /** Convenience: with a captured Leios ranking block (staged Leios indexer readiness). */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> transactions,
      int protoMajor,
      int protoMinor,
      Optional<RbLeios> rbLeios) {
    this(point, blockNo, transactions, protoMajor, protoMinor, new byte[0], rbLeios);
  }

  /** Convenience: transactions only, with no captured header protocol version (the common case). */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> transactions) {
    this(point, blockNo, transactions, UNKNOWN_PROTO, UNKNOWN_PROTO);
  }

  private static List<LedgerIndexingProjection.IndexingView> project(
      Collection<? extends LedgerIndexingProjection.ProjectableTransaction> transactions) {
    return Objects.requireNonNull(transactions, "transactions").stream()
        .map(transaction -> Objects.requireNonNull(transaction, "transaction").indexingView())
        .toList();
  }

  /**
   * The block producer's pool id (Blake2b-224 of the issuer cold vkey), or an empty array when the
   * ingest site did not capture it — needed by the ledger-accounting projection's per-pool
   * blocks-produced count (the reward-calc input). <b>Returns the internal array; treat as
   * read-only.</b>
   */
  @Override
  public byte[] issuerPoolId() {
    return issuerPoolId;
  }

  public long slot() {
    return point.slot();
  }

  /** Whether the header protocol version was captured at ingest (live-follow path). */
  public boolean hasProtoVersion() {
    return protoMajor != UNKNOWN_PROTO;
  }

  /** Whether the block producer's pool id was captured at ingest (reward-calc input). */
  public boolean hasIssuer() {
    return issuerPoolId.length > 0;
  }

  // Value equality over the {@code byte[] issuerPoolId} field: the record's implicit
  // equals/hashCode
  // would compare that array by identity, so two otherwise-equal blocks built through the
  // convenience constructors (each defaulting issuerPoolId to a fresh {@code new byte[0]}) would
  // compare unequal — which the dedup/replay paths (ReplaySafeBlockSource) rely on being equal.
  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    return o instanceof IngestBlock other
        && blockNo == other.blockNo
        && protoMajor == other.protoMajor
        && protoMinor == other.protoMinor
        && point.equals(other.point)
        && transactions.equals(other.transactions)
        && java.util.Arrays.equals(issuerPoolId, other.issuerPoolId)
        && rbLeios.equals(other.rbLeios);
  }

  @Override
  public int hashCode() {
    int result = Objects.hash(point, blockNo, transactions, protoMajor, protoMinor, rbLeios);
    return 31 * result + java.util.Arrays.hashCode(issuerPoolId);
  }
}
