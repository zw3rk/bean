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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.GenesisDelegations.Certificate;
import com.zw3rk.bean.ledger.conway.GenesisDelegations.Delegate;
import com.zw3rk.bean.ledger.conway.GenesisDelegations.Pending;
import com.zw3rk.bean.ledger.conway.GenesisDelegations.Witnesses;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The genesis delegation state of the pre-Conway ledger (defect <b>T6</b>): its two rules and its
 * certificate reader, on hand-built inputs.
 *
 * <p>The Haskell rules, cardano-ledger {@code a8202cd7f3}: {@code adoptGenesisDelegs} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:111-139}), the {@code
 * GenesisDelegTxCert} arm of {@code DELEG} ({@code Shelley/Rules/Deleg.hs:343-369}), the
 * certificate's decoder ({@code Shelley/TxCert.hs:475-486}) and its witness ({@code
 * Shelley/TxCert.hs:310-311, :597}). The same at {@code cardano-ledger-conway-1.22.1.0} ({@code
 * Tick.hs:112-140}, {@code Deleg.hs:308-334}, {@code TxCert.hs:472-483, :309-310, :593}).
 */
final class GenesisDelegationsTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long WINDOW = 100L;

  /** Genesis keys A and B are the fixture's signing keys 101 and 102; 1 and 2 sign for them. */
  private static final String A = GenesisKeysFixture.keyHash(101);

  private static final String B = GenesisKeysFixture.keyHash(102);
  private static final GenesisDelegations GENESIS = GenesisAuthorityFixture.delegations(1, A, B);

  private static Delegate delegate(int number) {
    return new Delegate(GenesisKeysFixture.keyHash(number), GenesisKeysFixture.vrfHash(number));
  }

  /** The witnesses of the fixture's transaction, signed by the given keys. */
  private static Witnesses signed(int... keyNumbers) {
    return GenesisAuthorityFixture.signedBy(GenesisAuthorityFixture.TRANSACTION_ID, keyNumbers);
  }

  // ---- adoption ------------------------------------------------------------------------------

  @Test
  void aReDelegationIsPendingUntilItsSlotAndAdoptedFromItOn() {
    GenesisDelegations pending =
        GENESIS.delegate(new Certificate(A, delegate(21)), signed(101), 10L, WINDOW);

    assertEquals(List.of(new Pending(110L, A, delegate(21))), pending.pending());
    assertEquals(delegate(1), pending.current().get(A), "not yet");
    assertSame(pending, pending.adopt(109L), "nothing is due: the same state");

    GenesisDelegations adopted = pending.adopt(110L);
    assertEquals(delegate(21), adopted.current().get(A));
    assertEquals(delegate(2), adopted.current().get(B), "the other genesis key is untouched");
    assertTrue(adopted.pending().isEmpty());
    assertEquals(adopted, pending.adopt(5_000L), "a later tick adopts it as well");
    assertEquals(Set.of(A, B), adopted.current().keySet(), "no genesis key is added");
  }

  /** Of two pending delegations of one genesis key the one with the greater slot stands. */
  @Test
  void theLatestDueReDelegationOfAGenesisKeyStands() {
    GenesisDelegations pending =
        GENESIS
            .delegate(new Certificate(A, delegate(21)), signed(101), 10L, WINDOW)
            .delegate(new Certificate(A, delegate(22)), signed(101), 20L, WINDOW);
    assertEquals(2, pending.pending().size());

    assertEquals(delegate(22), pending.adopt(500L).current().get(A), "both due: the later one");
    GenesisDelegations first = pending.adopt(110L);
    assertEquals(delegate(21), first.current().get(A), "only the earlier one is due");
    assertEquals(List.of(new Pending(120L, A, delegate(22))), first.pending());
    assertEquals(delegate(22), first.adopt(120L).current().get(A));
  }

  /** A second certificate of one genesis key in one slot replaces the first. */
  @Test
  void aSecondCertificateOfTheSameSlotReplacesTheFirst() {
    GenesisDelegations pending =
        GENESIS
            .delegate(new Certificate(A, delegate(21)), signed(101), 10L, WINDOW)
            .delegate(new Certificate(A, delegate(22)), signed(101), 10L, WINDOW);

    assertEquals(List.of(new Pending(110L, A, delegate(22))), pending.pending());
  }

  // ---- the certificate rule ------------------------------------------------------------------

  @Test
  void aCertificateIsRefusedUnlessItsGenesisKeySignedAndItsDelegateIsItsOwn() {
    Certificate certificate = new Certificate(A, delegate(21));

    assertThrows(
        IllegalArgumentException.class,
        () -> GENESIS.delegate(certificate, signed(21, 1, 102), 10L, WINDOW),
        "signed by the new delegate, the old one and another genesis key");
    assertThrows(
        IllegalArgumentException.class,
        () -> GENESIS.delegate(certificate, Witnesses.notSupplied(), 10L, WINDOW));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GENESIS.delegate(
                new Certificate(GenesisKeysFixture.keyHash(50), delegate(21)),
                signed(50),
                10L,
                WINDOW),
        "no genesis key");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GENESIS.delegate(
                new Certificate(
                    A, new Delegate(GenesisKeysFixture.keyHash(2), GenesisKeysFixture.vrfHash(21))),
                signed(101),
                10L,
                WINDOW),
        "the delegate of genesis key B");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GENESIS.delegate(
                new Certificate(
                    A, new Delegate(GenesisKeysFixture.keyHash(21), GenesisKeysFixture.vrfHash(2))),
                signed(101),
                10L,
                WINDOW),
        "the VRF key of genesis key B");
  }

  // ---- the proposer rule ---------------------------------------------------------------------

  @Test
  void proposersAreGenesisKeysWhoseDelegatesSigned() {
    GENESIS.requireProposers(Set.of(A, B), signed(1, 2));
    GENESIS.requireProposers(Set.of(B), signed(2));
    GENESIS.requireProposers(Set.of(), Witnesses.notSupplied()); // nothing proposed, nothing owed

    assertThrows(
        IllegalArgumentException.class, () -> GENESIS.requireProposers(Set.of(A, B), signed(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> GENESIS.requireProposers(Set.of(A), signed(101, 2)),
        "the genesis key and another key's delegate are not A's delegate");
    assertThrows(
        IllegalArgumentException.class,
        () -> GENESIS.requireProposers(Set.of(A), Witnesses.notSupplied()));
    assertThrows(
        IllegalArgumentException.class,
        () -> GENESIS.requireProposers(Set.of(GenesisKeysFixture.keyHash(50)), signed(50)));
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisDelegations.NONE.requireProposers(Set.of(A), signed(1)),
        "a network without genesis keys collects nothing");
  }

  /** A key signed when one of its witnesses verifies; a witness that does not is no signature. */
  @Test
  void aWitnessCountsOnlyWhenItsSignatureVerifies() {
    byte[] transactionId = GenesisAuthorityFixture.TRANSACTION_ID;
    byte[] seed = GenesisKeysFixture.secret(1);
    byte[] key = Ed25519.derivePublicKey(seed);
    byte[] good = Ed25519.sign(seed, transactionId);
    byte[] bad = Ed25519.sign(seed, new byte[32]);
    String keyHash = GenesisKeysFixture.keyHash(1);

    assertTrue(Witnesses.of(transactionId, witnessSet(key, good), 2).signedBy(keyHash));
    assertFalse(Witnesses.of(transactionId, witnessSet(key, bad), 2).signedBy(keyHash));
    assertTrue(Witnesses.of(transactionId, witnessSet(key, bad, key, good), 2).signedBy(keyHash));
    assertFalse(
        Witnesses.of(transactionId, witnessSet(key, good), 2)
            .signedBy(GenesisKeysFixture.keyHash(2)));
    assertFalse(Witnesses.notSupplied().supplied());
    assertFalse(Witnesses.notSupplied().signedBy(keyHash));
  }

  private static byte[] witnessSet(byte[]... keysAndSignatures) {
    CborWriter witnesses = new CborWriter().writeMapHeader(1).writeUInt(0);
    witnesses.writeArrayHeader(keysAndSignatures.length / 2);
    for (int index = 0; index < keysAndSignatures.length; index += 2) {
      witnesses
          .writeArrayHeader(2)
          .writeBytes(keysAndSignatures[index])
          .writeBytes(keysAndSignatures[index + 1]);
    }
    return witnesses.toByteArray();
  }

  // ---- the certificate reader ----------------------------------------------------------------

  /** {@code 82 00 82 00 581c…}: a stake registration, which the reader skips. */
  private static final String STAKE_REGISTRATION = "82008200581c" + "33".repeat(28);

  private static String genesisDelegation(String genesisKey, Delegate delegate) {
    return "8405581c" + genesisKey + "581c" + delegate.keyHash() + "5820" + delegate.vrfHash();
  }

  /** A body {@code {0: [], 4: certificates}}. */
  private static byte[] body(String certificatesHex) {
    return HEX.parseHex("a2" + "0080" + "04" + certificatesHex);
  }

  @Test
  void theReaderFindsTheGenesisDelegationsAmongTheCertificates() {
    String first = genesisDelegation(A, delegate(21));
    String second = genesisDelegation(B, delegate(22));
    List<Certificate> expected =
        List.of(new Certificate(A, delegate(21)), new Certificate(B, delegate(22)));

    assertEquals(
        expected,
        GenesisDelegations.certificatesOf(body("83" + first + STAKE_REGISTRATION + second)));
    assertEquals(
        expected,
        GenesisDelegations.certificatesOf(body("9f" + first + STAKE_REGISTRATION + second + "ff")),
        "an indefinite list of certificates");
    // The certificate itself as an indefinite list of four, closed by its break.
    assertEquals(
        List.of(new Certificate(A, delegate(21))),
        GenesisDelegations.certificatesOf(body("81" + "9f" + first.substring(2) + "ff")));
    assertEquals(List.of(), GenesisDelegations.certificatesOf(body("81" + STAKE_REGISTRATION)));
    assertEquals(List.of(), GenesisDelegations.certificatesOf(HEX.parseHex("a10080")));
  }

  @Test
  void theReaderRefusesAGenesisDelegationThatIsNotThreeHashesOfTheirSizes() {
    Delegate delegate = delegate(21);
    String shortKey = "8405581b" + "aa".repeat(27) + "581c" + delegate.keyHash() + "5820";
    assertThrows(
        RuntimeException.class,
        () -> GenesisDelegations.certificatesOf(body("81" + shortKey + delegate.vrfHash())));
    String shortVrf = "8405581c" + A + "581c" + delegate.keyHash() + "581f" + "bb".repeat(31);
    assertThrows(
        RuntimeException.class, () -> GenesisDelegations.certificatesOf(body("81" + shortVrf)));
    // Three fields under a header of five, and of three.
    String fields = genesisDelegation(A, delegate).substring(2);
    assertThrows(
        RuntimeException.class,
        () -> GenesisDelegations.certificatesOf(body("81" + "85" + fields + "00")));
    assertThrows(
        RuntimeException.class,
        () ->
            GenesisDelegations.certificatesOf(
                body("81" + "83" + "05581c" + A + "581c" + delegate.keyHash())));
    // An indefinite certificate with a fifth term before its break.
    assertThrows(
        RuntimeException.class,
        () -> GenesisDelegations.certificatesOf(body("81" + "9f" + fields + "00" + "ff")));
  }

  // ---- the values ----------------------------------------------------------------------------

  @Test
  void hashesAreOfTheirSizeAndKeptInLowerCase() {
    assertEquals(
        new Delegate("ab".repeat(28), "cd".repeat(32)),
        new Delegate("AB".repeat(28), "CD".repeat(32)));
    assertThrows(
        IllegalArgumentException.class, () -> new Delegate("ab".repeat(27), "cd".repeat(32)));
    assertThrows(
        IllegalArgumentException.class, () -> new Delegate("ab".repeat(28), "cd".repeat(31)));
    assertThrows(
        IllegalArgumentException.class, () -> new Delegate("zz".repeat(28), "cd".repeat(32)));
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisDelegations.of(Map.of("ab".repeat(27), delegate(1))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisDelegations.restore(
                Map.of(A, delegate(1)),
                List.of(new Pending(5L, A, delegate(21)), new Pending(5L, A, delegate(22)))));
    assertEquals(
        GenesisDelegations.restore(
            Map.of(A, delegate(1)),
            List.of(new Pending(9L, A, delegate(22)), new Pending(5L, A, delegate(21)))),
        GenesisDelegations.restore(
            Map.of(A, delegate(1)),
            List.of(new Pending(5L, A, delegate(21)), new Pending(9L, A, delegate(22)))),
        "the pending delegations are kept in the order of slot and genesis key");
  }
}
