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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class EtaDiagnosticsTest {

  @Test
  void nonceStateOwnsAndReturnsDefensiveCopies() {
    byte[] candidate = fill(32, 3);
    EtaDiagnostics.NonceState state =
        new EtaDiagnostics.NonceState(
            fill(32, 1), fill(32, 2), candidate, fill(32, 4), fill(32, 5));

    candidate[0] = 99;
    byte[] returned = state.candidate();
    returned[1] = 88;

    assertNotEquals(99, state.candidate()[0]);
    assertNotEquals(88, state.candidate()[1]);
  }

  @Test
  void pureFoldAdvancesAndComputesTheNextNonce() {
    EtaDiagnostics.NonceState before =
        new EtaDiagnostics.NonceState(
            fill(32, 1), fill(32, 2), fill(32, 3), fill(32, 4), fill(32, 5));

    EtaDiagnostics.NonceState after =
        EtaDiagnostics.applyBlock(before, fill(64, 9), fill(32, 7), 10, 100, 20);

    assertFalse(java.util.Arrays.equals(before.evolving(), after.evolving()));
    assertArrayEquals(fill(32, 7), after.lab());
    assertFalse(java.util.Arrays.equals(new byte[0], EtaDiagnostics.nextEpochNonce(after)));
  }

  @Test
  void absentCheckpointIsEmpty(@TempDir Path dir) {
    assertFalse(EtaDiagnostics.readCheckpoint(dir.resolve("missing")).isPresent());
  }

  @Test
  void scheduleProbeBannerPreservesNormalizedRatioRendering() {
    assertEquals(
        "η-probe: η=0102 slots [10,20) f=Ratio[numerator=1, denominator=20] σ=3/5",
        EtaDiagnostics.scheduleProbeBanner(
            new byte[] {1, 2},
            10,
            20,
            BigInteger.valueOf(6),
            BigInteger.TEN,
            BigInteger.valueOf(2),
            BigInteger.valueOf(40)));
  }

  @Test
  void refoldOwnsContinuationBytesAndHandlesAnEmptyImmutableStore(@TempDir Path dir)
      throws Exception {
    initializeEmptyStore(dir);
    byte[] previous = fill(32, 7);
    byte[] vrf = fill(64, 8);
    byte[] hash = fill(32, 9);
    var header = new EtaDiagnostics.HeaderContribution(7, 42, previous, vrf, hash);
    previous[0] = 0;
    vrf[0] = 0;
    hash[0] = 0;

    var request =
        new EtaDiagnostics.RefoldRequest(dir, fill(32, 1), 100, 10, 0.05, 10, List.of(header));
    var result = EtaDiagnostics.refold(request);

    assertEquals(0, result.storedBlocksFolded());
    assertEquals(1, result.continuationHeadersFolded());
    assertEquals(42, result.tipSlot());
    assertArrayEquals(fill(32, 9), result.tipHash());
    assertNotEquals(0, header.previousHash()[0]);
  }

  @Test
  void streamingRefoldReportsTheStoreBeforeOpeningAnO1PeerStream(@TempDir Path dir)
      throws Exception {
    initializeEmptyStore(dir);
    List<String> events = new ArrayList<>();
    var request = new EtaDiagnostics.RefoldRequest(dir, fill(32, 1), 100, 10, 0.05, 10, List.of());
    var header =
        new EtaDiagnostics.HeaderContribution(7, 42, fill(32, 7), fill(64, 8), fill(32, 9));
    var observer =
        new EtaDiagnostics.RefoldObserver() {
          @Override
          public void onTransition(EtaDiagnostics.Transition transition) {
            events.add("transition");
          }

          @Override
          public void onStoreFolded(EtaDiagnostics.RefoldResult stored) {
            events.add("store:" + stored.storedBlocksFolded());
          }
        };

    EtaDiagnostics.RefoldResult result =
        EtaDiagnostics.refoldStreaming(
            request,
            observer,
            sink -> {
              events.add("peer-open");
              sink.accept(header);
            });

    assertEquals(List.of("store:0", "peer-open"), events);
    assertEquals(1, result.continuationHeadersFolded());
    assertArrayEquals(fill(32, 9), result.tipHash());
  }

  @Test
  void refoldRejectsMalformedOrUnboundedInput(@TempDir Path dir) {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EtaDiagnostics.HeaderContribution(7, 0, new byte[31], new byte[64], new byte[32]));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EtaDiagnostics.RefoldRequest(dir, new byte[32], 0, 10, 0.05, 10, List.of()));
  }

  @Test
  void maxStoredBlocksCountsEveryVisitedBlockIncludingUnparsedEras(@TempDir Path dir)
      throws Exception {
    try (ImmutableDb db = new ImmutableDb(dir)) {
      db.append(0, 10, fill(32, 1), new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
      db.append(1, 20, fill(32, 2), new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
    }
    var request = new EtaDiagnostics.RefoldRequest(dir, fill(32, 1), 100, 10, 0.05, 1, List.of());

    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.refold(request));
  }

  @Test
  void refoldAdvancesAcrossAStoredPraosBlock(@TempDir Path dir) throws Exception {
    byte[] raw = Files.readAllBytes(blockFixture());
    BlockView block = BlockView.decode(raw);
    try (ImmutableDb db = new ImmutableDb(dir)) {
      db.append(0, block.header().slot(), block.headerHash(), block.headerCbor(), raw);
    }

    var result =
        EtaDiagnostics.refold(
            new EtaDiagnostics.RefoldRequest(
                dir, fill(32, 1), 100_000_000, 10, 0.05, 10, List.of()));

    assertEquals(1, result.storedBlocksFolded());
    assertEquals(block.header().slot(), result.tipSlot());
    assertArrayEquals(block.headerHash(), result.tipHash());
  }

  @Test
  void refoldExposesStructuredStoreAndPeerEpochTransitions(@TempDir Path dir) throws Exception {
    byte[] raw = Files.readAllBytes(blockFixture());
    BlockView block = BlockView.decode(raw);
    try (ImmutableDb db = new ImmutableDb(dir)) {
      db.append(4, block.header().slot(), block.headerHash(), block.headerCbor(), raw);
    }

    var stored =
        EtaDiagnostics.refold(
            new EtaDiagnostics.RefoldRequest(dir, fill(32, 1), 1, 10, 0.05, 10, List.of()));
    EtaDiagnostics.Transition storeTransition = stored.transitionDetails().getFirst();
    assertEquals(EtaDiagnostics.TransitionSource.STORE, storeTransition.source());
    assertEquals(4, storeTransition.blockNo().orElseThrow());
    assertTrue(storeTransition.legacyLine().contains(", block 4, store)"));
    byte[] exposed = storeTransition.nonce();
    exposed[0] ^= 1;
    assertFalse(java.util.Arrays.equals(exposed, storeTransition.nonce()));

    Path empty = Files.createDirectory(dir.resolve("empty"));
    initializeEmptyStore(empty);
    var peer =
        EtaDiagnostics.refold(
            new EtaDiagnostics.RefoldRequest(
                empty,
                fill(32, 1),
                100,
                10,
                0.05,
                10,
                List.of(
                    new EtaDiagnostics.HeaderContribution(
                        7, 142, fill(32, 7), fill(64, 8), fill(32, 9)))));
    EtaDiagnostics.Transition peerTransition = peer.transitionDetails().getFirst();
    assertEquals(EtaDiagnostics.TransitionSource.PEER, peerTransition.source());
    assertTrue(peerTransition.blockNo().isEmpty());
    assertEquals(
        "epoch "
            + peerTransition.epoch()
            + " → η="
            + HexFormat.of().formatHex(peerTransition.nonce())
            + " (first block: slot 142, peer)",
        peerTransition.legacyLine());
    assertEquals(List.of(peerTransition.legacyLine()), peer.transitions());
  }

  @Test
  void initialNonceHashesTheExactGenesisBytesAndOwnsTheInput() {
    byte[] rawGenesis = new byte[] {1, 2, 3, 4};
    byte[] expected = Blake2b.hash256(rawGenesis);

    byte[] nonce = EtaDiagnostics.initialNonce(rawGenesis);
    rawGenesis[0] = 9;
    nonce[0] = 9;

    assertArrayEquals(expected, EtaDiagnostics.initialNonce(new byte[] {1, 2, 3, 4}));
  }

  @Test
  void inspectImmutableReturnsABoundedDefensiveTipWithoutRefolding(@TempDir Path dir)
      throws Exception {
    initializeEmptyStore(dir);
    assertTrue(EtaDiagnostics.inspectImmutable(dir, 10).isEmpty());
    try (ImmutableDb db = new ImmutableDb(dir)) {
      db.append(4, 10, fill(32, 1), new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
      db.append(5, 20, fill(32, 2), new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
    }

    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.inspectImmutable(dir, 1));
    EtaDiagnostics.ImmutableTip tip = EtaDiagnostics.inspectImmutable(dir, 2).orElseThrow();
    byte[] exposed = tip.hash();
    exposed[0] = 99;

    assertEquals(2, tip.blocksVisited());
    assertEquals(20, tip.slot());
    assertEquals(5, tip.blockNo());
    assertArrayEquals(fill(32, 2), tip.hash());
  }

  @Test
  void inspectImmutableRejectsSymbolicLinkRoots(@TempDir Path dir) throws Exception {
    Path target = Files.createDirectory(dir.resolve("target"));
    Path alias = Files.createSymbolicLink(dir.resolve("alias"), target);

    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.inspectImmutable(alias, 10));
  }

  @Test
  void boundedImmutableReadsNeverWriteOrIndexPastTheLimit(@TempDir Path dir) throws Exception {
    Path store = Files.createDirectory(dir.resolve("store"));
    try (ImmutableDb db = new ImmutableDb(store)) {
      db.append(0, 10, fill(32, 1), new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
      db.append(1, 20, fill(32, 2), new byte[] {(byte) 0x80}, new byte[] {(byte) 0x82, 0, 0});
    }

    Map<String, String> indexedBefore = fileSnapshot(store);
    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.inspectImmutable(store, 1));
    assertEquals(indexedBefore, fileSnapshot(store));

    Files.delete(store.resolve("index"));
    Map<String, String> scanBefore = fileSnapshot(store);
    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.inspectImmutable(store, 1));
    assertEquals(scanBefore, fileSnapshot(store));
    assertFalse(Files.exists(store.resolve("index")));
  }

  @Test
  void boundedImmutableReadRejectsOversizedDeclaredIndexBeforeEntries(@TempDir Path dir)
      throws Exception {
    Path store = Files.createDirectory(dir.resolve("store"));
    Path index = store.resolve("index");
    try (var output =
        new java.io.DataOutputStream(
            new java.io.BufferedOutputStream(Files.newOutputStream(index)))) {
      output.writeInt(0x42454932);
      output.writeInt(2);
      output.writeInt(0);
      output.writeLong(0);
      output.writeLong(2);
      output.writeLong(-1);
      output.writeInt(2);
    }
    byte[] before = Files.readAllBytes(index);

    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.inspectImmutable(store, 1));

    assertArrayEquals(before, Files.readAllBytes(index));
    assertEquals(List.of("index"), fileSnapshot(store).keySet().stream().toList());
  }

  @Test
  void inspectAndRefoldRejectSymlinkEntriesWithoutWriting(@TempDir Path dir) throws Exception {
    Path store = Files.createDirectory(dir.resolve("store"));
    Path outside = Files.write(dir.resolve("outside"), new byte[] {1});
    Files.createSymbolicLink(store.resolve("seg-00000000.dat"), outside);
    var request =
        new EtaDiagnostics.RefoldRequest(store, fill(32, 1), 100, 10, 0.05, 10, List.of());

    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.inspectImmutable(store, 10));
    assertThrows(IllegalArgumentException.class, () -> EtaDiagnostics.refold(request));
    try (var paths = Files.list(store)) {
      assertEquals(
          List.of("seg-00000000.dat"), paths.map(p -> p.getFileName().toString()).toList());
    }
  }

  private static void initializeEmptyStore(Path directory) {
    try (ImmutableDb ignored = new ImmutableDb(directory)) {
      // Closing writes the authenticated empty-store sidecar required by bounded read-only opens.
    }
  }

  private static Path blockFixture() {
    Path root = Path.of("node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    return Files.isRegularFile(root)
        ? root
        : Path.of("../node-app/src/test/resources/block/preview-conway-block-txs.cbor");
  }

  private static byte[] fill(int size, int value) {
    byte[] bytes = new byte[size];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static Map<String, String> fileSnapshot(Path root) throws Exception {
    Map<String, String> snapshot = new java.util.TreeMap<>();
    try (var paths = Files.walk(root)) {
      for (Path path : paths.filter(Files::isRegularFile).toList()) {
        snapshot.put(
            root.relativize(path).toString(), HexFormat.of().formatHex(Files.readAllBytes(path)));
      }
    }
    return snapshot;
  }
}
