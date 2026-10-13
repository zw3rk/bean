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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * D1, at the two catch-up stores: a block whose {@code prev_hash} is the genesis marker (CBOR null,
 * or a zero-length byte string, which these stores read the same way) is refused before any header
 * is checked or folded. Both stores already refuse it; these tests show that the refusal comes
 * first, which the existing ones do not ({@code Regression_fs_w4_settled_catch_up_checks} breaks
 * the link with a block number gap and installs no header check; {@code
 * Regression_c20_genesis_prev_hash_does_not_link_onto_a_tip} covers the residue store with the
 * marker in second place).
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3): {@code prtlSeqChecks} ({@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:227-238}, the previous
 * hash comparison at {@code :233}) runs before the protocol transition that checks the header and
 * evolves the nonces ({@code eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/
 * Chain.hs:324-326}, then {@code :362-368}). A null prev_hash is {@code GenesisHash}, the last
 * applied hash only at the origin ({@code libs/cardano-protocol/src/Cardano/Protocol/TPraos/
 * BlockHeader.hs:132-138, 459-461}). The relays' revision (cardano-ledger-conway-1.22.1.0) has the
 * same rule ({@code Rules/Prtcl.hs:232-243}, {@code Rules/Chain.hs:323-325} then {@code :362-368},
 * {@code BHeader.hs:127-133, 454-456}).
 */
final class Regression_d1_genesis_prev_hash_reaches_no_header_check {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);
  private static final byte[] CBOR_NULL = {(byte) 0xf6};
  private static final byte[] CBOR_EMPTY_BYTES = {0x40};

  // --------------------------------------------------------------- the settled catch-up store

  @Test
  void aSettledBlockNamingTheGenesisIsRefusedBeforeAnyHeaderIsChecked(@TempDir Path dir) {
    List<byte[]> batch = linked(2);
    batch.add(blockWithPrev(3, 103, CBOR_NULL, 0x32));
    assertSettledBatchIsRefusedBeforeAnyCheck(dir, batch);
  }

  @Test
  void aSettledBlockWithAZeroLengthPrevHashIsRefusedBeforeAnyHeaderIsChecked(@TempDir Path dir) {
    List<byte[]> batch = linked(2);
    batch.add(blockWithPrev(3, 103, CBOR_EMPTY_BYTES, 0x32));
    assertSettledBatchIsRefusedBeforeAnyCheck(dir, batch);
  }

  @Test
  void theFirstSettledBlockNamingTheGenesisDoesNotExtendTheSnapshotPoint(@TempDir Path dir) {
    List<byte[]> batch = new ArrayList<>();
    batch.add(blockWithPrev(1, 101, CBOR_NULL, 0x30));
    assertSettledBatchIsRefusedBeforeAnyCheck(dir, batch);
  }

  /** (+) The valid neighbour: a linked batch has every header checked once, in order. */
  @Test
  void aLinkedSettledBatchHasEveryHeaderCheckedAndIsStored(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      RecordingSink sink = new RecordingSink();
      List<Long> headers = new ArrayList<>();
      SettledCatchUpStore store = settledStore(db, sink, new AtomicInteger(), headers);

      store.applyAndStore(linked(3));

      assertEquals(List.of(1L, 2L, 3L), headers, "each header is checked once, in chain order");
      assertEquals(3, db.tip().map(StoredBlock::blockNo).orElse(0L), "the batch is stored");
      assertEquals(3, sink.applied.size(), "the batch is folded");
      assertEquals(0, store.chainLinkViolations());
    }
  }

  private static void assertSettledBatchIsRefusedBeforeAnyCheck(Path dir, List<byte[]> batch) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      RecordingSink sink = new RecordingSink();
      AtomicInteger bodies = new AtomicInteger();
      List<Long> headers = new ArrayList<>();
      SettledCatchUpStore store = settledStore(db, sink, bodies, headers);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(batch),
          "a block that names the genesis does not extend the snapshot point or a block");

      assertEquals(List.of(), headers, "no header was checked before the refusal");
      assertEquals(0, bodies.get(), "no body was checked before the refusal");
      assertTrue(db.tip().isEmpty(), "nothing of the batch is stored");
      assertTrue(sink.applied.isEmpty(), "nothing of the batch is folded");
      assertEquals(0, store.storedBlocks());
    }
  }

  private static SettledCatchUpStore settledStore(
      ChainDb db, RecordingSink sink, AtomicInteger bodies, List<Long> headers) {
    return new SettledCatchUpStore(
        db,
        SNAPSHOT,
        new SettledCatchUpStore.Checks(
            (block, header) -> bodies.incrementAndGet(),
            header -> headers.add(header.blockNo()),
            null,
            SettledCatchUpWiring.applier(db, sink)),
        point -> true,
        () -> null,
        () -> {});
  }

  // ------------------------------------------------------------------------- the residue store

  @Test
  void theFirstResidueBlockNamingTheGenesisIsRefusedBeforeItsHeaderIsFolded(@TempDir Path dir)
      throws Exception {
    assertResidueBlockIsRefusedBeforeTheFold(dir, blockWithPrev(1, 101, CBOR_NULL, 0x30));
  }

  @Test
  void aResidueBlockWithAZeroLengthPrevHashIsRefusedBeforeItsHeaderIsFolded(@TempDir Path dir)
      throws Exception {
    assertResidueBlockIsRefusedBeforeTheFold(dir, blockWithPrev(1, 101, CBOR_EMPTY_BYTES, 0x30));
  }

  private static void assertResidueBlockIsRefusedBeforeTheFold(Path dir, byte[] block)
      throws Exception {
    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(
              null,
              0,
              rawBase,
              overlay,
              new LedgerPoint(SNAPSHOT.slotNo(), SNAPSHOT.hash()),
              2160,
              null);
      ResidueLedgerStore store =
          new ResidueLedgerStore(
              chainDb,
              lsm,
              blocks -> 0L, // the synthetic blocks carry no transactions
              raw -> noncesFolded.incrementAndGet(),
              SNAPSHOT);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(block)),
          "a block that names the genesis does not extend the snapshot point");

      assertEquals(0, noncesFolded.get(), "the refused block's header never reaches the fold");
      assertEquals(0, store.storedBlocks(), "nothing was stored");
      assertTrue(chainDb.tip().isEmpty(), "the chain store is untouched");
    }
  }

  // ---------------------------------------------------------------------------------- blocks

  /** {@code n} linked blocks after the snapshot point (blocks 1..n at slots 101..). */
  private static List<byte[]> linked(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  /**
   * As {@link SyntheticConwayChain#block}, with the header's {@code prev_hash} field written as the
   * given CBOR item, so a test can choose null or a zero-length byte string.
   */
  private static byte[] blockWithPrev(long blockNo, long slot, byte[] prevHashItem, int vrf) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo) // 0 block number
            .writeUInt(slot) // 1 slot
            .writeEncoded(prevHashItem) // 2 prev hash
            .writeBytes(ISSUER) // 3 issuer vkey
            .writeBytes(SyntheticConwayChain.filled(32, 0x22)) // 4 vrf vkey
            .writeArrayHeader(2) // 5 vrf cert = [output, proof]
            .writeBytes(SyntheticConwayChain.filled(64, vrf))
            .writeBytes(SyntheticConwayChain.filled(80, 0x44))
            .writeUInt(1) // 6 block body size
            .writeBytes(SyntheticConwayChain.filled(32, 0xEE)) // 7 block body hash
            .writeArrayHeader(4) // 8 operational cert
            .writeBytes(SyntheticConwayChain.filled(32, 0x55))
            .writeUInt(3)
            .writeUInt(0)
            .writeBytes(SyntheticConwayChain.filled(64, 0x66))
            .writeArrayHeader(2) // 9 protocol version
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(SyntheticConwayChain.filled(448, 0x77)) // kes signature
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.blockArm())
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0) // transaction bodies
        .writeArrayHeader(0) // transaction witness sets
        .writeMapHeader(0) // auxiliary data
        .writeArrayHeader(0) // invalid transactions
        .toByteArray();
  }
}
