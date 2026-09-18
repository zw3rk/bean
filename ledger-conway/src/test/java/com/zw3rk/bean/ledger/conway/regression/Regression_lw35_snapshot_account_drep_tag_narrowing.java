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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>L-W35</b>, same class): {@code SnapshotLoader.readAccountDRep} read
 * the account's inline {@code drep} discriminant with a narrowing {@code (int) readUInt()}.
 *
 * <p><b>The alias.</b> {@code DRep} is a closed sum — {@code [0, keyhash]}, {@code [1,
 * scripthash]}, {@code [2]} always-abstain, {@code [3]} always-no-confidence — and the method
 * already refuses an unknown tag. The cast defeated that guard: {@code 0x1_0000_0000} kept only its
 * low 32 bits, so it never reached the {@code default} arm and instead dispatched as <b>tag 0</b>,
 * reading whatever byte string followed as a key-DRep credential. The resulting phantom vote
 * delegation feeds the DRep stake distribution that RATIFY consumes and the byte-exact {@code
 * GetFilteredVoteDelegatees} (28) reply the node serves, so a wrong answer here is a
 * governance-visible divergence rather than a local parse curiosity.
 *
 * <p><b>Upstream ground truth.</b> cardano-ledger decodes {@code DRep} with {@code decodeRecordSum
 * "DRep"}, whose discriminant is a full {@code Word} and whose fall-through is {@code invalidKey k}
 * — it fails the decode for every value outside {@code 0..3}. Refusing {@code 0x1_0000_0000} is
 * therefore exactly what the node does, not extra strictness.
 *
 * <p>The state blob is the minimal {@code walkToNewEpochState} → {@code DState[0]} shape used by
 * {@code SnapshotLoaderTest.loadAccountDepositsReadsTheDepositField}.
 */
final class Regression_lw35_snapshot_account_drep_tag_narrowing {

  private static byte[] credHash(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  /**
   * A snapshot {@code state} whose single {@code DState} account carries the given {@code drep}
   * field, written by {@code drep} into the writer.
   */
  private static byte[] stateWithDRep(byte[] cred, java.util.function.Consumer<CborWriter> drep) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // snapshot encoding version
            .writeArrayHeader(1) // [ledgerState]
            .writeArrayHeader(1) // telescope = [conwayCurrentEra]
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0) // bound
            .writeArrayHeader(2)
            .writeUInt(2) // versioned = [2, shelleyLedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // shelleyLedgerState = [tip(skipped), NewEpochState]
            .writeArrayHeader(4)
            .writeUInt(7) // NES[0] nesEL
            .writeUInt(0) // NES[1] nesBprev
            .writeUInt(0) // NES[2] nesBcur ; [3] = EpochState
            .writeArrayHeader(2)
            .writeUInt(0) // EpochState = [accountState(skipped), LedgerState]
            .writeArrayHeader(1) // LedgerState = [CertState]
            .writeArrayHeader(3) // CertState = [VState, PState, DState]
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(1) // DState = [dsAccounts]
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(cred) // key credential [0, hash]
            .writeArrayHeader(4)
            .writeUInt(11) // rewards
            .writeUInt(2_000_000) // deposit
            .writeNull(); // pool delegation
    drep.accept(w); // drep delegation
    return w.toByteArray();
  }

  // ─────────────────────────── − the alias, red before the fix ───────────────────────────

  @Test
  void aDRepTagAboveTheUint32DomainIsRefusedRatherThanReadAsAKeyDRep() {
    byte[] cred = credHash(0xA1);
    byte[] drepHash = credHash(0xC3);
    byte[] state =
        stateWithDRep(
            cred, w -> w.writeArrayHeader(2).writeUInt(0x1_0000_0000L).writeBytes(drepHash));

    CborException ex =
        assertThrows(CborException.class, () -> SnapshotLoader.loadVoteDelegations(state));
    assertTrue(
        ex.getMessage().contains("uint32"),
        "the refusal names the violated domain: " + ex.getMessage());
  }

  @Test
  void aDRepTagAboveTheUint32DomainIsRefusedRatherThanReadAsAScriptDRep() {
    byte[] cred = credHash(0xA2);
    byte[] drepHash = credHash(0xC4);
    byte[] state =
        stateWithDRep(
            cred, w -> w.writeArrayHeader(2).writeUInt(0x1_0000_0001L).writeBytes(drepHash));

    assertThrows(CborException.class, () -> SnapshotLoader.loadVoteDelegations(state));
  }

  // ─────────────────────────── + the domain that must keep working ───────────────────────────

  @Test
  void theKeyDRepArmStillDecodes() {
    byte[] cred = credHash(0xA3);
    byte[] drepHash = credHash(0xC5);
    Map<Credential, DelegationCerts.DRep> out =
        SnapshotLoader.loadVoteDelegations(
            stateWithDRep(cred, w -> w.writeArrayHeader(2).writeUInt(0).writeBytes(drepHash)));

    assertEquals(1, out.size());
    DelegationCerts.DRep.Credentialed d =
        assertInstanceOf(
            DelegationCerts.DRep.Credentialed.class, out.get(Credential.keyHash(cred)));
    assertEquals(Credential.keyHash(drepHash), d.credential());
  }

  @Test
  void theAlwaysAbstainArmStillDecodes() {
    byte[] cred = credHash(0xA4);
    Map<Credential, DelegationCerts.DRep> out =
        SnapshotLoader.loadVoteDelegations(
            stateWithDRep(cred, w -> w.writeArrayHeader(1).writeUInt(2)));

    assertEquals(1, out.size());
    assertInstanceOf(DelegationCerts.DRep.Abstain.class, out.get(Credential.keyHash(cred)));
  }

  @Test
  void anUnknownInDomainTagIsStillRefusedByTheExistingGuard() {
    // The narrowing fix must not swallow the pre-existing closed-sum refusal for 4..2^32-1.
    byte[] cred = credHash(0xA5);
    assertThrows(
        IllegalStateException.class,
        () ->
            SnapshotLoader.loadVoteDelegations(
                stateWithDRep(cred, w -> w.writeArrayHeader(1).writeUInt(4))));
  }
}
