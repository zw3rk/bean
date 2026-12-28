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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.PlutusLanguageTag;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Function;

/**
 * Build a {@link RawUtxoStore} from a UTxO-HD snapshot {@code tables} file — the Stage-3 bootstrap
 * of the off-heap UTxO (ADR-0010).
 *
 * <p>The {@code tables} file is {@code array(1)} wrapping a CBOR map of {@code byteString(MemPack
 * TxIn) => byteString(MemPack TxOut)}. We stream that map once: each MemPack {@code TxOut} is
 * re-encoded to its Conway CBOR ({@link MemPackTxOut#toConwayTxOut} — the very bytes {@code query
 * utxo} returns), and each MemPack {@code TxIn} key parsed to {@code (txId, ix)}. The entries feed
 * {@link RawUtxoStore#build}, which streams the values to {@code utxo.dat} and sorts the index — so
 * the heap holds only the small fixed index records, never the whole UTxO.
 */
public final class RawUtxoBootstrap {

  private RawUtxoBootstrap() {}

  /**
   * Build a store at {@code dir} from {@code tables}, re-encoding each MemPack TxOut to Conway CBOR
   * for the given {@code networkId} (0 testnet / 1 mainnet).
   */
  public static RawUtxoStore fromTables(Path tables, int networkId, Path dir) throws IOException {
    return fromTables(tables, networkId, dir, SnapshotLoader.tablesEncodingV3(tables));
  }

  /**
   * As {@link #fromTables(Path, int, Path)}, with the CompactValue rep layout chosen by the caller:
   * {@code compactValueV3} for a snapshot-encoding-v3 {@code tables} (cardano-node 12.0.0's
   * sequential rep), {@code false} for the legacy v1/v2 flat rep. The three-argument form derives
   * the flag from the sibling {@code state} version header (see {@link
   * SnapshotLoader#tablesEncodingV3(Path)}), defaulting to legacy when there is none.
   */
  public static RawUtxoStore fromTables(
      Path tables, int networkId, Path dir, boolean compactValueV3)
      throws IOException {
    return fromTables(
        tables,
        dir,
        v ->
            MemPackTxOut.toConwayTxOut(
                v, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA, compactValueV3));
  }

  /**
   * As {@link #fromTables(Path, int, Path)} but with a caller-supplied transform of each MemPack
   * TxOut segment to stored value bytes — a seam so tests can drive the scan/build glue with
   * synthetic values, independent of the MemPack TxOut format.
   */
  static RawUtxoStore fromTables(Path tables, Path dir, Function<MemorySegment, byte[]> valueFn)
      throws IOException {
    try (Arena arena = Arena.ofConfined();
        FileChannel ch = FileChannel.open(tables, StandardOpenOption.READ)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
      CborReader r = new CborReader(seg);
      r.readArrayHeader(); // array(1) wrapping the map
      long n = r.readMapHeader();
      boolean indef = n < 0;
      // A lazy iterator over the mmap'd map: build() pulls one (key, value) at a time so only the
      // current value is materialised — the mapped `tables` stays the backing store until build
      // copies each value into utxo.dat. hasNext() is cached so a definite map never reads a break
      // and an indefinite map consumes exactly one break per element.
      Iterator<RawUtxoStore.Entry> entries =
          new Iterator<>() {
            private long i = 0;
            private Boolean has;

            @Override
            public boolean hasNext() {
              if (has == null) {
                has = indef ? !r.tryReadBreak() : i < n;
              }
              return has;
            }

            @Override
            public RawUtxoStore.Entry next() {
              if (!hasNext()) {
                throw new NoSuchElementException();
              }
              byte[] key = CborSegments.bytes(r.readByteString()); // MemPack TxIn
              MemorySegment value = r.readByteString(); // MemPack TxOut (mmap slice)
              i++;
              has = null;
              return new RawUtxoStore.Entry(txIdOf(key), ixOf(key), valueFn.apply(value));
            }
          };
      return RawUtxoStore.build(dir, entries);
    }
  }

  /**
   * Build a store at {@code dir} from a Shelley-genesis {@code initialFunds} UTxO seed — the
   * snapshot-less bootstrap for a fresh {@code create-testnet-data} net (e.g. the magic-164 Leios
   * testnet, which has no Mithril snapshot to load tables from). Each {@link
   * GenesisUtxo.ShelleyEntry} contributes its {@code (txId, ix)} key and its Conway TxOut CBOR
   * ({@link GenesisUtxo.ShelleyEntry#conwayTxOut} — the same {@code {0: address, 1: coin}} bytes
   * {@code query utxo} returns). {@link RawUtxoStore#build} streams the values to {@code utxo.dat}
   * and sorts the index, so this stays off-heap exactly like {@link #fromTables}: the heap holds
   * only the small fixed index records, never the genesis UTxO set itself. The off-heap-LSM
   * successor to the retired heap {@code SnapshotUtxo.fromGenesis} (ADR-0022 — LSM is the sole UTxO
   * path).
   */
  public static RawUtxoStore fromGenesis(List<GenesisUtxo.ShelleyEntry> genesis, Path dir)
      throws IOException {
    Iterator<RawUtxoStore.Entry> entries =
        genesis.stream()
            .map(e -> new RawUtxoStore.Entry(e.txId(), e.outputIndex(), e.conwayTxOut()))
            .iterator();
    return RawUtxoStore.build(dir, entries);
  }

  // A MemPack TxIn key is the 32-byte tx id followed by the big-endian TxIx. Mirrors the parsing in
  // SnapshotUtxo; Stage 4 collapses the two onto one store so this lives in a single place.

  private static byte[] txIdOf(byte[] key) {
    requireTxInShape(key);
    return Arrays.copyOf(key, 32);
  }

  /**
   * ZD187: an upstream MemPack TxIn is exactly 34 bytes, a 32-byte tx id plus a Word16 index
   * (cardano-ledger BaseTypes.hs:925-928, TxIn.hs:73-78). A shorter key used to be zero-padded
   * into a fabricated tx id; a longer one is not a TxIn. Either is a corrupt table, so the
   * bootstrap fails.
   */
  static void requireTxInShape(byte[] key) {
    if (key.length != 34) {
      throw new IllegalArgumentException(
          "corrupt UTxO table: a MemPack TxIn key is exactly 34 bytes, got " + key.length);
    }
  }

  private static long ixOf(byte[] key) {
    long ix = 0;
    for (int b = 32; b < key.length; b++) {
      ix = (ix << 8) | (key[b] & 0xFF);
    }
    return ix;
  }
}
