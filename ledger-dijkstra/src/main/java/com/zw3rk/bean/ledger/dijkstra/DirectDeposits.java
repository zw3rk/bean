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
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * The decoded Dijkstra {@code direct_deposits} (transaction_body key 25) — a new Dijkstra field
 * that pays a coin amount directly into one or more reward accounts. Per the pinned CDDL (@ {@link
 * PinnedCddl#COMMIT}):
 *
 * <pre>
 *   direct_deposits = {+ reward_account =&gt; coin}
 *   reward_account  = bytes   ; a 29-byte account address: header byte ‖ 28-byte credential
 * </pre>
 *
 * <p>The wire is a <em>non-empty</em> map from {@code reward_account} (the 29-byte account address,
 * whose header byte's low nibble is the network id) to {@code coin}. This record preserves wire
 * order in a list of {@link Entry} (a CBOR map is not order-significant for semantics, but keeping
 * order makes a re-emission / hash byte-faithful and the validation deterministic).
 *
 * <h2>Phase-1 semantics — grounded in cardano-ledger @ {@link PinnedCddl#COMMIT}</h2>
 *
 * <ul>
 *   <li><b>NOT a value-conservation term.</b> Unlike a certificate deposit, {@code direct_deposits}
 *       does <em>not</em> enter the UTXO value-conservation equality: none of {@code
 *       getConsumedDijkstraValue} / {@code dijkstraProducedValue} / {@code
 *       dijkstraSubTxProducedValue} / {@code getProducedDijkstraValue} (Dijkstra {@code UTxO.hs})
 *       reference {@code directDepositsTxBodyL}, and {@code dijkstraTotalDepositsTxBody} (Dijkstra
 *       {@code TxBody.hs}) sums only certificate + proposal deposits. The deposited coin is applied
 *       to <em>account state</em> by the post-UTXO state update, not balanced against the tx value.
 *   <li><b>Network-id check (the only phase-1 UTXO-rule check).</b> {@code
 *       validateWrongNetworkInDirectDeposit} (Dijkstra {@code Rules/Utxo.hs}) rejects the tx when
 *       any reward-account key is on the wrong network ({@code aaNetworkId a /= netId}) — exactly
 *       the check {@link com.zw3rk.bean.ledger.conway.LedgerValidator} already applies to
 *       withdrawal reward accounts. {@link #wrongNetworkAccounts(int)} surfaces the offenders.
 * </ul>
 *
 * <p>The accessor of each entry's {@code rewardAccount()} returns the internal array; callers must
 * treat it as read-only.
 */
public record DirectDeposits(List<Entry> entries) {

  private static final HexFormat HEX = HexFormat.of();

  /** Header byte plus 28-byte credential hash. */
  private static final int ACCOUNT_ADDRESS_BYTES = 29;

  /**
   * One {@code reward_account =&gt; coin} entry. The 29-byte account address ‖ a non-negative coin.
   */
  public record Entry(byte[] rewardAccount, long coin) {

    /** Defensive copy of the reward-account bytes. */
    public Entry {
      rewardAccount = rewardAccount.clone();
    }

    /**
     * The network id carried in the reward account's header-byte low nibble (0 testnet, 1 mainnet),
     * or {@code -1} when the account is empty. Mirrors cardano-ledger {@code aaNetworkId} and the
     * Conway withdrawal/proposal reward-account network check ({@code account[0] & 0x0F}).
     */
    public int networkId() {
      return rewardAccount.length == 0 ? -1 : (rewardAccount[0] & 0x0F);
    }
  }

  /** Defensive copy so the entry list cannot be mutated after construction. */
  public DirectDeposits {
    entries = List.copyOf(entries);
  }

  /**
   * The reward accounts whose network id differs from {@code expectedNetworkId} — the offenders of
   * the Dijkstra {@code WrongNetworkInDirectDeposit} check. Empty when every account is on the
   * expected network (or when {@code expectedNetworkId < 0}, i.e. the network check is disabled).
   */
  public List<byte[]> wrongNetworkAccounts(int expectedNetworkId) {
    List<byte[]> wrong = new ArrayList<>();
    if (expectedNetworkId < 0) {
      return wrong;
    }
    for (Entry e : entries) {
      int net = e.networkId();
      if (net >= 0 && net != expectedNetworkId) {
        wrong.add(e.rewardAccount());
      }
    }
    return wrong;
  }

  /**
   * Require {@code account} to be a well-formed account address, as upstream's {@code
   * fromCborAccountAddress} does for every {@code DirectDeposits} key ({@code
   * Cardano/Ledger/Address.hs:913-916} calling {@code decodeAccountAddressT} at {@code :942-953},
   * identical in cardano-ledger-conway-1.22.1.0): exactly a header byte {@code 0b111x000y} ({@code
   * headerIsAccountAddress}, {@code :930-932}) followed by a 28-byte hash, nothing left over.
   */
  private static void requireAccountAddress(byte[] account) {
    if (account.length != ACCOUNT_ADDRESS_BYTES) {
      throw new IllegalStateException(
          "direct_deposits (body key 25) reward_account must be "
              + ACCOUNT_ADDRESS_BYTES
              + " bytes, was "
              + account.length);
    }
    if ((account[0] & 0xEE) != 0xE0) {
      throw new IllegalStateException(
          "invalid account-address header in direct_deposits (body key 25): 0x"
              + HEX.toHexDigits(account[0]));
    }
  }

  /**
   * Decode the raw {@code direct_deposits} value CBOR (the bytes {@link
   * DijkstraTransaction#directDeposits()} preserves) into the typed form. The value is a map from a
   * {@code reward_account} byte string to a {@code coin} uint. The map is non-empty on the wire
   * (the CDDL {@code {+ ...}}); an empty one is rejected so a malformed body cannot slip through as
   * "no direct deposits". A <b>repeated</b> {@code reward_account} key is rejected too — a CBOR map
   * key is unique, upstream's {@code Map} {@code DecCBOR} drops a duplicate-keyed map at decode
   * (decoder version ≥ 9), and accepting one would leave bean deciding a body the network never
   * admits (with two entries whose network checks and later account-state debits both apply).
   * Finally the raw item must be consumed in full.
   */
  public static DirectDeposits decode(byte[] rawDirectDeposits) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawDirectDeposits));
    long n = r.readMapHeader();
    boolean indef = n < 0;
    List<Entry> entries = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      byte[] rewardAccount = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      requireAccountAddress(rewardAccount);
      if (!seen.add(HEX.formatHex(rewardAccount))) {
        throw new IllegalStateException(
            "duplicate reward_account key in direct_deposits (body key 25)");
      }
      long coin = r.readUInt();
      entries.add(new Entry(rewardAccount, coin));
    }
    if (entries.isEmpty()) {
      throw new IllegalStateException("direct_deposits (body key 25) must be a non-empty map");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after direct_deposits (body key 25)");
    }
    return new DirectDeposits(entries);
  }
}
