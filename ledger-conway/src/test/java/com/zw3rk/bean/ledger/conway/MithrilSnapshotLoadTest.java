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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Characterise bean's snapshot loaders against a <b>real Mithril-downloaded Preview snapshot</b>
 * (the UTxO-HD {@code utxohd-mem} flavor cardano-node 11.x writes: {@code <slot>/{meta, state,
 * tables}}). Gated on a snapshot being present under {@code db/} (skipped in CI; produced by {@code
 * make snapshot}). Proves {@link SnapshotLoader#loadProtocolParams} and {@link
 * SnapshotLoader#loadUtxo} parse the live format, and reports the MemPack {@code TxOut} tag
 * distribution that the N2C {@code query utxo} re-encoder must handle.
 */
final class MithrilSnapshotLoadTest {

  /**
   * Find the newest {@code db/<net>/db/ledger/<slot>} dir that has both {@code state + tables}.
   * Gradle runs tests with the working directory set to the module dir, so probe the repo root from
   * there ({@code db}, {@code ../db}, {@code ../../db}) or an explicit {@code -Dsnapshot.db=<dir>}.
   */
  private static Optional<Path> findSnapshot() {
    Path root = null;
    String override = System.getProperty("snapshot.db");
    for (Path candidate :
        override != null
            ? new Path[] {Path.of(override)}
            : new Path[] {Path.of("db"), Path.of("..", "db"), Path.of("..", "..", "db")}) {
      if (Files.isDirectory(candidate)) {
        root = candidate;
        break;
      }
    }
    if (root == null) {
      return Optional.empty();
    }
    try (Stream<Path> nets = Files.list(root)) {
      return nets.map(net -> net.resolve("db").resolve("ledger"))
          .filter(Files::isDirectory)
          .flatMap(
              ledger -> {
                try {
                  return Files.list(ledger);
                } catch (IOException e) {
                  return Stream.empty();
                }
              })
          .filter(
              snap ->
                  Files.isRegularFile(snap.resolve("state"))
                      && Files.isRegularFile(snap.resolve("tables")))
          // newest slot last → pick the max by the numeric directory name.
          .max(Comparator.comparingLong(p -> Long.parseLong(p.getFileName().toString())));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  @Test
  void loadsRealMithrilSnapshot() throws IOException {
    Optional<Path> found = findSnapshot();
    Assumptions.assumeTrue(
        found.isPresent(), "no Mithril snapshot under db/ (run `make snapshot`)");
    Path snap = found.get();

    // state → Conway protocol parameters (the 31-field deployed layout).
    ProtocolParams pp =
        SnapshotLoader.loadProtocolParams(Files.readAllBytes(snap.resolve("state")));
    System.out.printf(
        "[MithrilSnapshotLoadTest] %s%n  pparams: minFeeA=%d minFeeB=%d keyDeposit=%d "
            + "poolDeposit=%d maxTxSize=%d coinsPerUtxoByte=%d%n",
        snap,
        pp.minFeeA(),
        pp.minFeeB(),
        pp.keyDeposit(),
        pp.poolDeposit(),
        pp.maxTxSize(),
        pp.coinsPerUtxoByte());
    assertTrue(pp.minFeeA() > 0 && pp.minFeeB() > 0, "minFee params should be positive");
    assertTrue(pp.poolDeposit() > 0, "pool deposit should be positive (Preview = 500 ADA)");

    // The snapshot's chain point (headerState tip) — bean follows the network from here, not
    // genesis. The decoded slot must equal the snapshot directory name (the built-in oracle).
    byte[] stateBytes = Files.readAllBytes(snap.resolve("state"));
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes);
    assertNotNull(point, "a near-tip snapshot has a chain point");
    long dirSlot = Long.parseLong(snap.getFileName().toString());
    System.out.printf(
        "[MithrilSnapshotLoadTest] chain point: slot=%d hash=%s (dir slot=%d)%n",
        point.slot(), HexFormat.of().formatHex(point.hash()), dirSlot);
    assertEquals(dirSlot, point.slot(), "loadChainPoint slot must match the snapshot dir name");
    assertEquals(32, point.hash().length, "block hash is 32 bytes");

    // tables → the UTxO map; assert non-empty and report the MemPack TxOut tag distribution.
    Map<Transaction.Input, UtxoEntry> utxo = SnapshotLoader.loadUtxo(snap.resolve("tables"));
    assertTrue(utxo.size() > 0, "UTxO should be non-empty");
    long[] tags = tagDistribution(snap.resolve("tables"));
    System.out.printf(
        "[MithrilSnapshotLoadTest] UTxO entries=%d  MemPack TxOut tags: "
            + "0(addr+val)=%d 1(+dh)=%d 2(ada28)=%d 3(ada28+dh)=%d 4(+datum)=%d 5(+script)=%d%n",
        utxo.size(), tags[0], tags[1], tags[2], tags[3], tags[4], tags[5]);

    // Spot-check one entry decoded sensibly (coin > 0, a payment credential present).
    UtxoEntry sample = utxo.values().stream().filter(e -> e.coin() > 0).findFirst().orElseThrow();
    assertNotNull(sample, "expected at least one positive-coin entry");
    assertTrue(sample.coin() > 0);
  }

  /**
   * Re-scan the {@code tables} file counting the first MemPack byte (the TxOut constructor tag),
   * and print one hex sample per tag (the exact byte layout the re-encoder must parse).
   */
  private static long[] tagDistribution(Path tables) throws IOException {
    long[] tags = new long[8];
    String[] sample = new String[8];
    HexFormat hex = HexFormat.of();
    try (Arena arena = Arena.ofConfined();
        FileChannel ch = FileChannel.open(tables, StandardOpenOption.READ)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
      CborReader r = new CborReader(seg);
      r.readArrayHeader(); // array(1) wrapping the map
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        r.readByteString(); // MemPack TxIn key
        MemorySegment value = r.readByteString(); // MemPack TxOut
        int tag = value.get(ValueLayout.JAVA_BYTE, 0) & 0xFF;
        if (tag < tags.length) {
          tags[tag]++;
          if (sample[tag] == null) {
            int len = (int) Math.min(value.byteSize(), 140);
            byte[] bs = new byte[len];
            MemorySegment.copy(value, ValueLayout.JAVA_BYTE, 0, bs, 0, len);
            sample[tag] = hex.formatHex(bs);
          }
        }
      }
    }
    for (int t = 0; t < sample.length; t++) {
      if (sample[t] != null) {
        System.out.printf("[MithrilSnapshotLoadTest] sample tag %d: %s%n", t, sample[t]);
      }
    }
    return tags;
  }
}
