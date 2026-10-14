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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T9: the return-account registration check does not take bytes that are no account address for a
 * registered account.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:505-508}: {@code isAccountRegistered
 * (refundAddress ^. accountAddressCredentialL) (certDState ^. accountsL) ?!
 * ProposalReturnAccountDoesNotExist refundAddress}. {@code refundAddress} is an {@code
 * AccountAddress}: its decoder ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
 * Address.hs:913-916, :930-932, :938-955}) takes exactly 29 bytes whose header satisfies {@code
 * header .&. 0b11101110 == 0b11100000} ({@code e0}, {@code e1}, {@code f0}, {@code f1}), and bit 4
 * of that header says whether the credential is a script. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same rule and decoder ({@code Rules/Gov.hs:516-519},
 * {@code Address.hs:906-909, :923-925, :931-948}).
 *
 * <p>bean's check took the credential of any 29 bytes from bit 4 of the first byte, so an
 * enterprise address over a registered hash counted as a registered account, and it said nothing at
 * all about an account of another length.
 */
final class Regression_t9_return_account_that_is_no_account_address {

  private static final byte[] HASH = filled(28, 0x33);

  /** Both credentials the 28 bytes of {@link #HASH} can name are registered. */
  private static final CertState BOTH_REGISTERED =
      CertState.EMPTY
          .registerStakeKey(Credential.keyHash(HASH), 2_000_000L)
          .registerStakeKey(Credential.scriptHash(HASH), 2_000_000L);

  /** {@code header ‖ HASH}, cut or padded to {@code length} bytes. */
  private static byte[] account(int header, int length) {
    byte[] account = new byte[length];
    if (length > 0) {
      Arrays.fill(account, (byte) 0x33);
      account[0] = (byte) header;
    }
    return account;
  }

  private static List<GovStateChecks.Divergence> judged(byte[] account, CertState certState) {
    return GovStateChecks.unregisteredReturnAccounts(
        List.of(new ProposalProcedure(1000, account, new GovAction.InfoAction())), certState);
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) 29 bytes over a registered hash, but no account address: not a registered account. */
  @Test
  void twentyNineBytesThatAreNoAccountAddressAreNotARegisteredAccount() {
    for (int header :
        new int[] {
          0x61, // enterprise, key
          0x71, // enterprise, script
          0x01, // base, key/key
          0x41, // pointer
          0xE3, // an unused header bit set
          0xF9, // another, on a script account
          0x82 // Byron
        }) {
      List<GovStateChecks.Divergence> found = judged(account(header, 29), BOTH_REGISTERED);
      assertEquals(1, found.size(), "header " + Integer.toHexString(header));
      assertEquals("ProposalReturnAccountDoesNotExist", found.get(0).rule());
    }
  }

  /** (−) An account of another length names no account at all. */
  @Test
  void anAccountOfAnotherLengthIsNotARegisteredAccount() {
    for (byte[] account :
        List.of(account(0, 0), account(0xE1, 1), account(0xE1, 28), account(0xE1, 30))) {
      List<GovStateChecks.Divergence> found = judged(account, BOTH_REGISTERED);
      assertEquals(1, found.size(), "account " + HexFormat.of().formatHex(account));
      assertEquals("ProposalReturnAccountDoesNotExist", found.get(0).rule());
    }
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) The four account-address headers over a registered credential pass. */
  @Test
  void anAccountAddressOfARegisteredCredentialIsAccepted() {
    for (int header : new int[] {0xE0, 0xE1, 0xF0, 0xF1}) {
      assertTrue(
          judged(account(header, 29), BOTH_REGISTERED).isEmpty(),
          "header " + Integer.toHexString(header));
    }
  }

  /** (+/−) Bit 4 of the header picks the credential: a key account is not the script's. */
  @Test
  void theHeaderSaysWhetherTheCredentialIsAScript() {
    CertState keyOnly = CertState.EMPTY.registerStakeKey(Credential.keyHash(HASH), 2_000_000L);
    assertTrue(judged(account(0xE1, 29), keyOnly).isEmpty());
    assertEquals(1, judged(account(0xF1, 29), keyOnly).size());
    CertState scriptOnly =
        CertState.EMPTY.registerStakeKey(Credential.scriptHash(HASH), 2_000_000L);
    assertTrue(judged(account(0xF0, 29), scriptOnly).isEmpty());
    assertEquals(1, judged(account(0xE0, 29), scriptOnly).size());
  }

  /** (+) An account address of an unregistered credential is flagged once, as before. */
  @Test
  void anAccountAddressOfAnUnregisteredCredentialIsFlagged() {
    List<GovStateChecks.Divergence> found = judged(account(0xE1, 29), CertState.EMPTY);
    assertEquals(1, found.size());
    assertEquals("ProposalReturnAccountDoesNotExist", found.get(0).rule());
  }

  /** (+) Without a certificate state the check stays off, as before. */
  @Test
  void withoutACertificateStateTheCheckIsOff() {
    assertTrue(judged(account(0xE1, 29), null).isEmpty());
    assertTrue(judged(account(0x61, 29), null).isEmpty());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
