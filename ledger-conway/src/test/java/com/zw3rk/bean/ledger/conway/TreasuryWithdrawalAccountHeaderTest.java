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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A treasury withdrawal pays an account address: a header of {@code e0}, {@code e1}, {@code f0} or
 * {@code f1}, then a 28-byte credential.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: the withdrawals of {@code
 * TreasuryWithdrawals} are a {@code Map AccountAddress Coin} ({@code Procedures.hs:879-883} in
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance}, read at {@code Procedures.hs:941}
 * and, from decoder version 12, {@code Procedures.hs:958-961}). The {@code DecCBOR} of an {@code
 * AccountAddress} is {@code fromCborAccountAddress} ({@code Address.hs:387-388}, {@code
 * Address.hs:913-916} in {@code libs/cardano-ledger-core/src/Cardano/Ledger}): a byte string given
 * to {@code decodeAccountAddressT} ({@code Address.hs:938-955}), which fails with {@code Invalid
 * header for the account address} unless {@code headerIsAccountAddress} holds ({@code
 * Address.hs:946-948}), that is {@code header .&. 0b11101110 == 0b11100000} ({@code
 * Address.hs:930-932}). Bit 4 is the kind of the credential and bit 0 the network ({@code
 * Address.hs:934-936}, {@code Address.hs:557-558}); every other bit is fixed. The decoder has no
 * arm by version.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Procedures.hs:809-813}, {@code
 * Procedures.hs:864}; {@code Address.hs:387-388}, {@code Address.hs:906-909}, {@code
 * Address.hs:931-948}, {@code Address.hs:939-941}, {@code Address.hs:923-925}, {@code
 * Address.hs:927-929}, {@code Address.hs:550-551}. Conway and Dijkstra both refuse the transaction,
 * and a block that carries it. Hand-built.
 */
final class TreasuryWithdrawalAccountHeaderTest {

  private static final String RULE = "Ledger/Address.hs:930-932, :946-948 (headerIsAccountAddress)";

  /** The 29 bytes of an address: {@code header}, then a 28-byte credential. */
  private static byte[] address(int header) {
    return cat(new byte[] {(byte) header}, filled(28, 0x2a));
  }

  /** A body with one proposal {@code [2, {account => 1}, null]}. */
  private static TailFieldFixtures.Case withdrawalTo(int header) {
    return new TailFieldFixtures.Case(
        String.format("treasury withdrawal to an address of header %02x", header),
        RULE,
        proposal(cat(hex("8302a1"), bstr(address(header)), hex("01f6")), GOOD_ANCHOR),
        hex("a0"));
  }

  /** {@code headerIsAccountAddress}: {@code e0}, {@code e1}, {@code f0} and {@code f1}. */
  private static boolean isAccountHeader(int header) {
    return (header & 0b1110_1110) == 0b1110_0000;
  }

  /**
   * The wire decoder refuses the transaction in both eras and the block decoder the block, each for
   * the header.
   */
  private static void assertRefused(TailFieldFixtures.Case c) {
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertHeader(
          assertThrows(
              TxFieldRefused.class,
              () -> ConwayTx.decodeTransaction(txOf(c), major),
              c.name() + " on the wire at major " + major),
          c.name());
    }
    assertHeader(
        assertThrows(
            TxFieldRefused.class,
            () -> ConwayBlockBody.decode(segments(c)),
            c.name() + " in a block: the block is refused, the transaction is not contained"),
        c.name());
  }

  private static void assertHeader(TxFieldRefused refusal, String name) {
    assertTrue(
        refusal.getMessage().contains("must be an account address"),
        name + ": refused for the header, was: " + refusal.getMessage());
  }

  /** The transaction decodes in both eras and in a block, and the account is kept as written. */
  private static void assertKept(int header) {
    TailFieldFixtures.Case c = withdrawalTo(header);
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      GovAction.TreasuryWithdrawals action =
          (GovAction.TreasuryWithdrawals)
              ConwayTx.decodeTransaction(txOf(c), major)
                  .body()
                  .governance()
                  .proposals()
                  .get(0)
                  .action();
      assertEquals(1, action.rewardAccounts().size(), c.name() + " at major " + major);
      assertArrayEquals(
          address(header), action.rewardAccounts().get(0), c.name() + " at major " + major);
      assertEquals(List.of(1L), action.coins(), c.name() + " at major " + major);
    }
    assertBlockDecoded(c);
  }

  /** An enterprise address is 29 bytes too, and its low nibble is a network id like any other. */
  @Test
  void anEnterpriseAddressIsRefused() {
    assertRefused(withdrawalTo(0x61)); // a payment key hash, mainnet
    assertRefused(withdrawalTo(0x60)); // a payment key hash, testnet
    assertRefused(withdrawalTo(0x71)); // a payment script hash, mainnet
    assertRefused(withdrawalTo(0x70)); // a payment script hash, testnet
  }

  /** Every header but the four of an account address, each a 29-byte key. */
  @Test
  void everyHeaderThatIsNotAnAccountAddressIsRefused() {
    for (int header = 0; header <= 0xFF; header++) {
      if (!isAccountHeader(header)) {
        assertRefused(withdrawalTo(header));
      }
    }
  }

  /** The valid neighbours: a key or a script credential, on either network. */
  @Test
  void theFourAccountAddressHeadersAreKept() {
    assertKept(0xE0); // a staking key hash, testnet
    assertKept(0xE1); // a staking key hash, mainnet
    assertKept(0xF0); // a staking script hash, testnet
    assertKept(0xF1); // a staking script hash, mainnet
  }

  /**
   * The re-readers of an admitted or stored body (the folds, the archive, the snapshot) are not
   * gated: they read the account as it stands, as before.
   */
  @Test
  void theArchiveReadersStillReadAnyAddressOf29Bytes() {
    byte[] body = withdrawalTo(0x61).body();
    Governance.TxGovernance gov = assertDoesNotThrow(() -> Governance.fromTxBody(body));
    assertArrayEquals(
        address(0x61),
        ((GovAction.TreasuryWithdrawals) gov.proposals().get(0).action()).rewardAccounts().get(0));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
  }
}
