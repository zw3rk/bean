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
 * distributed under the Apache License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The N2C {@code GetLeiosCommittee} answer carries the REGISTERED key, not the consensus vote form:
 * 96 bytes below W49, 192 bytes (uncompressed, canonicalised) from W49 (upstream {@code
 * Query.hs:1008-1017} encodes each key with {@code rawEncodeFixedSized}). A 96-byte W49 answer
 * would fail the CLI's shape check and disagree with every upstream node.
 */
final class W42LedgerQueriesSeatsTest {

  private static final byte[] POOL = filled(28, 0x22);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PoolParameters paramsWithSlot(byte[] slot) {
    return new PoolParameters(
        0L,
        0L,
        new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
        Credential.keyHash(filled(28, 0x55)),
        List.of(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.of(slot));
  }

  private static PoolDistribution distribution() {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(POOL, filled(32, 0x44), 1, 1, 1_000L)), 1_000L);
  }

  private static LeiosParams params() {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 1, 1);
  }

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (+) Under W49 a keyed seat answers the canonical 192-byte registered key. */
  @Test
  void w49CommitteeSeatCarriesThe192ByteRegisteredKey() {
    BigInteger secret = BlsVote.secretKeyFromSeed(new byte[] {0x77});
    byte[] key192 = BlsVote.publicKeyW49(secret);
    // Garbage proof: seating must not verify one, and the answer carries no proof at all.
    byte[] slot =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(key192)
            .writeBytes(filled(96, 0x5E))
            .toByteArray();
    List<W42StakingQueries.Seat> seats =
        W42LedgerQueries.seats(distribution(), hex -> Optional.of(paramsWithSlot(slot)), params());
    assertEquals(1, seats.size());
    assertEquals(
        BlsVote.PUBLIC_KEY_SIZE_W49, seats.get(0).verificationKey().length, "uncompressed W49 key");
    assertArrayEquals(BlsVote.canonicalPublicKeyW49(key192), seats.get(0).verificationKey());
  }

  /** (+) Catch-note: below W49 the same query still answers the registered 96-byte key. */
  @Test
  void w42CommitteeSeatCarriesThe96ByteRegisteredKey() {
    LeiosPrototype.resetForTesting();
    try {
      BigInteger secret = BlsVote.secretKeyFromSeed(new byte[] {0x77});
      byte[] key96 = BlsVote.publicKey(secret);
      byte[] slot =
          new CborWriter()
              .writeArrayHeader(2)
              .writeBytes(key96)
              .writeBytes(
                  BlsVote.possessionProof(secret, LeiosPopDst.forPrototype(LeiosPrototype.W42)))
              .toByteArray();
      List<W42StakingQueries.Seat> seats =
          W42LedgerQueries.seats(
              distribution(), hex -> Optional.of(paramsWithSlot(slot)), params());
      assertEquals(1, seats.size());
      assertEquals(BlsVote.PUBLIC_KEY_SIZE, seats.get(0).verificationKey().length);
      assertArrayEquals(key96, seats.get(0).verificationKey());
    } finally {
      LeiosPrototype.arm(LeiosPrototype.W49);
    }
  }
}
