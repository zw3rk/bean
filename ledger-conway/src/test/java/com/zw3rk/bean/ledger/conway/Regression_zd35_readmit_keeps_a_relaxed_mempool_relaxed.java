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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD35: a rollback's re-admit pass must not turn a relaxed (witness-only) mempool into a
 * full-validation one. The relaxed constructor leaves {@code working} and {@code validator} null;
 * the pass installed both over an empty base, after which {@code validate} judged the validity
 * interval of every candidate and the mempool refused what a witness-only mempool admits.
 */
final class Regression_zd35_readmit_keeps_a_relaxed_mempool_relaxed {

  private static final byte[] SEED = filled(32, 0x11);
  private static final long CONFIRMING_SLOT = 1_000L;
  private static final long ROLLED_BACK_TO = 500L;

  /** (−) A transaction whose TTL has passed is drained, and comes back: it is still relaxed. */
  @Test
  void anExpiredTransactionIsReadmittedByARelaxedMempool() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(expiredTx(0x01)));
    List<byte[]> ids = mempool.snapshot().stream().map(t -> t.transaction().txId()).toList();
    mempool.remove(ids, CONFIRMING_SLOT);
    mempool.setCurrentSlot(CONFIRMING_SLOT); // the TTL of slot 5 is long past
    assertEquals(0, mempool.size(), "precondition: drained as confirmed");

    int readmitted = mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertEquals(1, readmitted, "a witness-only mempool judges no validity interval");
    assertEquals(1, mempool.size());
  }

  /** (−) And the pass leaves the mempool relaxed for what it admits afterwards. */
  @Test
  void aRelaxedMempoolStillAdmitsAnExpiredTransactionAfterThePass() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(expiredTx(0x01)));
    List<byte[]> ids = mempool.snapshot().stream().map(t -> t.transaction().txId()).toList();
    mempool.remove(ids, CONFIRMING_SLOT);
    mempool.setCurrentSlot(CONFIRMING_SLOT); // the TTL of slot 5 is long past
    mempool.reAdmitDrainedAbove(ROLLED_BACK_TO);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(expiredTx(0x02)));
  }

  // ---- fixtures ---------------------------------------------------------------------------

  /** A signed spend of a UTxO the relaxed mempool never sees, with a TTL (key 3) of slot 5. */
  private static byte[] expiredTx(int inputByte) {
    CborWriter body = new CborWriter();
    body.writeMapHeader(4);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, inputByte))
        .writeUInt(0);
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, outAddr, 1, 28);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(900_000L);
    body.writeUInt(2).writeUInt(100_000L);
    body.writeUInt(3).writeUInt(5L);
    byte[] bodyBytes = body.toByteArray();
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(bodyBytes)))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
