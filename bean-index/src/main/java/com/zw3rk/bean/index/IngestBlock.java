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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One block handed to the index for folding (ADR-0011, Tier&nbsp;0 ingest): its hash-bearing {@link
 * IndexPoint} (slot + block hash — the resume checkpoint and rollback anchor), its block number,
 * and its already-decoded, validity-tagged transactions ({@link ConwayBlockBody}). The ingest
 * driver (chain-sync / ImmutableDb backfill) produces these; the fold is pure with respect to the
 * network, so it is exercised directly in tests from synthetic {@link
 * ConwayBlockBody.BlockTransaction}s.
 *
 * <p>A Dijkstra (Leios) ranking block carries the same four Conway segwit body segments plus <b>two
 * trailing Leios {@code StrictMaybe} segments</b>; those are carried opaquely in {@link #leios} so
 * the existing projections (which read only {@link #transactions}) are unchanged for Conway and
 * Dijkstra alike. The two segments' on-chain identity is now <b>confirmed</b> (real rb-81117 golden
 * + authoritative {@code cardano-ledger@leios-prototype}): seg4 = {@link RbLeios#leiosCert}, seg5 =
 * {@link RbLeios#perasCert} — both cert-or-placeholder slots (dijkstra.cddl {@code leios_cert /
 * nil}, {@code peras_cert / nil}: the no-cert placeholders {@code []} and CBOR {@code null} both ⇒
 * absent, else raw cert bytes). The EB <em>announcement</em> lives in the Praos header, <b>not</b>
 * the body. They are carried as raw {@code Optional<byte[]>} and deliberately <b>not parsed</b>
 * here (the cert CDDL is not yet frozen — bean-index Leios plan, Phase&nbsp;C).
 */
public record IngestBlock(
    IndexPoint point,
    long blockNo,
    List<ConwayBlockBody.BlockTransaction> transactions,
    int protoMajor,
    int protoMinor,
    byte[] issuerPoolId,
    Optional<RbLeios> leios) {

  /**
   * Sentinel for "header protocol version not captured at this ingest site" (e.g. from-genesis).
   */
  public static final int UNKNOWN_PROTO = -1;

  /**
   * The two trailing Leios cert-or-placeholder body segments of a Dijkstra ranking block, kept
   * verbatim (raw CBOR bytes) when a real cert is present and {@link Optional#empty()} when the
   * on-the-wire value is a no-cert placeholder — either the empty CBOR array {@code []} ({@code
   * 0x80}, the dijkstra.cddl {@code leios_cert = []} arm) or CBOR {@code null} ({@code 0xf6}, the
   * {@code / nil} arm). Segment identity is <b>confirmed</b> (rb-81117 golden + {@code
   * cardano-ledger@leios-prototype}): {@link #leiosCert} = body seg4, {@link #perasCert} = body
   * seg5. They are still carried <b>raw</b> and <b>not parsed</b> (the cert CDDL is not frozen;
   * Phase&nbsp;C indexes presence + raw bytes only). The {@code byte[]} accessors return the array
   * contained in the {@link Optional}; the compact constructor defensively copies on the way in, so
   * callers must not mutate the returned array.
   */
  public record RbLeios(Optional<byte[]> leiosCert, Optional<byte[]> perasCert) {
    public RbLeios {
      Objects.requireNonNull(leiosCert, "leiosCert");
      Objects.requireNonNull(perasCert, "perasCert");
      leiosCert = leiosCert.map(byte[]::clone);
      perasCert = perasCert.map(byte[]::clone);
    }
  }

  public IngestBlock {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(transactions, "transactions");
    Objects.requireNonNull(leios, "leios");
    if (blockNo < 0) {
      throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
    }
    transactions = List.copyOf(transactions);
    issuerPoolId = issuerPoolId == null ? new byte[0] : issuerPoolId.clone();
  }

  /**
   * Convenience: the header protocol version + block issuer, no Leios carrier (the Conway
   * live-follow / backfill path — {@code epoch_block_protocols} + the reward-calc issuer).
   */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      List<ConwayBlockBody.BlockTransaction> transactions,
      int protoMajor,
      int protoMinor,
      byte[] issuerPoolId) {
    this(point, blockNo, transactions, protoMajor, protoMinor, issuerPoolId, Optional.empty());
  }

  /** Convenience: with the header protocol version but no captured block issuer. */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      List<ConwayBlockBody.BlockTransaction> transactions,
      int protoMajor,
      int protoMinor) {
    this(point, blockNo, transactions, protoMajor, protoMinor, new byte[0], Optional.empty());
  }

  /**
   * Convenience: transactions plus an explicit Leios carrier, no captured protocol version — the
   * era-neutral {@code (transactions, leios)} shape the Conway/Dijkstra body constructors below
   * delegate to. Delegates to the canonical constructor so every existing call site compiles
   * unchanged and the projections (which read only {@link #transactions}) see no behavioural
   * difference.
   */
  public IngestBlock(
      IndexPoint point,
      long blockNo,
      List<ConwayBlockBody.BlockTransaction> transactions,
      Optional<RbLeios> leios) {
    this(point, blockNo, transactions, UNKNOWN_PROTO, UNKNOWN_PROTO, new byte[0], leios);
  }

  /** Convenience: transactions only, with no captured header protocol version (the common case). */
  public IngestBlock(
      IndexPoint point, long blockNo, List<ConwayBlockBody.BlockTransaction> transactions) {
    this(point, blockNo, transactions, Optional.empty());
  }

  /** Convenience: wrap a decoded block body (no Leios segments, no captured protocol version). */
  public IngestBlock(IndexPoint point, long blockNo, ConwayBlockBody body) {
    this(point, blockNo, body.transactions(), Optional.empty());
  }

  /** Convenience: wrap a decoded body with the Dijkstra Leios carrier. */
  public IngestBlock(IndexPoint point, long blockNo, ConwayBlockBody body, RbLeios leios) {
    this(point, blockNo, body.transactions(), Optional.of(leios));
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
}
