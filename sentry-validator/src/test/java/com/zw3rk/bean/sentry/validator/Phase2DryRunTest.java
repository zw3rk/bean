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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase-2 (Plutus) dry-run integration (#75): a non-script tx is unaffected (phase-2 is a no-op for
 * a tx with no redeemers — deferred-authorized), while a tx whose redeemer selects no resolvable
 * script is a phase-2 reject at the tip. The full evaluate-a-real-script path is covered by the
 * ledger module's Phase2ValidatorTest + the conformance corpus; here we gate the dry-run wiring.
 */
final class Phase2DryRunTest {

  private static final ProtocolParams PP = new ProtocolParams(44, 155_381);
  private static final byte[] PP_RAW = protocolParamsCbor();
  private static final byte[] BOOTSTRAP_ADDR = filled(29, 0x80);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bootstrapTxOut(long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(BOOTSTRAP_ADDR)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] protocolParamsCbor() {
    CborWriter writer = new CborWriter().writeArrayHeader(15);
    long[] fields = {44, 155_381, 0, 16_384, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    for (long field : fields) {
      writer.writeUInt(field);
    }
    return writer.toByteArray();
  }

  private static byte[] txBody(byte[] inTxId, long outCoin, long fee) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(3);
    w.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(inTxId).writeUInt(0);
    w.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(BOOTSTRAP_ADDR)
        .writeUInt(outCoin);
    w.writeUInt(2).writeUInt(fee);
    return w.toByteArray();
  }

  private static CapturedTxFeed.CapturedTx captured(byte[] body, byte[] witnesses) {
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromStandalone(standalone);
    return new CapturedTxFeed.CapturedTx(
        "preview", HexFormat.of().formatHex(projected.txId()), standalone);
  }

  private static byte[] noWitnesses() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] unresolvedSpendRedeemer() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }

  private static LiveLedgerState seeded(Path dir, byte[] inTxId, long coin) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(inTxId, 0, bootstrapTxOut(coin), 0);
    return new LiveLedgerState(store, PP, PP_RAW, new LedgerPoint(10, filled(32, 0)));
  }

  @Test
  void nonScriptTxIsUnaffectedByPhase2(@TempDir Path dir) throws Exception {
    byte[] inTxId = filled(32, 0x41);
    byte[] body = txBody(inTxId, 1_000_000, 170_000);
    try (LiveLedgerState state = seeded(dir, inTxId, 1_170_000)) {
      DryRunValidator.Verdict v =
          new DryRunValidator(0).validate(captured(body, noWitnesses()), state);
      assertEquals(
          DryRunValidator.Result.ACCEPT,
          v.result(),
          () -> "no redeemers ⇒ phase-2 no-op: " + v.rejectReason());
    }
  }

  @Test
  void phase2RejectsARedeemerWithNoResolvableScript(@TempDir Path dir) throws Exception {
    byte[] inTxId = filled(32, 0x42);
    byte[] body = txBody(inTxId, 1_000_000, 170_000);
    // A spend redeemer pointing at input 0 — which is a bootstrap (no-script) output, so no Plutus
    // script resolves for it. Phase-1 passes (null-credential input, conservation holds); phase-2
    // then has a redeemer it cannot satisfy → reject.
    try (LiveLedgerState state = seeded(dir, inTxId, 1_170_000)) {
      DryRunValidator.Verdict v =
          new DryRunValidator(0).validate(captured(body, unresolvedSpendRedeemer()), state);
      assertEquals(DryRunValidator.Result.REJECT, v.result());
      assertEquals(DryRunValidator.REJECT_GENUINE, v.rejectClass());
      assertTrue(
          v.rejectReason().contains("phase-2"),
          () -> "an unsatisfiable redeemer is a phase-2 reject: " + v.rejectReason());
    }
  }
}
