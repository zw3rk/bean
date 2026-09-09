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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.LeiosKeyRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Dijkstra Leios voting-key registration (certificate tag 19, cardano-ledger <a
 * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a>) from the wire through
 * to the ledger state that the committee is keyed from.
 *
 * <p>The three state properties are taken from the #6048 diff, not invented:
 *
 * <ul>
 *   <li>the CERT rule is {@code spsBlsKeyL .~ SJust (BlsKeyState blsKey currentEpoch)} — so
 *       re-registering <b>renews</b> and re-stamps the epoch (there is no rotation certificate);
 *   <li>the POOL rule preserves {@code spsBlsKey} across a pool <b>re-registration</b>;
 *   <li>POOLREAP drops the pool's state, key included.
 * </ul>
 *
 * <p>Everything here is also journalled, because a reorg that drops a registration block must leave
 * no key behind: bean would otherwise key a committee seat off a certificate that is no longer on
 * the chain.
 *
 * <p><b>Red observable:</b> removing the {@code case 19} fold arm leaves {@link
 * #theFoldReadsTheCertificateOffTheWire} with an empty ordered list; removing the {@code
 * LedgerState} arm leaves every {@code poolLeiosKeyOf} empty; dropping the undo record leaves the
 * key present after {@link #aReorgDropsAKeyRegisteredInTheRolledBackBlock}.
 */
final class LeiosKeyRegistrationStateTest {

  private static final int LEIOS_CERT_TAG = 19;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  /** A body {@code {4: [ [19, poolId, pubKey, pop] ]}} — only the certificates key matters here. */
  private static byte[] bodyWithLeiosKeyCert(int poolByte, int keyByte, int popByte) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(LEIOS_CERT_TAG)
        .writeBytes(filled(28, poolByte))
        .writeBytes(filled(96, keyByte))
        .writeBytes(filled(48, popByte))
        .toByteArray();
  }

  private static TxStakeCerts foldOf(int poolByte, int keyByte, int popByte) {
    return StakeDelegationCerts.fromTxBody(bodyWithLeiosKeyCert(poolByte, keyByte, popByte));
  }

  /** (+) The live stake/pool fold reads the certificate rather than skipping it silently. */
  @Test
  void theFoldReadsTheCertificateOffTheWire() {
    TxStakeCerts certs = foldOf(0xAA, 0xBB, 0xCC);
    assertEquals(1, certs.ordered().size());
    LeiosKeyRegistration reg = assertInstanceOf(LeiosKeyRegistration.class, certs.ordered().get(0));
    assertArrayEquals(filled(28, 0xAA), reg.poolId());
    assertArrayEquals(filled(96, 0xBB), reg.blsPubKey());
    assertArrayEquals(filled(48, 0xCC), reg.blsPop());
    assertFalse(
        certs.isEmpty(),
        "a key-registration-only transaction is not empty — if it looked empty the fold would be"
            + " skipped and the key would never reach ledger state");
  }

  /** (+/-) An unrecognised tag-19 body neither throws nor records a half-understood key. */
  @Test
  void theFoldToleratesAnUnrecognisedBody() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(4)
            .writeArrayHeader(2)
            .writeArrayHeader(3) // one field short of the surveyed shape
            .writeUInt(LEIOS_CERT_TAG)
            .writeBytes(filled(28, 0xAA))
            .writeBytes(filled(96, 0xBB))
            .writeArrayHeader(3) // pool_retirement — must still be read
            .writeUInt(4)
            .writeBytes(filled(28, 0xDD))
            .writeUInt(742)
            .toByteArray();
    TxStakeCerts certs = assertDoesNotThrow(() -> StakeDelegationCerts.fromTxBody(body));
    assertEquals(1, certs.ordered().size(), "no key recorded from a shape we do not understand");
    PoolRetirement retire = assertInstanceOf(PoolRetirement.class, certs.ordered().get(0));
    assertEquals(742, retire.epoch(), "the reader stayed aligned past the tolerated certificate");
  }

  /** (+) The key lands in ledger state, stamped with the epoch the certificate was folded in. */
  @Test
  void applyingTheCertificateRecordsTheKeyWithItsEpoch() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));

    LedgerState.LeiosKeyState key =
        s.poolLeiosKeyOf(hex(filled(28, 0xAA))).orElseThrow(() -> new AssertionError("no key"));
    assertArrayEquals(filled(96, 0xBB), key.blsPubKey());
    assertArrayEquals(filled(48, 0xCC), key.blsPop());
    assertEquals(41, key.registeredEpoch(), "BlsKeyState carries the epoch it was registered in");
    assertEquals(1, s.poolLeiosKeys().size());
  }

  /**
   * (+) Registering again renews: rotation is re-registration, there is no rotation certificate.
   */
  @Test
  void reRegisteringRenewsTheKey() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));
    s.applyStakeCerts(foldOf(0xAA, 0x11, 0x22));

    LedgerState.LeiosKeyState key = s.poolLeiosKeyOf(hex(filled(28, 0xAA))).orElseThrow();
    assertArrayEquals(filled(96, 0x11), key.blsPubKey(), "the newer registration wins");
    assertArrayEquals(filled(48, 0x22), key.blsPop());
    assertEquals(1, s.poolLeiosKeys().size(), "renewal, not a second entry");
  }

  /**
   * (+) A pool <b>re-registration</b> must not clobber the Leios key — upstream's POOL rule
   * preserves {@code spsBlsKey} across one. Getting this wrong silently un-keys a seat the network
   * still considers keyed.
   */
  @Test
  void aPoolReRegistrationKeepsTheKey() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(filled(28, 0xAA), filled(32, 0x09), poolParams())),
            List.of()));
    assertTrue(
        s.poolLeiosKeyOf(hex(filled(28, 0xAA))).isPresent(),
        "re-registering the pool must not drop its Leios voting key");
  }

  /** (-) Reaping the pool drops the key with the rest of its state. */
  @Test
  void reapingThePoolDropsTheKey() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(filled(28, 0xAA), filled(32, 0x09), poolParams())),
            List.of()));
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(filled(28, 0xAA), 42))));
    assertTrue(s.poolLeiosKeyOf(hex(filled(28, 0xAA))).isPresent(), "still keyed before the reap");

    s.tickEpoch(); // into epoch 42 — POOLREAP
    assertEquals(
        Optional.empty(),
        s.poolLeiosKeyOf(hex(filled(28, 0xAA))),
        "a reaped pool keeps no committee-visible key");
  }

  /** (-) A reorg that drops the registration block leaves no key behind. */
  @Test
  void aReorgDropsAKeyRegisteredInTheRolledBackBlock() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.enableJournal(10);

    s.beginBlock(pt(100));
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));
    s.commitBlock();
    assertTrue(s.poolLeiosKeyOf(hex(filled(28, 0xAA))).isPresent());

    s.rollbackTo(pt(0));
    assertEquals(
        Optional.empty(),
        s.poolLeiosKeyOf(hex(filled(28, 0xAA))),
        "a key registered in a rolled-back block must not survive the reorg");
  }

  /** (+) A reorg that drops a renewal restores the previous key exactly. */
  @Test
  void aReorgRestoresThePreviousKeyAfterARolledBackRenewal() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.enableJournal(10);

    s.beginBlock(pt(100));
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));
    s.commitBlock();
    s.beginBlock(pt(200));
    s.applyStakeCerts(foldOf(0xAA, 0x11, 0x22));
    s.commitBlock();

    s.rollbackTo(pt(100));
    LedgerState.LeiosKeyState key = s.poolLeiosKeyOf(hex(filled(28, 0xAA))).orElseThrow();
    assertArrayEquals(filled(96, 0xBB), key.blsPubKey(), "the pre-renewal key is back");
    assertArrayEquals(filled(48, 0xCC), key.blsPop());
  }

  /** (+) The checkpoint carries the keys, so a restart does not silently un-key our own pools. */
  @Test
  void theCheckpointRoundTripsTheKeys() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(emptySnapshot(), emptySnapshot(), emptySnapshot(), 41);
    s.applyStakeCerts(foldOf(0xAA, 0xBB, 0xCC));

    byte[] encoded = LedgerStateCheckpointCodec.encode(s.snapshot());
    LedgerState.Snapshot decoded = LedgerStateCheckpointCodec.decode(encoded);
    assertEquals(1, decoded.poolLeiosKeys().size());
    LedgerState.LeiosKeyState key = decoded.poolLeiosKeys().get(hex(filled(28, 0xAA)));
    assertArrayEquals(filled(96, 0xBB), key.blsPubKey());
    assertArrayEquals(filled(48, 0xCC), key.blsPop());
    assertEquals(41, key.registeredEpoch());

    LedgerState restored = new LedgerState();
    restored.restore(decoded);
    assertArrayEquals(
        filled(96, 0xBB), restored.poolLeiosKeyOf(hex(filled(28, 0xAA))).orElseThrow().blsPubKey());
    assertArrayEquals(
        encoded,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "restore(encode(s)) re-encodes byte-identically");
  }

  private static StakeSnapshot emptySnapshot() {
    return new StakeSnapshot(Map.of(), Map.of());
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(
        1_000_000L,
        340_000_000L,
        new Ratio(java.math.BigInteger.ONE, java.math.BigInteger.valueOf(50)),
        Credential.keyHash(filled(28, 0x05)),
        List.of(),
        List.of());
  }
}
