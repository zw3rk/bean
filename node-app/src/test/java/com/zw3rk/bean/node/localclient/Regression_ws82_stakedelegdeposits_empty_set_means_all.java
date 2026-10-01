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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS82(c) — {@code GetStakeDelegDeposits} (tag 22): an EMPTY queried credential set must answer
 * every currently-registered credential's deposit, not the empty map. Primary source: cardano-
 * ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query/Account.hs:20-34} ({@code
 * queryAccountsDeposits}): {@code selected | Set.null creds = accountsMap | otherwise = accountsMap
 * `Map.restrictKeys` creds} — "Empty Set returns all registered credentials" (line 23). {@code
 * ouroboros-consensus 0ce94ef21
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query.hs:452-453}
 * dispatches {@code GetStakeDelegDeposits} to exactly this function, unchanged.
 *
 * <p>{@link SnapshotNodeQueryState#stakeDelegDepositsCbor} instead iterates only the queried set,
 * so an empty query answers the empty map — the one case {@link
 * SnapshotNodeQueryState#voteDelegateesCbor} (the sibling query backed by the SAME upstream "empty
 * ⇒ all" pattern, {@code queryDRepDelegatees}, same file, lines 36-48) already gets right. {@code
 * SnapshotNodeQueryStateStakingTest.depositsEmptyForEmptyCredSet} pins the current (wrong)
 * behaviour — an existing test the owner must approve changing; not edited here.
 */
final class Regression_ws82_stakedelegdeposits_empty_set_means_all {

  private static final long KEY_DEPOSIT = 2_000_000L;

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] pparamsWithKeyDeposit() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(i == 5 ? KEY_DEPOSIT : 0); // idx 5 = keyDeposit
    }
    return w.toByteArray();
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static SnapshotNodeQueryState queryState(LedgerState ledger) {
    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithKeyDeposit(), null, stubReader(), true);
    s.bindLedgerState(() -> ledger);
    return s;
  }

  private static byte[] emptyCredSet() {
    return new CborWriter().writeArrayHeader(0).toByteArray();
  }

  private static Map<Credential, Long> decodeDeposits(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    Map<Credential, Long> out = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      boolean script = r.readUInt() == 1;
      byte[] hash = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      Credential c = script ? Credential.scriptHash(hash) : Credential.keyHash(hash);
      out.put(c, r.readUInt());
    }
    return out;
  }

  @Test
  void emptyCredSetServesEveryRegisteredCredsDeposit() {
    long paidDeposit = 400_000L; // != KEY_DEPOSIT, so the two registered creds are distinguishable
    Credential explicit = Credential.keyHash(h28(0xaa)); // paid an explicit, retained deposit
    Credential fallback = Credential.keyHash(h28(0xbb)); // falls back to the keyDeposit pparam
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(explicit, fallback), // both registered
            List.of(),
            List.of(),
            List.of(),
            Map.of(explicit, paidDeposit))); // only `explicit` carries an explicit deposit

    byte[] cbor = queryState(ls).stakeDelegDepositsCbor(emptyCredSet());
    Map<Credential, Long> decoded = decodeDeposits(cbor);
    assertEquals(
        Map.of(explicit, paidDeposit, fallback, KEY_DEPOSIT),
        decoded,
        "an empty queried credential set must answer every registered credential's deposit"
            + " (cardano-ledger queryAccountsDeposits, \"Empty Set returns all registered"
            + " credentials\"), not the empty map");
  }
}
