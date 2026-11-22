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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: three Leios decoders let a <b>peer-declared</b> count drive an allocation or a loop
 * bound without first checking it against a cap. Every sibling Leios decoder already gates the count
 * ({@code LeiosCbor.readByteList/readHashList}, {@code EndorserBlock.decode}, {@code
 * DemoLeiosFetch.requireDeclaredCount}); these three did not.
 *
 * <ol>
 *   <li><b>{@code LeiosFetch.readByteList}/{@code readIntList}</b> capped only the {@link
 *       java.util.ArrayList}'s <em>initial capacity</em> ({@code new ArrayList<>((int)
 *       Math.min(len, 1 << 16))}) and then looped over the full declared {@code len}. Capping the
 *       initial capacity is not a bound: a hostile upstream peer (bean dials the Leios network under
 *       {@code --leios-produce}) sends {@code MsgMultiBlockRequest = [0, [N, …]]} or {@code
 *       MsgBlockTxsRequest = [3, ebHash, [N, …]]} declaring {@code N} huge followed by a stream of
 *       1-byte empty byte-strings / small uints, and the list grows to {@code N} entries anyway
 *       (~400 MB at 2^24). Worse, {@code MuxChannel.receive} re-runs the decoder from the message
 *       start on <em>every</em> arriving SDU, so the oversized list is rebuilt once per SDU — O(n²)
 *       CPU — before the 16 MiB channel reassembly cap finally tears the channel down.
 *   <li><b>{@code LeiosCertificate.decode}</b> pre-sized {@code new ArrayList<>((int) pCount)} /
 *       {@code ((int) npCount)} to the RAW declared array/map count: a ~5-byte CBOR header declaring
 *       ~2^28 allocates a ~2 GB {@code Object[]} on sight ({@link OutOfMemoryError}), and a count
 *       near 2^31 narrows through {@code (int)} to a NEGATIVE capacity ({@link
 *       IllegalArgumentException}). Latent (no {@code src/main} caller today — production builds the
 *       cert by constructor and the on-chain wire uses the safe 2-element {@code LeiosCert.decode}),
 *       so it is bounded rather than deleted: this is the CIP-0164 Appendix B codec the wire freeze
 *       will use.
 *   <li><b>{@code DemoLeiosNotify.decode} case 4</b> (the votes batch) was unbounded in count,
 *       protected only by {@code MuxChannel.scanItem}'s whole-item pre-scan — the codec's own safety
 *       must not be a property of its caller.
 * </ol>
 *
 * <p>RED against the pre-fix code: every "…AboveTheCap" case decodes successfully (or throws the
 * wrong thing — {@code CborUnderflowException} when no items follow, {@link
 * IllegalArgumentException} for the negative capacity) instead of refusing the declared count. The
 * positive cases pin that a legitimate count — including the exact cap — still decodes, so the fix
 * does not narrow what a conformant peer may send.
 */
final class Regression_leios_declared_count_allocation_bomb {

  /** The shared Leios decoded-list ceiling ({@code LeiosCbor.MAX_LIST_ITEMS}). */
  private static final int CAP = 65_536;

  private static byte[] hash32(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed * 31 + i);
    }
    return h;
  }

  // ---- LeiosFetch.readByteList (MsgMultiBlockRequest / MsgBlock / MsgBlockTxs) ---------------

  /**
   * The attack proper: the declared count is one above the cap AND the items follow, so the pre-fix
   * "initial capacity" clamp does nothing — the list still grows to the declared count.
   */
  @Test
  @Timeout(60)
  void byteListDeclaredCountAboveTheCapIsRejectedEvenWhenTheItemsFollow() {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0).writeArrayHeader(CAP + 1);
    for (int i = 0; i <= CAP; i++) {
      w.writeBytes(new byte[0]); // a 1-byte empty byte-string per declared entry
    }
    byte[] bomb = w.toByteArray();

    ProtocolException ex = assertThrows(ProtocolException.class, () -> LeiosFetch.decode(bomb));
    assertTrue(ex.getMessage().contains("list too large"), ex.getMessage());
  }

  /**
   * The amplification shape: the count is refused <em>before</em> any item is read, so a handful of
   * bytes can no longer buy an allocation or a loop. Pre-fix this reached the loop and surfaced as a
   * {@code CborUnderflowException} — which {@code MuxChannel.receive} treats as "wait for more
   * SDUs", re-running the whole decode on every arriving SDU.
   */
  @Test
  void byteListDeclaredCountIsRejectedBeforeAnyItemIsRead() {
    byte[] bomb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1L << 24) // ~16M declared entries, zero supplied
            .toByteArray();
    assertTrue(bomb.length < 16, "the whole bomb is a handful of bytes: " + bomb.length);

    ProtocolException ex = assertThrows(ProtocolException.class, () -> LeiosFetch.decode(bomb));
    assertTrue(ex.getMessage().contains("list too large"), ex.getMessage());
  }

  /** Positive: a legitimate request round-trips, and the exact cap is still accepted. */
  @Test
  @Timeout(60)
  void byteListDecodesLegitimateCountsIncludingTheExactCap() {
    LeiosFetch.MultiBlockRequest small =
        new LeiosFetch.MultiBlockRequest(List.of(hash32(1), hash32(2)));
    LeiosFetch.MultiBlockRequest back =
        assertInstanceOf(
            LeiosFetch.MultiBlockRequest.class, LeiosFetch.decode(small.encode()));
    assertEquals(2, back.ebHashes().size());

    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0).writeArrayHeader(CAP);
    for (int i = 0; i < CAP; i++) {
      w.writeBytes(new byte[0]);
    }
    LeiosFetch.MultiBlockRequest atCap =
        assertInstanceOf(
            LeiosFetch.MultiBlockRequest.class, LeiosFetch.decode(w.toByteArray()));
    assertEquals(CAP, atCap.ebHashes().size());
  }

  // ---- LeiosFetch.readIntList (MsgBlockTxsRequest) -------------------------------------------

  @Test
  @Timeout(60)
  void indexListDeclaredCountAboveTheCapIsRejectedEvenWhenTheItemsFollow() {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3)
            .writeBytes(hash32(7))
            .writeArrayHeader(CAP + 1);
    for (int i = 0; i <= CAP; i++) {
      w.writeUInt(0); // a 1-byte uint per declared entry
    }
    byte[] bomb = w.toByteArray();

    ProtocolException ex = assertThrows(ProtocolException.class, () -> LeiosFetch.decode(bomb));
    assertTrue(ex.getMessage().contains("list too large"), ex.getMessage());
  }

  @Test
  void indexListDeclaredCountIsRejectedBeforeAnyItemIsRead() {
    byte[] bomb =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3)
            .writeBytes(hash32(7))
            .writeArrayHeader(1L << 24)
            .toByteArray();
    ProtocolException ex = assertThrows(ProtocolException.class, () -> LeiosFetch.decode(bomb));
    assertTrue(ex.getMessage().contains("list too large"), ex.getMessage());
  }

  /** Positive: a real index request (the freshest-first fetch shape) still decodes. */
  @Test
  void indexListDecodesALegitimateRequest() {
    LeiosFetch.BlockTxsRequest req = new LeiosFetch.BlockTxsRequest(hash32(7), List.of(0, 3, 1000));
    LeiosFetch.BlockTxsRequest back =
        assertInstanceOf(LeiosFetch.BlockTxsRequest.class, LeiosFetch.decode(req.encode()));
    assertEquals(List.of(0, 3, 1000), back.indices());
  }

  // ---- LeiosCertificate.decode --------------------------------------------------------------

  /**
   * The negative-capacity half: a count near 2^31 narrowed through {@code (int)} to a negative
   * pre-size, so {@code new ArrayList<>(negative)} threw {@link IllegalArgumentException} straight
   * out of a wire decoder. It must be refused as a protocol/CBOR fault instead.
   */
  @Test
  void certificatePersistentVoterCountNear2Pow31IsRejectedNotNarrowedToANegativeCapacity() {
    byte[] bomb =
        new CborWriter()
            .writeArrayHeader(5)
            .writeBytes(new byte[8]) // election_id
            .writeBytes(hash32(4)) // endorser_block_hash
            .writeArrayHeader(2_147_400_000L) // persistent_voters: (int) ⇒ NEGATIVE capacity
            .toByteArray();
    assertTrue(bomb.length < 64, "the whole bomb is a handful of bytes: " + bomb.length);

    CborException ex = assertThrows(CborException.class, () -> LeiosCertificate.decode(bomb));
    assertTrue(ex.getMessage().contains("persistent_voters"), ex.getMessage());
  }

  /** The over-cap half, with the entries actually supplied so no underflow masks the defect. */
  @Test
  @Timeout(60)
  void certificatePersistentVoterCountAboveTheCapIsRejected() {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(5)
            .writeBytes(new byte[8])
            .writeBytes(hash32(4))
            .writeArrayHeader(CAP + 1);
    for (int i = 0; i <= CAP; i++) {
      w.writeUInt(0);
    }
    byte[] bomb = w.toByteArray();

    CborException ex = assertThrows(CborException.class, () -> LeiosCertificate.decode(bomb));
    assertTrue(ex.getMessage().contains("persistent_voters"), ex.getMessage());
  }

  /**
   * The same for the non-persistent signer <em>map</em> count. Deliberately probed just above the cap
   * and near 2^31 rather than at ~2^28: pre-fix, a ~2^28 declared count really does exhaust the heap
   * (verified — it killed the Gradle test executor with "Java heap space"), which would abort the
   * whole suite instead of reporting one failure. These two shapes pin the same defect without
   * wedging the JVM.
   */
  @Test
  @Timeout(60)
  void certificateNonPersistentVoterCountAboveTheCapIsRejected() {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(5)
            .writeBytes(new byte[8])
            .writeBytes(hash32(4))
            .writeArrayHeader(0) // persistent_voters: []
            .writeMapHeader(CAP + 1);
    for (int i = 0; i <= CAP; i++) {
      w.writeBytes(new byte[28]).writeBytes(new byte[48]); // pool_id => leios_bls_signature
    }
    byte[] bomb = w.toByteArray();

    CborException ex = assertThrows(CborException.class, () -> LeiosCertificate.decode(bomb));
    assertTrue(ex.getMessage().contains("nonpersistent_voters"), ex.getMessage());
  }

  @Test
  void certificateNonPersistentVoterCountNear2Pow31IsRejectedNotNarrowedToANegativeCapacity() {
    byte[] bomb =
        new CborWriter()
            .writeArrayHeader(5)
            .writeBytes(new byte[8])
            .writeBytes(hash32(4))
            .writeArrayHeader(0)
            .writeMapHeader(2_147_400_000L) // (int) ⇒ NEGATIVE capacity pre-fix
            .toByteArray();

    CborException ex = assertThrows(CborException.class, () -> LeiosCertificate.decode(bomb));
    assertTrue(ex.getMessage().contains("nonpersistent_voters"), ex.getMessage());
  }

  /** Positive: a real quorum certificate still round-trips through the bounded decoder. */
  @Test
  void certificateStillRoundTripsALegitimateQuorumCertificate() {
    LeiosCertificate cert =
        new LeiosCertificate(
            new byte[8],
            hash32(4),
            List.of(1, 2, 100),
            List.of(new LeiosCertificate.NonPersistentSigner(new byte[28], new byte[48])),
            new byte[48]);
    assertEquals(cert, LeiosCertificate.decode(cert.encode()));
  }

  // ---- DemoLeiosNotify.decode case 4 (votes) -------------------------------------------------

  @Test
  void demoNotifyVoteBatchCountAboveTheCapIsRejected() {
    byte[] bomb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(4)
            .writeArrayHeader(DemoLeiosNotify.MAX_VOTES + 1L)
            .toByteArray();

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DemoLeiosNotify.decode(bomb));
    assertTrue(ex.getMessage().contains("vote limit exceeded"), ex.getMessage());
  }

  /** Positive: the singleton batch the live testnet actually sends still decodes. */
  @Test
  void demoNotifyStillDecodesTheSingletonVoteBatchTheTestnetSends() {
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(hash32(9), 3, flaggedSig())));
    DemoLeiosNotify.Votes back =
        assertInstanceOf(DemoLeiosNotify.Votes.class, DemoLeiosNotify.decode(votes.encode()));
    assertEquals(1, back.votes().size());
    assertEquals(3, back.votes().getFirst().voterId());
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
