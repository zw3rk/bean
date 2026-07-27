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

import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * A matched transaction output, with its full create/spend lifecycle — the unit the index stores
 * and the Kupo {@code /matches} object serialises (ADR-0011, Tier&nbsp;1). A match is created when
 * a block produces the output ({@link #createdAt}) and is completed in place when a later block
 * spends it ({@link #spentAt}); an unspent output has a {@code null} {@link #spentAt}.
 *
 * <p>Immutable value: byte[] components are defensively copied and {@code equals}/{@code hashCode}
 * are by value. {@link #withSpend} returns a new, spent match (the rollback-aware index keeps the
 * unspent version in its undo log).
 */
public record Match(
    OutputRef ref,
    int transactionIndex,
    byte[] address,
    long coin,
    MultiAsset assets,
    DatumRef datum,
    byte[] scriptHash,
    IndexPoint createdAt,
    Spend spentAt) {

  /** Reference-script hash length and inline-datum hash length: Blake2b-256 / Blake2b-224 sizes. */
  private static final int SCRIPT_HASH_LEN = 28;

  /** Validates and defensively copies; {@code datum} defaults to {@link DatumRef#NONE} if null. */
  public Match {
    Objects.requireNonNull(ref, "ref");
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(assets, "assets");
    Objects.requireNonNull(createdAt, "createdAt");
    if (transactionIndex < 0) {
      throw new IllegalArgumentException("transactionIndex must be non-negative");
    }
    if (coin < 0) {
      throw new IllegalArgumentException("coin must be non-negative: " + coin);
    }
    if (scriptHash != null && scriptHash.length != SCRIPT_HASH_LEN) {
      throw new IllegalArgumentException(
          "reference-script hash must be " + SCRIPT_HASH_LEN + " bytes, got " + scriptHash.length);
    }
    datum = datum == null ? DatumRef.NONE : datum;
    address = address.clone();
    scriptHash = scriptHash == null ? null : scriptHash.clone();
  }

  /** A freshly-created (unspent) output. */
  public static Match created(
      OutputRef ref,
      int transactionIndex,
      byte[] address,
      long coin,
      MultiAsset assets,
      DatumRef datum,
      byte[] scriptHash,
      IndexPoint createdAt) {
    return new Match(
        ref, transactionIndex, address, coin, assets, datum, scriptHash, createdAt, null);
  }

  /** The raw address bytes. <b>Returns a copy.</b> */
  @Override
  public byte[] address() {
    return address.clone();
  }

  /** Lowercase hex of the address bytes. */
  public String addressHex() {
    return HexFormat.of().formatHex(address);
  }

  /** The reference-script hash, or {@code null} if none. <b>Returns a copy.</b> */
  @Override
  public byte[] scriptHash() {
    return scriptHash == null ? null : scriptHash.clone();
  }

  public boolean hasReferenceScript() {
    return scriptHash != null;
  }

  /** The spend record, if this output has been consumed. */
  public Optional<Spend> spent() {
    return Optional.ofNullable(spentAt);
  }

  public boolean isUnspent() {
    return spentAt == null;
  }

  /** A copy of this match marked spent by {@code spend} (idempotent re-spend throws). */
  public Match withSpend(Spend spend) {
    Objects.requireNonNull(spend, "spend");
    if (spentAt != null) {
      throw new IllegalStateException("output " + ref + " already spent at " + spentAt.point());
    }
    return new Match(
        ref, transactionIndex, address, coin, assets, datum, scriptHash, createdAt, spend);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Match m
        && ref.equals(m.ref)
        && transactionIndex == m.transactionIndex
        && coin == m.coin
        && Arrays.equals(address, m.address)
        && assets.equals(m.assets)
        && datum.equals(m.datum)
        && Arrays.equals(scriptHash, m.scriptHash)
        && createdAt.equals(m.createdAt)
        && Objects.equals(spentAt, m.spentAt);
  }

  @Override
  public int hashCode() {
    int h = ref.hashCode();
    h = 31 * h + transactionIndex;
    h = 31 * h + Long.hashCode(coin);
    h = 31 * h + Arrays.hashCode(address);
    h = 31 * h + assets.hashCode();
    h = 31 * h + datum.hashCode();
    h = 31 * h + Arrays.hashCode(scriptHash);
    h = 31 * h + createdAt.hashCode();
    h = 31 * h + Objects.hashCode(spentAt);
    return h;
  }

  @Override
  public String toString() {
    return "Match[" + ref + " @" + createdAt.slot() + (isUnspent() ? " unspent" : " spent") + "]";
  }

  /**
   * An output's datum reference (Conway TxOut {@code datum_option}). Either a {@code HASH} (the
   * output declared a 32-byte datum hash), an {@code INLINE} datum (the plutus-data CBOR, plus its
   * computed hash), or {@code NONE}. Mirrors Kupo's {@code datum_type}/{@code datum_hash}/{@code
   * datum} triple — for an inline datum Kupo still reports the hash, so we carry both.
   */
  public record DatumRef(Kind kind, byte[] hash, byte[] inline) {

    public enum Kind {
      NONE,
      HASH,
      INLINE
    }

    /** The sentinel for an output with no datum. */
    public static final DatumRef NONE = new DatumRef(Kind.NONE, null, null);

    private static final int HASH_LEN = 32;

    public DatumRef {
      Objects.requireNonNull(kind, "kind");
      switch (kind) {
        case NONE -> {
          if (hash != null || inline != null) {
            throw new IllegalArgumentException("NONE datum must carry no bytes");
          }
        }
        case HASH -> {
          Objects.requireNonNull(hash, "hash");
          if (hash.length != HASH_LEN) {
            throw new IllegalArgumentException("datum hash must be " + HASH_LEN + " bytes");
          }
          if (inline != null) {
            throw new IllegalArgumentException("HASH datum must not carry inline bytes");
          }
        }
        case INLINE -> {
          Objects.requireNonNull(hash, "hash");
          Objects.requireNonNull(inline, "inline");
          if (hash.length != HASH_LEN) {
            throw new IllegalArgumentException("inline datum hash must be " + HASH_LEN + " bytes");
          }
        }
      }
      hash = hash == null ? null : hash.clone();
      inline = inline == null ? null : inline.clone();
    }

    public static DatumRef ofHash(byte[] hash) {
      return new DatumRef(Kind.HASH, hash, null);
    }

    public static DatumRef ofInline(byte[] hash, byte[] inline) {
      return new DatumRef(Kind.INLINE, hash, inline);
    }

    /**
     * The datum hash (present for HASH and INLINE; {@code null} for NONE). <b>Returns a copy.</b>
     */
    @Override
    public byte[] hash() {
      return hash == null ? null : hash.clone();
    }

    /** The inline plutus-data CBOR (only for INLINE; else {@code null}). <b>Returns a copy.</b> */
    @Override
    public byte[] inline() {
      return inline == null ? null : inline.clone();
    }

    public boolean hasHash() {
      return hash != null;
    }

    public boolean hasInline() {
      return inline != null;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof DatumRef d
          && kind == d.kind
          && Arrays.equals(hash, d.hash)
          && Arrays.equals(inline, d.inline);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * kind.hashCode() + Arrays.hashCode(hash)) + Arrays.hashCode(inline);
    }
  }

  /**
   * The consumption of an output: the point (slot + block hash) at which the spending block landed,
   * the spending transaction id, the input index within that transaction, and the optional redeemer
   * (present only for a Plutus-script spend). Mirrors Kupo's {@code spent_at}.
   */
  public record Spend(IndexPoint point, byte[] spendingTxId, long inputIndex, byte[] redeemer) {

    public Spend {
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(spendingTxId, "spendingTxId");
      if (spendingTxId.length != OutputRef.TXID_LEN) {
        throw new IllegalArgumentException("spendingTxId must be " + OutputRef.TXID_LEN + " bytes");
      }
      if (inputIndex < 0) {
        throw new IllegalArgumentException("inputIndex must be non-negative: " + inputIndex);
      }
      spendingTxId = spendingTxId.clone();
      redeemer = redeemer == null ? null : redeemer.clone();
    }

    /** The spending transaction id. Returns a copy. */
    @Override
    public byte[] spendingTxId() {
      return spendingTxId.clone();
    }

    /** The redeemer CBOR if a Plutus-script spend, else {@code null}. <b>Returns a copy.</b> */
    @Override
    public byte[] redeemer() {
      return redeemer == null ? null : redeemer.clone();
    }

    public boolean hasRedeemer() {
      return redeemer != null;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Spend s
          && point.equals(s.point)
          && inputIndex == s.inputIndex
          && Arrays.equals(spendingTxId, s.spendingTxId)
          && Arrays.equals(redeemer, s.redeemer);
    }

    @Override
    public int hashCode() {
      int h = point.hashCode();
      h = 31 * h + Long.hashCode(inputIndex);
      h = 31 * h + Arrays.hashCode(spendingTxId);
      h = 31 * h + Arrays.hashCode(redeemer);
      return h;
    }
  }
}
