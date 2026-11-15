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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * ZD138: {@code LedgerDryRun} labelled any phase-one failure {@code UNRESOLVED_INPUT} while an
 * ordinary input was unresolved, hiding a permanent verdict that needs no input (an expired
 * validity interval) behind the transient UTxO-lag class. The class is reserved for failures a
 * missing input can explain.
 */
final class Regression_zd138_dry_run_permanent_verdict_not_unresolved {

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  /** {@code [body, {}, true, null]} spending {@code txId#0}, with an optional upper bound. */
  private static byte[] tx(int marker, OptionalLong invalidHereafter) {
    CborWriter body = new CborWriter().writeMapHeader(3 + (invalidHereafter.isPresent() ? 1 : 0));
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, marker))
        .writeUInt(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential())
        .writeUInt(1)
        .writeUInt(1_000_000);
    body.writeUInt(2).writeUInt(0);
    invalidHereafter.ifPresent(slot -> body.writeUInt(3).writeUInt(slot));
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static LedgerDryRun.Outcome run(byte[] tx, OptionalLong slot) {
    return LedgerDryRun.validate(
        new LedgerDryRun.Request(
            tx,
            ignored -> Optional.empty(), // the spent input never resolves: UTxO lag
            null,
            -1,
            null,
            slot,
            LedgerDryRun.ValidationMode.PHASE_ONE));
  }

  @Test
  void anExpiredIntervalIsPermanentEvenWhileTheInputIsUnresolved() {
    LedgerDryRun.Outcome outcome = run(tx(0x21, OptionalLong.of(50)), OptionalLong.of(100));
    assertEquals(LedgerDryRun.Rejection.PHASE_ONE, outcome.rejection(), outcome.reason());
  }

  @Test
  void anUnresolvedInputWithNoOtherFailureIsStillUnresolved() {
    LedgerDryRun.Outcome outcome = run(tx(0x22, OptionalLong.empty()), OptionalLong.empty());
    assertEquals(LedgerDryRun.Rejection.UNRESOLVED_INPUT, outcome.rejection(), outcome.reason());
  }

  @Test
  void aStillValidIntervalDoesNotHideTheUnresolvedInput() {
    LedgerDryRun.Outcome outcome = run(tx(0x23, OptionalLong.of(500)), OptionalLong.of(100));
    assertEquals(LedgerDryRun.Rejection.UNRESOLVED_INPUT, outcome.rejection(), outcome.reason());
  }
}
