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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * <b>L-REFUND-DREPSEED</b> — the DRep-deposit record's three edges: the certificate decoder, the
 * snapshot seed ({@code DRepState} field 2), and the checkpoint (format v9).
 *
 * <p>Checkpoint compatibility is proven on streams built by re-reading what the encoder produced,
 * so the fixtures cannot drift: a v9 stream round-trips byte-exactly; the same stream re-framed as
 * the v8 it extends (arity 22 → 21, version 9 → 8, trailing field dropped) still loads with no DRep
 * deposits; a v8 version word over the v9 arity is refused. A state with no DRep deposit writes the
 * v8 layout unchanged.
 */
final class Regression_lrefund_drepseed_seed_and_checkpoint_v9 {

  private static final long DREP_DEPOSIT = 500_000_000L;

  @Test
  void theDecoderEmitsDRepRegistrationAndDeregistrationInWireOrder() {
    Credential drep = cred(0x51);
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(3);
    w.writeArrayHeader(4).writeUInt(16);
    writeCredential(w, drep);
    w.writeUInt(DREP_DEPOSIT);
    w.writeArrayHeader(2).writeText("https://a").writeBytes(filled(32, 1)); // an anchor
    w.writeArrayHeader(3).writeUInt(18); // update_drep: no deposit effect
    writeCredential(w, drep);
    w.writeNull();
    w.writeArrayHeader(3).writeUInt(17);
    writeCredential(w, drep);
    w.writeUInt(DREP_DEPOSIT);

    var certs = StakeDelegationCerts.fromTxBody(w.toByteArray());
    assertTrue(certs.isEmpty(), "DRep certificates bind no stake, pool or pot");
    assertTrue(certs.hasLedgerEffect(), "but they do change the ledger state");
    var dreps = certs.drepCerts();
    // DEBUG-EPOCHSTATE gate 1: reg (16) and update (18) anchors travel as DRepAnchorUpdate in
    // wire order beside the registration and deregistration. Neither carries a deposit nor folds
    // into the deposit record.
    assertEquals(4, dreps.size(), "reg + reg-anchor + update-anchor + dereg");
    var reg = assertInstanceOf(StakeDelegationCerts.DRepRegistration.class, dreps.get(0));
    assertEquals(drep, reg.drep());
    assertEquals(DREP_DEPOSIT, reg.deposit());
    var regAnchor = assertInstanceOf(StakeDelegationCerts.DRepAnchorUpdate.class, dreps.get(1));
    assertEquals(drep, regAnchor.drep());
    assertArrayEquals(
        new CborWriter()
            .writeArrayHeader(2)
            .writeText("https://a")
            .writeBytes(filled(32, 1))
            .toByteArray(),
        regAnchor.anchorCbor().orElseThrow(),
        "the reg anchor is retained verbatim");
    var updateAnchor = assertInstanceOf(StakeDelegationCerts.DRepAnchorUpdate.class, dreps.get(2));
    assertEquals(drep, updateAnchor.drep());
    assertTrue(updateAnchor.anchorCbor().isEmpty(), "tag 18 null anchor stores no entry");
    assertEquals(
        drep, assertInstanceOf(StakeDelegationCerts.DRepDeregistration.class, dreps.get(3)).drep());
  }

  @Test
  void theSnapshotSeedReadsDRepStateFieldTwo() {
    Credential key = cred(0x52);
    Credential script = Credential.scriptHash(filled(28, 0x53));
    // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    CborWriter w = new CborWriter().writeArrayHeader(3).writeMapHeader(2);
    writeCredential(w, key);
    w.writeArrayHeader(4).writeUInt(120).writeNull().writeUInt(DREP_DEPOSIT).writeArrayHeader(0);
    writeCredential(w, script);
    w.writeArrayHeader(4).writeUInt(130);
    w.writeArrayHeader(2).writeText("https://b").writeBytes(filled(32, 2));
    w.writeUInt(2 * DREP_DEPOSIT).writeArrayHeader(0);
    w.writeArrayHeader(0).writeUInt(0); // committee state + dormant epochs (not read)

    Map<Credential, Long> deposits = SnapshotGovStateLoader.decodeDRepDeposits(w.toByteArray());
    assertEquals(Map.of(key, DREP_DEPOSIT, script, 2 * DREP_DEPOSIT), deposits);

    LedgerState s = new LedgerState();
    s.seedDRepDeposits(deposits);
    assertEquals(OptionalLong.of(2 * DREP_DEPOSIT), s.drepDepositOf(script));
  }

  @Test
  void aV9CheckpointCarriesTheDRepDepositsByteExactly() {
    LedgerState s = withDReps();
    byte[] v9 = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(22L, topArity(v9));
    assertEquals(9L, versionWord(v9));

    LedgerState back = new LedgerState();
    back.restore(LedgerStateCheckpointCodec.decode(v9));
    assertEquals(OptionalLong.of(DREP_DEPOSIT), back.drepDepositOf(cred(0x54)));
    assertEquals(OptionalLong.of(3 * DREP_DEPOSIT), back.drepDepositOf(cred(0x55)));
    assertArrayEquals(v9, LedgerStateCheckpointCodec.encode(back.snapshot()), "re-encodes exactly");
  }

  @Test
  void aV8CheckpointStillLoadsWithNoDRepDeposits() {
    byte[] v8 = downgradeToV8(LedgerStateCheckpointCodec.encode(withDReps().snapshot()));
    LedgerState back = new LedgerState();
    back.restore(LedgerStateCheckpointCodec.decode(v8));
    assertTrue(back.drepDeposits().isEmpty(), "a v8 checkpoint carries no DRep deposit");
    assertEquals(
        withDReps().pots(), back.pots(), "and everything the v8 layout does carry still arrives");
  }

  @Test
  void aStateWithoutDRepDepositsWritesTheV8LayoutUnchanged() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(1L, 2L, 3L));
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(21L, topArity(cbor));
    assertEquals(8L, versionWord(cbor), "the version word names the layout actually used");
  }

  @Test
  void aV8VersionWordOverTheV9ArityIsRefused() {
    byte[] v9 = LedgerStateCheckpointCodec.encode(withDReps().snapshot());
    byte[] claimsV8 = withVersionWord(v9, 8);
    assertThrows(IllegalStateException.class, () -> LedgerStateCheckpointCodec.decode(claimsV8));
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static LedgerState withDReps() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(10L, 20L, 30L));
    Map<Credential, Long> seeded = new LinkedHashMap<>();
    seeded.put(cred(0x54), DREP_DEPOSIT);
    seeded.put(cred(0x55), 3 * DREP_DEPOSIT);
    s.seedDRepDeposits(seeded);
    return s;
  }

  private static long topArity(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor)).readArrayHeader();
  }

  private static long versionWord(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    r.readTextString();
    return r.readUInt();
  }

  /** Re-frame a v9 stream as v8: arity − 1, version 8, the trailing DRep-deposit field dropped. */
  private static byte[] downgradeToV8(byte[] v9) {
    CborReader r = new CborReader(MemorySegment.ofArray(v9));
    long arity = r.readArrayHeader();
    CborWriter w = new CborWriter().writeArrayHeader(arity - 1).writeText(r.readTextString());
    r.readUInt();
    w.writeUInt(8);
    for (long i = 0; i < arity - 3; i++) {
      w.writeEncoded(CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }

  private static byte[] withVersionWord(byte[] cbor, int version) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long arity = r.readArrayHeader();
    CborWriter w = new CborWriter().writeArrayHeader(arity).writeText(r.readTextString());
    r.readUInt();
    w.writeUInt(version);
    for (long i = 0; i < arity - 2; i++) {
      w.writeEncoded(CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
