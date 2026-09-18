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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>L-SLOT, at Gate B</b> — the EB slot must reach the Dijkstra validator, so a certified closure
 * carrying an expired (or not-yet-valid) transaction is measured as the divergence it is.
 *
 * <p>{@code LedgerHandleTxApplier} has always had the EB's slot — it stamps every speculative
 * handle layer with it — but only used it for stamping, and {@code DijkstraLedgerValidator.validate}
 * took no slot at all. So Gate B folded, voted for and measured as agreeing a closure the network
 * rejects with {@code OutsideValidityIntervalUTxO}.
 *
 * <p>The EB's own (announce) slot is the right instant, and not the certifying RB's: an EB is
 * validated and voted on before any certificate exists, so a voter has no certify slot to judge
 * against. {@code Rules/Utxo.hs:374} and {@code Rules/SubUtxo.hs:232} both take that one slot from
 * their environment.
 *
 * <p><b>Teeth:</b> change {@code validator.validate(decoded, slot)} back to {@code
 * validator.validate(decoded)} in {@code LedgerHandleTxApplier} and {@link
 * #anExpiredClosureEntryIsNotFolded} / {@link #aNotYetValidClosureEntryIsNotFolded} stop failing.
 */
final class Regression_lslot_gateb_expired_closure_entry {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final byte[] INPUT = filled(32, 0xAA);

  // ---- (−) an expired closure entry -------------------------------------------

  @Test
  void anExpiredClosureEntryIsNotFolded(@TempDir Path dir) throws Exception {
    assertDecision(
        dir,
        EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
        Map.of(3, uint(EB_SLOT)), // invalid_hereafter == the EB slot ⇒ expired
        "a closure entry whose invalid_hereafter has passed at the EB's slot is invalid for the"
            + " whole network; Gate B must not measure it as FOLD");
  }

  // ---- (−) a not-yet-valid closure entry --------------------------------------

  @Test
  void aNotYetValidClosureEntryIsNotFolded(@TempDir Path dir) throws Exception {
    assertDecision(
        dir,
        EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
        Map.of(8, uint(EB_SLOT + 1)), // invalid_before still in the future
        "a closure entry that is not yet valid at the EB's slot must not be folded either");
  }

  // ---- (+) the boundary cases must still fold ---------------------------------

  @Test
  void aClosureEntryExpiringOneSlotLaterStillFolds(@TempDir Path dir) throws Exception {
    assertDecision(
        dir,
        EbFoldingBlockSink.Verdict.Decision.FOLD,
        Map.of(3, uint(EB_SLOT + 1)),
        "the interval is half-open — slot < invalid_hereafter is valid, and refusing it would be a"
            + " false-reject that costs a vote");
  }

  @Test
  void aClosureEntryInsideItsIntervalStillFolds(@TempDir Path dir) throws Exception {
    assertDecision(
        dir,
        EbFoldingBlockSink.Verdict.Decision.FOLD,
        Map.of(8, uint(EB_SLOT - 100), 3, uint(EB_SLOT + 100)),
        "a transaction whose interval contains the EB slot is valid");
  }

  @Test
  void aClosureEntryWithNoIntervalStillFolds(@TempDir Path dir) throws Exception {
    assertDecision(
        dir,
        EbFoldingBlockSink.Verdict.Decision.FOLD,
        Map.of(),
        "an unconstrained transaction is unaffected by the rule");
  }

  // ---- harness -----------------------------------------------------------------

  private static void assertDecision(
      Path dir,
      EbFoldingBlockSink.Verdict.Decision expected,
      Map<Integer, byte[]> validityKeys,
      String why)
      throws IOException {
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v =
          gate.validate(EB_SLOT, EB_HASH, List.of(spend(validityKeys)));

      assertEquals(expected, v.decision(), why);
    }
  }

  /** A standalone Dijkstra tx spending the seeded input, plus the case's validity keys. */
  private static byte[] spend(Map<Integer, byte[]> validityKeys) {
    Map<Integer, byte[]> fields = new HashMap<>(validityKeys);
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_800_000)));
    fields.put(2, uint(200_000));
    byte[] rawBody = DijkstraSubTxWire.body(fields);
    return DijkstraSubTxWire.tx3(rawBody, vkeyWitnessSet(Blake2b.hash256(rawBody)));
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(INPUT, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.flush(5);
    return store;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
