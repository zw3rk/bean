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
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The decoded Dijkstra {@code account_balance_intervals} (transaction_body key 26, and — from
 * {@code prototype-2026w36} — {@code starting_account_balance_intervals}, key 27): a per-account
 * bound on the account's <em>resulting</em> balance.
 *
 * <h2>The grammar moved between the two Leios prototype generations</h2>
 *
 * <pre>
 *   w35  account_balance_intervals = {+ credential =&gt; account_balance_interval}
 *        account_balance_interval  =
 *          [  inclusive_lower_bound : coin, exclusive_upper_bound : coin/ nil
 *          // inclusive_lower_bound : coin/ nil, exclusive_upper_bound : coin ]
 *
 *   w36  account_balance_intervals = {+ reward_account =&gt; account_balance_interval}
 *        account_balance_interval  =
 *            [inclusive_lower_bound : coin, exclusive_upper_bound : coin/ nil]
 *          / [inclusive_lower_bound : coin/ nil, exclusive_upper_bound : coin]
 *          / coin
 * </pre>
 *
 * (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl:840-846}; the fourth constructor {@code
 * AccountBalanceExact} and its {@code TypeUInt} decode arm are {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:654-680}. The key type is upstream's
 * {@code Map AccountAddress}, {@code Scripts.hs:699-703}.)
 *
 * <p>Both deltas ARE self-describing on the wire — a {@code credential} is a 2-element array where
 * a {@code reward_account} is a byte string, and the {@code coin} arm is a uint where the bounded
 * arms are arrays — so this decoder reads what is actually there. It then checks that against the
 * generation and <b>refuses a mismatch</b> rather than silently accepting a shape the network of
 * the day would reject: belt and braces, since accepting one is an accept-what-the-node-rejects
 * hazard and the tx id is over the original bytes either way.
 *
 * <h2>Phase-1 semantics — grounded in cardano-ledger</h2>
 *
 * The balance-bound itself has <b>no consumer in the reference ledger</b> at the pinned commit:
 * {@code account_balance_intervals} appears in <em>no</em> UTXO / SubUtxo / Utxos rule — its only
 * consumer is {@code guardDijkstraFeaturesForPlutusV1toV3} ({@code Dijkstra/TxInfo.hs}), which
 * merely forbids a non-empty intervals map under a PlutusV1-V3 script context ({@code
 * AccountBalanceIntervalsNotSupported}). Bean nevertheless enforces the bound (PLT5-9): an interval
 * the transaction declares but its own balances violate is an accept-what-upstream-rejects hazard
 * the moment any downstream consumer trusts the declaration. The bound is judged wherever the
 * account state is wired (a pass overlay or an explicit reward view), and skipped where no account
 * state is wired at all — bare structural unit tests stay untouched. See {@link
 * DijkstraLedgerValidator}.
 *
 * <p>This record preserves wire order in a list of {@link Entry}.
 */
public record AccountBalanceIntervals(List<Entry> entries) {

  /**
   * The account an interval binds. w35 names it by {@code credential} (a 2-element {@code [type,
   * hash]} array); w36 names it by {@code reward_account} (the 29-byte account address, header byte
   * ‖ 28-byte credential) — upstream's {@code AccountAddress}, the same key type {@code
   * direct_deposits} already uses.
   */
  public sealed interface Account permits CredentialKey, RewardAccountKey {}

  /** A {@code prototype-2026w35} {@code credential} key. */
  public record CredentialKey(Credential credential) implements Account {}

  /**
   * A {@code prototype-2026w36} {@code reward_account} key. WARNING: the accessor returns the
   * internal array; treat it as read-only.
   */
  public record RewardAccountKey(byte[] address) implements Account {

    public RewardAccountKey {
      address = address.clone();
    }

    /**
     * The network id in the account's header-byte low nibble (0 testnet, 1 mainnet), or {@code -1}
     * when the address is empty — mirrors cardano-ledger {@code aaNetworkId}.
     */
    public int networkId() {
      return DirectDeposits.rewardAccountNetworkId(address);
    }
  }

  /** One {@code account =&gt; account_balance_interval} entry, in wire order. */
  public record Entry(Account account, Interval interval) {}

  /**
   * A decoded {@code account_balance_interval} — upstream's four-constructor {@code
   * AccountBalanceInterval}:
   *
   * <ul>
   *   <li>{@code AccountBalanceLowerBound} — an inclusive lower bound only;
   *   <li>{@code AccountBalanceUpperBound} — an exclusive upper bound only;
   *   <li>{@code AccountBalanceBothBounds} — both;
   *   <li>{@code AccountBalanceExact} (w36 only) — the balance must equal one {@code coin}.
   * </ul>
   *
   * The three bounded forms carry their bounds in {@code inclusiveLowerBound} / {@code
   * exclusiveUpperBound} with {@code exactBalance} empty; the exact form carries only {@code
   * exactBalance}. Exactly one of those two groups is populated — a both-nil bounded interval is
   * upstream's {@code "Both interval bounds cannot be nil."} rejection. ({@code coin} is an
   * unsigned uint; bean stores it as a {@code long}, sufficient for any on-chain coin total.)
   */
  public record Interval(
      OptionalLong inclusiveLowerBound,
      OptionalLong exclusiveUpperBound,
      OptionalLong exactBalance) {

    public Interval {
      boolean bounded = inclusiveLowerBound.isPresent() || exclusiveUpperBound.isPresent();
      if (exactBalance.isPresent() && bounded) {
        throw new IllegalStateException(
            "an exact account_balance_interval carries no lower/upper bound");
      }
      if (!exactBalance.isPresent() && !bounded) {
        throw new IllegalStateException("account_balance_interval bounds cannot both be nil");
      }
    }

    /** {@code AccountBalanceLowerBound} / {@code UpperBound} / {@code BothBounds}. */
    public static Interval bounded(OptionalLong lower, OptionalLong upper) {
      return new Interval(lower, upper, OptionalLong.empty());
    }

    /** {@code AccountBalanceExact} — the w36-only bare-{@code coin} arm. */
    public static Interval exact(long coin) {
      return new Interval(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.of(coin));
    }

    /**
     * Whether a candidate resulting account balance satisfies this interval — {@code lower <=
     * balance < upper} for the present bounds, or {@code balance == coin} for the exact form.
     * Balances and bounds are unsigned 64-bit magnitudes held in signed {@code long}s, so every
     * comparison is unsigned (PLT5-9): a signed check would accept a small balance against a lower
     * bound ≥ 2^63 and reject a huge balance against a small exclusive upper bound.
     */
    public boolean contains(long balance) {
      if (exactBalance.isPresent()) {
        return balance == exactBalance.getAsLong();
      }
      if (inclusiveLowerBound.isPresent()
          && Long.compareUnsigned(balance, inclusiveLowerBound.getAsLong()) < 0) {
        return false;
      }
      return exclusiveUpperBound.isEmpty()
          || Long.compareUnsigned(balance, exclusiveUpperBound.getAsLong()) < 0;
    }
  }

  /** Defensive copy so the entry list cannot be mutated after construction. */
  public AccountBalanceIntervals {
    entries = List.copyOf(entries);
  }

  /**
   * The reward accounts whose network id differs from {@code expectedNetworkId} — the offenders of
   * {@code WrongNetworkInAccountBalanceIntervals} / {@code
   * WrongNetworkInStartingAccountBalanceIntervals} ({@code aaNetworkId acct /= network},
   * cardano-ledger {@code d93c6546}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/
   * Entities.hs:471}). Empty when {@code expectedNetworkId < 0} (the network check is off), and for
   * a {@code prototype-2026w35} map, whose {@link CredentialKey} names no network.
   */
  public List<byte[]> wrongNetworkAccounts(int expectedNetworkId) {
    List<byte[]> wrong = new ArrayList<>();
    if (expectedNetworkId < 0) {
      return wrong;
    }
    for (Entry e : entries) {
      if (e.account() instanceof RewardAccountKey key
          && key.networkId() >= 0
          && key.networkId() != expectedNetworkId) {
        wrong.add(key.address());
      }
    }
    return wrong;
  }

  /**
   * Decode under the {@linkplain LeiosPrototype#active() armed} prototype generation. Prefer {@link
   * #decode(byte[], LeiosPrototype)} where the caller already holds the generation the body was
   * decoded under, so a decoded view can never disagree with its decode.
   */
  public static AccountBalanceIntervals decode(byte[] rawIntervals) {
    return decode(rawIntervals, LeiosPrototype.active());
  }

  /**
   * Decode the raw {@code account_balance_intervals} value CBOR (the bytes {@link
   * DijkstraTransaction#accountBalanceIntervals()} preserves) into the typed form, under {@code
   * prototype}'s grammar. An empty map is rejected (the CDDL {@code {+ ...}}); a malformed interval
   * throws; a key of the other generation's type throws; and the raw item must be consumed in full.
   *
   * <p>A <b>repeated</b> key is rejected, matching key 25 ({@link DirectDeposits}) and the
   * top-level body key rule. Upstream this field is a {@code Map} (cardano-ledger {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:699-703} — {@code newtype
   * AccountBalanceIntervals … Map.Map AccountAddress (AccountBalanceInterval era) … deriving
   * newtype (… DecCBOR)}), and {@code DecCBOR (Map k v)} is {@code decodeMap}, which at decoder
   * version ≥ 9 is {@code decodeMapLikeEnforceNoDuplicates} — a duplicate key is a decode FAILURE,
   * not last-wins (cardano-ledger-binary {@code Decoding/Decoder.hs}). Dijkstra decodes at version
   * 12, so accepting one would leave bean deciding a body the network never admits.
   */
  public static AccountBalanceIntervals decode(byte[] rawIntervals, LeiosPrototype prototype) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawIntervals));
    long n = r.readMapHeader();
    boolean indef = n < 0;
    List<Entry> entries = new ArrayList<>();
    Set<Object> seen = new HashSet<>();
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      Account account = decodeAccount(r, prototype);
      if (!seen.add(accountKey(account))) {
        throw new IllegalStateException(
            "duplicate account key in account_balance_intervals (body key 26/27)");
      }
      entries.add(new Entry(account, decodeInterval(r, prototype)));
    }
    if (entries.isEmpty()) {
      throw new IllegalStateException(
          "account_balance_intervals (body key 26/27) must be a non-empty map");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException(
          "trailing bytes after account_balance_intervals (body key 26/27)");
    }
    return new AccountBalanceIntervals(entries);
  }

  /**
   * The map key. The two generations spell it differently and the two spellings are distinguishable
   * on the wire (array vs byte string), so read what is there and then insist it is what this
   * generation permits — a mismatch is a body the network of the day rejects.
   */
  private static Account decodeAccount(CborReader r, LeiosPrototype prototype) {
    boolean rewardAccountOnTheWire = r.peekMajorType() == 2; // byte string
    if (prototype.atLeast(LeiosPrototype.W42)) {
      if (!rewardAccountOnTheWire) {
        throw new IllegalStateException(
            "account_balance_intervals is keyed by reward_account under prototype-2026w36, but the"
                + " key is CBOR major type "
                + r.peekMajorType()
                + " (a credential is the prototype-2026w35 spelling)");
      }
      byte[] address = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      // AccountAddress = header byte + 28-byte hash, nothing more (Address.hs
      // decodeAccountAddressT).
      if (address.length != DirectDeposits.REWARD_ACCOUNT_LEN) {
        throw new IllegalStateException(
            "account_balance_intervals reward_account key must be 29 bytes, got " + address.length);
      }
      // headerIsAccountAddress: h .&. 0b11101110 == 0b11100000, i.e. E0/E1/F0/F1.
      if ((address[0] & DirectDeposits.REWARD_HEADER_MASK) != DirectDeposits.REWARD_HEADER_BITS) {
        throw new IllegalStateException(
            "account_balance_intervals reward_account key has a non-account header byte 0x"
                + Integer.toHexString(address[0] & 0xFF));
      }
      return new RewardAccountKey(address);
    }
    if (rewardAccountOnTheWire) {
      throw new IllegalStateException(
          "account_balance_intervals is keyed by credential under prototype-2026w35, but the key is"
              + " a byte string (reward_account is the prototype-2026w36 spelling)");
    }
    return new CredentialKey(DijkstraCredentials.decode(r));
  }

  /**
   * The duplicate-key identity of an account: the credential itself for a {@link CredentialKey} (a
   * record with content equality), and a {@link ByteBuffer} view of the address for a {@link
   * RewardAccountKey} — content equality without formatting hex per key.
   */
  private static Object accountKey(Account account) {
    return switch (account) {
      case CredentialKey c -> c.credential();
      case RewardAccountKey a -> ByteBuffer.wrap(a.address());
    };
  }

  /**
   * {@code account_balance_interval}: the two bounded arms, plus w36's bare {@code coin}. Upstream
   * dispatches on the token type ({@code peekTokenType >>= TypeUInt/TypeUInt64 -> exact}), which is
   * what the major-type peek reproduces.
   */
  private static Interval decodeInterval(CborReader r, LeiosPrototype prototype) {
    if (r.peekMajorType() == 0) { // an unsigned integer — the exact arm
      long coin = r.readUInt();
      if (!prototype.atLeast(LeiosPrototype.W42)) {
        throw new IllegalStateException(
            "a bare-coin account_balance_interval is a prototype-2026w36 arm; under"
                + " prototype-2026w35 the interval must be a 2-element [lower, upper]");
      }
      return Interval.exact(coin);
    }
    // decodeRecordNamed "AccountBalanceInterval" (const 2) (Dijkstra/Scripts.hs:668-680, d93c6546),
    // either spelling.
    long len = r.readArrayHeader();
    if (len >= 0 && len != 2) {
      throw new IllegalStateException(
          "account_balance_interval must be a 2-element [lower, upper], got " + len);
    }
    OptionalLong lower = readCoinOrNil(r);
    OptionalLong upper = readCoinOrNil(r);
    if (len < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException(
          "an indefinite account_balance_interval carries more than [lower, upper]");
    }
    return Interval.bounded(lower, upper); // the compact ctor rejects a both-nil interval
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
