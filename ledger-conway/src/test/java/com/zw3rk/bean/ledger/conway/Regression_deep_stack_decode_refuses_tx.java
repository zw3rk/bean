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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * DEEP-STACK: a {@link StackOverflowError} while one candidate is DECODED is that transaction's,
 * not the node's. The decode runs before the candidate touches any mempool structure, so the
 * mempool refuses it as malformed and stays as it was; before this the Error escaped {@link
 * Mempool#admit}, and {@code MempoolTxConsumer.admitNodeWide} halted the node for it. Any other
 * {@link Error} (here an {@link OutOfMemoryError}) still escapes: it is node-wide.
 *
 * <p>The overflow is injected through the admission seam's decode, which a Dijkstra tip consults
 * first: after the CBOR-DEPTH fixes no real transaction within the 1 MiB ceiling overflows.
 */
final class Regression_deep_stack_decode_refuses_tx {

  /** Any small payload: the seam's decode throws before it is read. */
  private static final byte[] TX = {(byte) 0x83, (byte) 0xa0, (byte) 0xa0, (byte) 0xf6};

  /** A seam that claims nothing and whose decode throws what {@code thrown} supplies. */
  private static TxAdmissionSeam throwingSeam(Supplier<Error> thrown, Runnable onDecode) {
    return new TxAdmissionSeam() {
      @Override
      public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
        return false;
      }

      @Override
      public Optional<Mempool.Tx> decode(byte[] standaloneTxCbor, int protocolMajor) {
        onDecode.run();
        throw thrown.get();
      }
    };
  }

  private static Mempool dijkstraMempool() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true);
    return mempool;
  }

  /** (-) An overflow in the pre-decode (off the monitor) refuses the candidate as malformed. */
  @Test
  void overflowInThePreDecodeIsAMalformedReject() {
    Mempool mempool = dijkstraMempool();
    AtomicInteger decodes = new AtomicInteger();
    mempool.setTxAdmissionSeam(throwingSeam(StackOverflowError::new, decodes::incrementAndGet));

    Mempool.Result result = mempool.admit(TX);

    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(rejected.reason().startsWith("malformed transaction: "), rejected.reason());
    assertTrue(rejected.reason().contains("StackOverflowError"), rejected.reason());
    assertEquals(1, decodes.get(), "decoded once, off the monitor; the verdict reused");
    assertEquals(1, mempool.decodeStackOverflows());
    assertEquals(0, mempool.size(), "nothing held");
  }

  /**
   * (-) An overflow in the re-decode under the monitor (the state moved between the sample and the
   * monitor, here the seam) refuses the candidate too.
   */
  @Test
  void overflowInTheMonitorDecodeIsAMalformedReject() {
    Mempool mempool = dijkstraMempool();
    AtomicInteger decodes = new AtomicInteger();
    TxAdmissionSeam second = throwingSeam(StackOverflowError::new, decodes::incrementAndGet);
    TxAdmissionSeam first =
        throwingSeam(
            StackOverflowError::new,
            () -> {
              decodes.incrementAndGet();
              mempool.setTxAdmissionSeam(second); // the monitor section sees a different seam
            });
    mempool.setTxAdmissionSeam(first);

    Mempool.Result result = mempool.admit(TX, true);

    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(rejected.reason().contains("StackOverflowError"), rejected.reason());
    assertEquals(2, decodes.get(), "the pre-decode, then the re-decode under the monitor");
    assertEquals(2, mempool.decodeStackOverflows());
    assertEquals(0, mempool.size());
  }

  /** (+) Any other Error during decode is still node-wide: it escapes admit. */
  @Test
  void otherErrorsStillEscape() {
    Mempool mempool = dijkstraMempool();
    mempool.setTxAdmissionSeam(throwingSeam(() -> new OutOfMemoryError("injected"), () -> {}));

    assertThrows(OutOfMemoryError.class, () -> mempool.admit(TX));
    assertEquals(0, mempool.decodeStackOverflows());
  }
}
