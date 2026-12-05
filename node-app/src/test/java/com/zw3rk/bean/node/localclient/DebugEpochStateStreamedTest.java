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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.ConstitutionView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.FuturePParamsView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.GovRelationView;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * R4/B2: the tag-8 reply streams with bounded heap. The streamed bytes are byte-identical to the
 * materialised {@link DebugEpochStateSplice#assemble} output (same encoders, same order;
 * spool-file staging instead of a growable array), the streamed cap fails closed past its bound
 * while defaulting far above the 256 MiB materialised ceiling, a gone client aborts the scan, and
 * the dispatcher only streams tag-8 (single-flight and forge-yield kept; everything else falls
 * back to the materialised path untouched).
 */
final class DebugEpochStateStreamedTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h28(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal valid Conway TxOut (map form, ada-only, base key address). */
  private static byte[] txOut(long coin) {
    byte[] addr = new byte[57];
    addr[0] = 0x00;
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    Arrays.fill(addr, 29, 57, (byte) 0xBB);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A 32-byte big-endian counter: unique and ascending, so the scan is in TxIn order. */
  private static byte[] txId(long i) {
    byte[] out = new byte[32];
    for (int k = 7; k >= 0; k--) {
      out[31 - k] = (byte) (i >>> (8 * k));
    }
    return out;
  }

  /** A UTxO view serving {@code n} synthetic entries in TxIn order. */
  private static SnapshotUtxoView stubUtxo(int n) {
    byte[] out = txOut(1_500_000L);
    return new SnapshotUtxoView() {
      @Override
      public byte[] byTxIn(byte[] txInSetCbor) {
        throw new UnsupportedOperationException("stub");
      }

      @Override
      public byte[] byAddress(byte[] addressSetCbor) {
        throw new UnsupportedOperationException("stub");
      }

      @Override
      public void scanLiveEntries(LiveEntryVisitor visitor) {
        for (int i = 0; i < n; i++) {
          visitor.entry(txId(i), 0, out);
        }
      }
    };
  }

  private static DebugEpochStateEncoder.PoolRowView poolRow() {
    return new DebugEpochStateEncoder.PoolRowView(
        h32(0x11),
        null,
        1000L,
        340_000_000L,
        1L,
        50L,
        Credential.keyHash(h28(0x22)),
        List.of(),
        HEX.parseHex("80"),
        null,
        500L,
        List.of());
  }

  private static byte[] h32(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static DebugEpochStateSplice.Inputs minimalInputs() {
    return inputs(false, null);
  }

  private static DebugEpochStateSplice.Inputs minimalDijkstraInputs() {
    return inputs(
        true, new DebugEpochStateSplice.DijkstraSnapshotsView(900L, 374L, List.of()));
  }

  private static DebugEpochStateSplice.Inputs inputs(
      boolean dijkstra, DebugEpochStateSplice.DijkstraSnapshotsView view) {
    byte[] anchor = HEX.parseHex("826a68656c6c6f776f726c64" + "5820" + "bb".repeat(32));
    ConstitutionView constitution = new ConstitutionView(anchor, null);
    GovRelationView emptyRelation =
        new GovRelationView(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
    DebugEpochStateSplice.SnapInput emptySnap =
        new DebugEpochStateSplice.SnapInput(Map.of(), Map.of(), Map.of());
    byte[] ratifyEnact =
        DebugEpochStateEncoder.encodeEnactState(
            null, constitution, HEX.parseHex("a0"), HEX.parseHex("a10102"), 0L, Map.of(),
            emptyRelation);
    return new DebugEpochStateSplice.Inputs(
        100L,
        dijkstra,
        0,
        0L,
        0L,
        Map.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        0L,
        Map.of(h28(0x22), poolRow()),
        Map.of(),
        Map.of(),
        Map.of(),
        emptySnap,
        emptySnap,
        emptySnap,
        0L,
        null,
        constitution,
        HEX.parseHex("a0"),
        HEX.parseHex("a10102"),
        Map.of(),
        emptyRelation,
        emptyRelation,
        List.of(),
        new FuturePParamsView.NoUpdate(),
        List.of(),
        Map.of(),
        Map.of(),
        Map.of(),
        ratifyEnact,
        List.of(),
        List.of(),
        false,
        Map.of(),
        0L,
        0L,
        0L,
        0L,
        Map.of(),
        view);
  }

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static byte[] streamed(DebugEpochStateSplice.Inputs in, SnapshotUtxoView utxo, long cap) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    DebugEpochStateSplice.emitStreamed(
        in, utxo, out, cap, null, DebugEpochStateTimings.start("test"));
    return out.toByteArray();
  }

  private static byte[] materialised(
      DebugEpochStateSplice.Inputs in, SnapshotUtxoView utxo, long cap) {
    byte[] epochState = DebugEpochStateSplice.assemble(in, utxo, cap);
    // The real materialised path returns through queryIfCurrent, which prefixes the
    // QueryIfCurrent-success envelope (array(1), 0x81) before the server prepends [4].
    byte[] tag24 = StakingQueryCodec.wrapCbor(epochState);
    byte[] out = new byte[1 + tag24.length];
    out[0] = (byte) 0x81;
    System.arraycopy(tag24, 0, out, 1, tag24.length);
    return LocalStateQuery.result(out);
  }

  /**
   * (+) streamed bytes are byte-identical to the materialised reply — from the empty map through
   * the definite/indefinite boundary (23/24) into multi-pump sizes — so the wire keeps the
   * consensus-exact definite-small/indefinite-large shapes.
   */
  @Test
  void streamedEqualsMaterialisedAtEveryMapShape() {
    for (int n : new int[] {0, 1, 23, 24, 25, 2000}) {
      byte[] expected = materialised(minimalInputs(), stubUtxo(n), 1L << 40);
      byte[] actual = streamed(minimalInputs(), stubUtxo(n), 1L << 40);
      assertTrue(
          Arrays.equals(expected, actual),
          n + " entries: streamed reply must equal the materialised reply");
    }
  }

  /**
   * (+) streamed bytes equal the materialised reply on the Dijkstra branch too (wrapped
   * Mark/Set/Go snapshots) — the era gate in {@code assembleSnapshotsSection} feeds both
   * paths, so parity holds on each side of the gate.
   */
  @Test
  void streamedEqualsMaterialisedOnDijkstra() {
    for (int n : new int[] {0, 1, 24}) {
      byte[] expected = materialised(minimalDijkstraInputs(), stubUtxo(n), 1L << 40);
      byte[] actual = streamed(minimalDijkstraInputs(), stubUtxo(n), 1L << 40);
      assertTrue(
          Arrays.equals(expected, actual),
          n + " entries: streamed Dijkstra reply must equal the materialised reply");
    }
  }

  /**
   * (+) the streamed reply carries the stock N2C framing a cardano-cli expects: MsgResult [4,
   * [result]] with the QueryIfCurrent-success envelope (array(1), 0x81) around the tag-24
   * epoch state. Without the envelope the CLI fails the whole reply with DeserialiseFailure
   * "expected list len" on the tag (stock golden Result_Conway_EpochNo is 810a).
   */
  @Test
  void streamedReplyCarriesQueryIfCurrentEnvelope() {
    byte[] actual = streamed(minimalInputs(), stubUtxo(1), 1L << 40);
    assertTrue(actual.length > 5, "reply must contain framing plus content");
    assertEquals((byte) 0x82, actual[0], "MsgResult list");
    assertEquals((byte) 0x04, actual[1], "MsgResult tag");
    assertEquals((byte) 0x81, actual[2], "QueryIfCurrent-success envelope");
    assertEquals((byte) 0xD8, actual[3], "GetCBOR Serialised tag");
    assertEquals((byte) 0x18, actual[4], "tag 24");
  }

  /** (-) the streamed cap fails closed past its budget instead of spooling without bound. */
  @Test
  void streamedCapRefusesPastItsBudget() {
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> streamed(minimalInputs(), stubUtxo(2000), 4096L));
    assertTrue(e.getMessage().contains("exceeds"), "got: " + e.getMessage());
  }

  /**
   * (+) the streamed path is not bound by the 256 MiB materialised ceiling: its default is 8
   * GiB, and the property overrides it. The dispatcher serves tag-8 through this cap (see
   * {@code serveStreamed}), while {@code serve} keeps the materialised one.
   */
  @Test
  void streamedDefaultCapLiftsMaterialisedCeiling() {
    assertEquals(8L * 1024 * 1024 * 1024, DebugEpochStateSplice.maxStreamedUtxoSectionBytes());
    assertTrue(
        DebugEpochStateSplice.maxUtxoSectionBytes() <= 256L * 1024 * 1024,
        "the materialised ceiling stays at 256 MiB");
    System.setProperty("cardano.bean.n2c.maxStreamedDebugEpochStateBytes", "4096");
    try {
      assertEquals(4096L, DebugEpochStateSplice.maxStreamedUtxoSectionBytes());
    } finally {
      System.clearProperty("cardano.bean.n2c.maxStreamedDebugEpochStateBytes");
    }
  }

  /** (-) a gone client aborts the spool instead of holding the single-flight slot. */
  @Test
  void clientAbortRefusesDuringTheScan() {
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> {
              ByteArrayOutputStream out = new ByteArrayOutputStream();
              DebugEpochStateSplice.emitStreamed(
                  minimalInputs(),
                  stubUtxo(9000),
                  out,
                  1L << 40,
                  () -> false,
                  DebugEpochStateTimings.start("test"));
            });
    assertTrue(e.getMessage().contains("disconnected"), "got: " + e.getMessage());
  }

  /** (-) an unpackable entry refuses, naming the key like the materialised path does. */
  @Test
  void malformedEntryRefusesSpool() {
    SnapshotUtxoView bad =
        new SnapshotUtxoView() {
          @Override
          public byte[] byTxIn(byte[] txInSetCbor) {
            throw new UnsupportedOperationException("stub");
          }

          @Override
          public byte[] byAddress(byte[] addressSetCbor) {
            throw new UnsupportedOperationException("stub");
          }

          @Override
          public void scanLiveEntries(LiveEntryVisitor visitor) {
            visitor.entry(txId(0), 0, new byte[] {(byte) 0xFF});
          }
        };
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> streamed(minimalInputs(), bad, 1L << 40));
    assertTrue(e.getMessage().contains("not packable"), "got: " + e.getMessage());
  }

  /** The tag-8 query: BlockQuery / QueryIfCurrent era 6 / GetCBOR [8]. */
  private static byte[] tag8Query() {
    return hex("82 00 82 00 82 06 82 09 81 08");
  }

  private static NodeQueryState sessionStub() {
    return new NodeQueryState() {
      @Override
      public Optional<Tip> tip() {
        return Optional.of(new Tip(Point.ORIGIN, 0));
      }

      @Override
      public byte[] protocolParametersCbor() {
        return new byte[] {(byte) 0x80};
      }
    };
  }

  /**
   * (+) a session streams tag-8 from the live state through the streamed form: true, and the
   * exact bytes the state wrote (framing included).
   */
  @Test
  void sessionServesTag8StreamedFromLiveState() {
    byte[] message = hex("82 04 d8 18 41 00");
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.ORIGIN, 0));
          }

          @Override
          public byte[] protocolParametersCbor() {
            return new byte[] {(byte) 0x80};
          }

          @Override
          public boolean debugEpochStateStreamed(
              boolean dijkstra,
              java.io.OutputStream out,
              java.util.function.BooleanSupplier clientOpen) {
            try {
              out.write(message);
            } catch (java.io.IOException e) {
              throw new IllegalStateException(e);
            }
            return true;
          }
        };
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    boolean streamed =
        new LocalStateQueryDispatcher(2, stub)
            .snapshotForSession()
            .answerTo(tag8Query(), out, () -> true);
    assertTrue(streamed, "tag-8 must take the streamed form");
    assertTrue(Arrays.equals(message, out.toByteArray()), "streamed bytes pass through verbatim");
  }

  /**
   * (+) a state with no streamed form falls back: answerTo returns false having written nothing,
   * and the materialised answer() still serves the same query.
   */
  @Test
  void sessionWithoutStreamedFormFallsBack() {
    byte[] live = StakingQueryCodec.wrapCbor(hex("82 a0 01"));
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.ORIGIN, 0));
          }

          @Override
          public byte[] protocolParametersCbor() {
            return new byte[] {(byte) 0x80};
          }

          @Override
          public byte[] debugEpochStateCbor(boolean dijkstra) {
            return live;
          }
        };
    LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(2, stub);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    assertFalse(
        dispatcher.snapshotForSession().answerTo(tag8Query(), out, () -> true),
        "a state with no streamed form must decline");
    assertEquals(0, out.size(), "a declined answerTo must have written nothing");
    byte[] materialised = dispatcher.snapshotForSession().answer(tag8Query());
    CborReader r = new CborReader(MemorySegment.ofArray(materialised));
    assertEquals(1, r.readArrayHeader());
    assertTrue(
        Arrays.equals(live, r.readRawItem().toArray(ValueLayout.JAVA_BYTE)),
        "the fallback serves the live state's bytes");
  }

  /** (+) a non-tag-8 query never streams: false, nothing written, state untouched. */
  @Test
  void nonTag8FallsBack() {
    NodeQueryState stub = sessionStub();
    LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(2, stub);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    // GetCBOR [GetStakeSnapshots [20], empty set]: the tag-20 shape, not tag-8.
    assertFalse(
        dispatcher
            .snapshotForSession()
            .answerTo(hex("82 00 82 00 82 06 82 09 82 14 80"), out, () -> true));
    assertEquals(0, out.size());
  }

  /**
   * R4 admission, streamed (−): a second concurrent streamed tag-8 refuses fail-closed while one
   * streams; the flag releases for a later sequential one.
   */
  @Test
  void concurrentStreamedTag8RefusesSingleFlight() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.ORIGIN, 0));
          }

          @Override
          public byte[] protocolParametersCbor() {
            return new byte[] {(byte) 0x80};
          }

          @Override
          public boolean debugEpochStateStreamed(
              boolean dijkstra,
              java.io.OutputStream out,
              java.util.function.BooleanSupplier clientOpen) {
            entered.countDown();
            try {
              assertTrue(release.await(30, TimeUnit.SECONDS), "test latch released");
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return true;
          }
        };
    LocalStateQueryDispatcher first = new LocalStateQueryDispatcher(2, stub);
    LocalStateQueryDispatcher second = new LocalStateQueryDispatcher(2, stub);
    AtomicReference<Throwable> secondFailure = new AtomicReference<>();
    Thread holder =
        new Thread(
            () ->
                first
                    .snapshotForSession()
                    .answerTo(tag8Query(), new ByteArrayOutputStream(), () -> true));
    Thread contender =
        new Thread(
            () -> {
              try {
                second
                    .snapshotForSession()
                    .answerTo(tag8Query(), new ByteArrayOutputStream(), () -> true);
              } catch (Throwable t) {
                secondFailure.set(t);
              }
            });
    holder.start();
    assertTrue(entered.await(30, TimeUnit.SECONDS), "first stream entered");
    contender.start();
    contender.join(30000);
    Throwable refused = secondFailure.get();
    assertTrue(
        refused instanceof DebugEpochStateSplice.Unservable,
        "concurrent streamed tag-8 must refuse, got " + refused);
    assertTrue(
        refused.getMessage().contains("already running"),
        "refusal names single-flight, got " + refused.getMessage());
    release.countDown();
    holder.join(30000);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    assertTrue(
        second.snapshotForSession().answerTo(tag8Query(), out, () -> true),
        "a later sequential streamed tag-8 serves");
  }

  /** R4 forge yield, streamed: the worker's priority is restored after the stream. */
  @Test
  void streamedRestoresWorkerPriority() {
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.ORIGIN, 0));
          }

          @Override
          public byte[] protocolParametersCbor() {
            return new byte[] {(byte) 0x80};
          }

          @Override
          public boolean debugEpochStateStreamed(
              boolean dijkstra,
              java.io.OutputStream out,
              java.util.function.BooleanSupplier clientOpen) {
            return true;
          }
        };
    int before = Thread.currentThread().getPriority();
    new LocalStateQueryDispatcher(2, stub)
        .snapshotForSession()
        .answerTo(tag8Query(), new ByteArrayOutputStream(), () -> true);
    assertEquals(before, Thread.currentThread().getPriority());
  }

  /** (+) the spool file is removed after the emit, success or refusal. */
  @Test
  void spoolFileRemovedAfterEmit() throws Exception {
    Path tmp = Files.createTempDirectory("tag8-spool-test-");
    String prev = System.getProperty("java.io.tmpdir");
    System.setProperty("java.io.tmpdir", tmp.toString());
    try {
      byte[] out = streamed(minimalInputs(), stubUtxo(25), 1L << 40);
      assertTrue(out.length > 0, "the streamed reply is non-empty");
      try (var listed = Files.list(tmp)) {
        assertEquals(0L, listed.count(), "no spool file may remain");
      }
    } finally {
      System.setProperty("java.io.tmpdir", prev);
      try (var listed = Files.list(tmp)) {
        for (Path p : (Iterable<Path>) listed::iterator) {
          Files.deleteIfExists(p);
        }
      }
      Files.deleteIfExists(tmp);
    }
  }
}
