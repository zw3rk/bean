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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#119, live, 2nd decode gap): after the tag-24 fix the from-genesis fold still missed
 * ~9% of magic-164 blocks with {@code IllegalArgumentException: Praos header_body must have 10
 * fields (TPraos has 15)}. Cause: a Leios <b>EB-announcing ranking block</b> carries the EB
 * announcement in its {@code header_body} (CIP-0164 — the announcement rides in the header, not the
 * body), so its {@code header_body} has more than 10 fields, and the strict {@code
 * PraosHeader.decode} (which asserts exactly 10, else calls it TPraos-15) rejected it. The VRF cert
 * is still at field 5, so the nonce fold is unaffected — bean must read it leniently.
 *
 * <p>Fixed by folding from the network layer's lenient {@code BlockHeader} (which reads {@code
 * header_body} fields positionally, tolerating the variable Dijkstra header) via {@code
 * GenesisVrfReplay.advanceTrustedPraos}. This test drives the boot rebuild over the EXACT live
 * block form — <b>tag-24-wrapped, EB-announcing</b> Dijkstra RBs — crossing an epoch boundary:
 * every block must fold and epoch-1 η must be the evolved network nonce, not η₀.
 */
final class Regression_119_leios_announcing_rb_header_nonce_fold {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5; // window = ceil(4k/f) = 16

  private static final byte[] ETA0 = eta(0xE0);
  private static final byte[] OUT0 = vrf64(0x01);
  private static final byte[] OUT1 = vrf64(0x02);
  private static final byte[] OUTTAIL = vrf64(0x09);

  private static byte[] eta(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Dijkstra (arm-8) EB-announcing ranking block: the 12-field Leios {@code header_body} (the 10
   * Praos fields + {@code leios_certified} + a present {@code leios_announcement}, the only extended
   * arity upstream accepts) — the VRF cert stays at field 5 — then the six segwit body segments. Wrapped in the BlockFetch tag-24 wrapper, as fetched blocks are
   * stored.
   */
  private static byte[] announcingFetched(long slot, byte[] vrfOutput) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // [header_body, body_signature]
            .writeArrayHeader(12) // header_body: 10 Praos + the 2 Leios extension fields
            .writeUInt(0) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(fill(32, 0xC0)) // 3 issuer_vkey
            .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(vrfOutput) // 5 vrf_cert = [output, proof]
            .writeBytes(fill(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(fill(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(fill(32, 0x55)) // 8 operational_cert
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(fill(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version
            .writeBool(false) // 10 leios_certified
            .writeArrayHeader(2) // 11 leios_announcement = [announced_eb, announced_eb_size]
            .writeBytes(fill(32, 0xEB))
            .writeUInt(4096)
            .writeBytes(fill(448, 0x77)) // body_signature
            .toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8) // Dijkstra arm
            .writeArrayHeader(7)
            .writeEncoded(header)
            .writeEncoded(emptyArr)
            .writeEncoded(emptyArr)
            .writeEncoded(emptyMap)
            .writeEncoded(emptyArr)
            .writeNull()
            .writeNull()
            .toByteArray();
    return new CborWriter().writeCborInCbor(block).toByteArray(); // BlockFetch tag-24 wrapper
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void tag24WrappedAnnouncingRbsFoldOnTheBootRebuild(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, announcingFetched(10, OUT0)); // epoch 0, pre-freeze
      addStored(db, 1, 50, announcingFetched(50, OUT1)); // epoch 0, pre-freeze
      addStored(db, 2, 130, announcingFetched(130, OUTTAIL)); // epoch 1

      byte[] networkEta1 =
          new Nonce(ETA0)
              .combine(Nonce.fromVrfOutput(OUT0))
              .combine(Nonce.fromVrfOutput(OUT1))
              .value();

      FromGenesisEpochNonce engine =
          new FromGenesisEpochNonce(ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> -1L);
      long folded = engine.rebuild(db);

      assertEquals(
          3L,
          folded,
          "#119 live fix: ALL EB-announcing (>10-field header_body) Dijkstra blocks fold (before:"
              + " strict PraosHeader.decode threw 'must have 10 fields (TPraos has 15)')");
      assertEquals(1, engine.currentEpoch());
      assertArrayEquals(
          networkEta1,
          engine.forEpoch(1),
          "epoch-1 η is the evolved network nonce — the announcing RBs' field-5 VRF folded");
      assertFalse(Arrays.equals(ETA0, engine.forEpoch(1)), "η is NOT stuck at the unevolved η₀");
    }
  }
}
