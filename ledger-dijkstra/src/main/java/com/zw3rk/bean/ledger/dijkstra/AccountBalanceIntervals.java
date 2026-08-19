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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The decoded Dijkstra {@code account_balance_intervals} (transaction_body key 26) — a per-account
 * bound on the account's <em>resulting</em> balance. Per the pinned CDDL (@ {@link
 * PinnedCddl#COMMIT}):
 *
 * <pre>
 *   account_balance_intervals = {+ credential =&gt; account_balance_interval}
 *   account_balance_interval =
 *     [  inclusive_lower_bound : coin, exclusive_upper_bound : coin/ nil
 *     // inclusive_lower_bound : coin/ nil, exclusive_upper_bound : coin
 *     ]
 *   credential = [0, addr_keyhash] / [1, script_hash]
 * </pre>
 *
 * <p>Each interval is a 2-element array {@code [lower, upper]} where each bound is a {@code coin}
 * or {@code nil}, and — per the upstream {@code DecCBOR} ({@code Dijkstra/Scripts.hs}: {@code "Both
 * interval bounds cannot be nil."}) — at least one bound must be present. The lower bound is
 * <em>inclusive</em>, the upper bound <em>exclusive</em> ({@code [lower, upper)}).
 *
 * <h2>Phase-1 semantics — grounded in cardano-ledger @ {@link PinnedCddl#COMMIT}</h2>
 *
 * The balance-bound itself is <b>state-dependent and not yet enforced even by the reference
 * ledger</b>: {@code account_balance_intervals} appears in <em>no</em> UTXO / SubUtxo / Utxos rule
 * at the pinned commit — its only consumer is {@code guardDijkstraFeaturesForPlutusV1toV3} ({@code
 * Dijkstra/TxInfo.hs}), which merely forbids a non-empty intervals map under a PlutusV1-V3 script
 * context ({@code AccountBalanceIntervalsNotSupported}). There is no {@code TransitionRule} that
 * compares an account's resulting balance against {@code [lower, upper)}. bean therefore enforces
 * only the <b>structural</b> validity (well-formed 2-element interval, both-bounds-not-nil — this
 * {@code decode}), and <b>defers the balance-bound check</b>: it would require the account /
 * reward-state bean does not track, and the reference ledger has not yet wired it. See {@link
 * DijkstraLedgerValidator}.
 *
 * <p>This record preserves wire order in a list of {@link Entry}.
 */
public record AccountBalanceIntervals(List<Entry> entries) {

  /** One {@code credential =&gt; account_balance_interval} entry. */
  public record Entry(Credential credential, Interval interval) {}

  /**
   * A decoded {@code account_balance_interval}: an inclusive lower bound and/or an exclusive upper
   * bound on an account's resulting balance, at least one present. The bounds are {@link
   * OptionalLong} ({@code coin} is an unsigned uint; bean stores it as a {@code long}, sufficient
   * for any on-chain coin total).
   */
  public record Interval(OptionalLong inclusiveLowerBound, OptionalLong exclusiveUpperBound) {

    /** A well-formed interval has at least one bound present (mirrors the upstream DecCBOR). */
    public Interval {
      if (inclusiveLowerBound.isEmpty() && exclusiveUpperBound.isEmpty()) {
        throw new IllegalStateException("account_balance_interval bounds cannot both be nil");
      }
    }

    /**
     * Whether a candidate resulting account balance satisfies this interval — {@code lower <=
     * balance < upper} for the present bounds. Provided for completeness so a future increment that
     * tracks account state can enforce the bound; it is <em>not</em> called by the current
     * validator (the balance-bound check is deferred — see the class Javadoc).
     */
    public boolean contains(long balance) {
      if (inclusiveLowerBound.isPresent() && balance < inclusiveLowerBound.getAsLong()) {
        return false;
      }
      return exclusiveUpperBound.isEmpty() || balance < exclusiveUpperBound.getAsLong();
    }
  }

  /** Defensive copy so the entry list cannot be mutated after construction. */
  public AccountBalanceIntervals {
    entries = List.copyOf(entries);
  }

  /**
   * Decode the raw {@code account_balance_intervals} value CBOR (the bytes {@link
   * DijkstraTransaction#accountBalanceIntervals()} preserves) into the typed form. The value is a
   * non-empty map from a {@code credential} ({@code [type, hash]}) to an {@code
   * account_balance_interval} ({@code [lower/nil, upper/nil]}, not both nil). An empty map is
   * rejected (the CDDL {@code {+ ...}}); a malformed interval throws; a malformed {@code credential}
   * key throws ({@link DijkstraCredentials} enforces its arity and type tag); and the raw item must
   * be consumed in full.
   *
   * <p>A <b>repeated</b> {@code credential} key is rejected, matching key 25 ({@link DirectDeposits})
   * and the top-level body key rule. Upstream this field is a {@code Map} (cardano-ledger {@link
   * PinnedCddl#COMMIT}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs}:654-658 —
   * {@code newtype AccountBalanceIntervals … Map.Map AccountId (AccountBalanceInterval era) …
   * deriving newtype (… DecCBOR)}), and {@code DecCBOR (Map k v)} is {@code decodeMap}, which at
   * decoder version ≥ 9 is {@code decodeMapLikeEnforceNoDuplicates} — a duplicate key is a decode
   * FAILURE, not last-wins (cardano-ledger-binary {@code Decoding/Decoder.hs}:784-799). Dijkstra
   * decodes at version 12, so accepting one would leave bean deciding a body the network never
   * admits, with the surviving entry's interval check applied to a body the node discarded.
   */
  public static AccountBalanceIntervals decode(byte[] rawIntervals) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawIntervals));
    long n = r.readMapHeader();
    boolean indef = n < 0;
    List<Entry> entries = new ArrayList<>();
    Set<Credential> seen = new HashSet<>();
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      Credential credential = DijkstraCredentials.decode(r);
      if (!seen.add(credential)) {
        throw new IllegalStateException(
            "duplicate credential key in account_balance_intervals (body key 26)");
      }
      entries.add(new Entry(credential, decodeInterval(r)));
    }
    if (entries.isEmpty()) {
      throw new IllegalStateException(
          "account_balance_intervals (body key 26) must be a non-empty map");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException(
          "trailing bytes after account_balance_intervals (body key 26)");
    }
    return new AccountBalanceIntervals(entries);
  }

  /** account_balance_interval = [inclusive_lower_bound/nil, exclusive_upper_bound/nil]. */
  private static Interval decodeInterval(CborReader r) {
    long len = r.readArrayHeader();
    if (len != 2) {
      throw new IllegalStateException(
          "account_balance_interval must be a 2-element [lower, upper], got " + len);
    }
    OptionalLong lower = readCoinOrNil(r);
    OptionalLong upper = readCoinOrNil(r);
    return new Interval(lower, upper); // the compact ctor rejects a both-nil interval
  }

  /** A coin (uint) or nil. Major type 7 (simple/null) at the cursor means the bound is omitted. */
  private static OptionalLong readCoinOrNil(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return OptionalLong.empty();
    }
    return OptionalLong.of(r.readUInt());
  }
}
