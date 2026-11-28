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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.ConstitutionView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.FuturePParamsView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.GovRelationView;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE (tag 8): the splice assembles the gathered sections in epoch-state order and
 * streams the UTxO with the upstream map framing (definite at 24 or fewer entries, indefinite
 * beyond — no counting pass). Fails on the pre-splice code, which has no splice to call and
 * refuses every tag-8 query.
 */
class DebugEpochStateSpliceTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h28(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] h32(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal valid Conway TxOut (map form, ada-only, base key address). */
  private static byte[] txOut(long coin) {
    byte[] addr = new byte[57];
    addr[0] = 0x00;
    System.arraycopy(h28(0xAA), 0, addr, 1, 28);
    System.arraycopy(h28(0xBB), 0, addr, 29, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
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
          visitor.entry(h32(i), i, out);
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

  private static DebugEpochStateSplice.Inputs minimalInputs() {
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
        false,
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
        null);
  }

  private static CborReader readerOf(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** Unwrap the GetCBOR tag-24 envelope into the raw epoch-state bytes. */
  private static byte[] unwrap(byte[] wrapped) {
    CborReader r = readerOf(wrapped);
    assertEquals(24L, r.readTag());
    return r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }

  /**
   * Navigate to the UTxO map header of an assembled epoch state without consuming entries:
   * {@code EpochState[1] = LedgerState = [CertState, UTxOState]}, {@code UTxOState[0]} is the
   * map. Returns the header (the entry count, or -1 for indefinite).
   */
  private static long utxoMapHeader(byte[] epochState) {
    CborReader r = readerOf(epochState);
    assertEquals(4L, r.readArrayHeader());
    r.skipValue(); // ChainAccountState
    byte[] ledger = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    r.skipValue(); // SnapShots
    r.skipValue(); // NonMyopic
    CborReader lr = readerOf(ledger);
    assertEquals(2L, lr.readArrayHeader());
    lr.skipValue(); // CertState
    byte[] utxoState = lr.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    CborReader ur = readerOf(utxoState);
    assertEquals(6L, ur.readArrayHeader());
    return ur.readMapHeader();
  }

  @Test
  void assembledEpochStateIsFourSectionsInOrder() {
    byte[] epochState = DebugEpochStateSplice.assemble(minimalInputs(), stubUtxo(2), 1 << 20);
    CborReader r = readerOf(epochState);
    assertEquals(4L, r.readArrayHeader());
    byte[] account = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] ledger = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] snapshots = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] nonMyopic = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    assertEquals("820000", HEX.formatHex(account));
    assertEquals("82a000", HEX.formatHex(nonMyopic));
    assertEquals("8483a0a0a083a0a0a083a0a0a000", HEX.formatHex(snapshots));
    // The pool id wired into PState lands in the ledger section under its map key, its
    // params id, and its reward-account address — three times, nowhere else duplicated
    // (the 2025 params carry the id explicitly, unlike the state rows).
    String poolHex = HEX.formatHex(h28(0x22));
    String ledgerHex = HEX.formatHex(ledger);
    assertTrue(ledgerHex.contains(poolHex));
    assertEquals(
        3 * poolHex.length(), ledgerHex.length() - ledgerHex.replace(poolHex, "").length());
  }

  @Test
  void twentyThreeEntriesEncodeADefiniteMap() {
    byte[] epochState = DebugEpochStateSplice.assemble(minimalInputs(), stubUtxo(23), 1 << 20);
    assertEquals(23L, utxoMapHeader(epochState));
  }

  @Test
  void twentyFourEntriesEncodeAnIndefiniteMap() {
    // Upstream encodeMap turns indefinite at 24 entries (definite only at 23 or fewer).
    byte[] epochState = DebugEpochStateSplice.assemble(minimalInputs(), stubUtxo(24), 1 << 20);
    assertEquals(-1L, utxoMapHeader(epochState));
  }

  @Test
  void twentyFiveEntriesEncodeAnIndefiniteMap() {
    byte[] epochState = DebugEpochStateSplice.assemble(minimalInputs(), stubUtxo(25), 1 << 20);
    assertEquals(-1L, utxoMapHeader(epochState));
    // The indefinite map is break-closed: the break precedes the tail fields
    // (deposited, fees, gov state).
    assertTrue(HEX.formatHex(epochState).contains("ff000087"));
  }

  @Test
  void sectionCapRefuses() {
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.assemble(minimalInputs(), stubUtxo(25), 10L));
    assertTrue(e.getMessage().contains("exceeds"));
  }

  @Test
  void malformedTxOutRefusesByKey() {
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
            visitor.entry(h32(0x01), 0, HEX.parseHex("ff"));
          }
        };
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.assemble(minimalInputs(), bad, 1 << 20));
    assertTrue(e.getMessage().contains(HEX.formatHex(h32(0x01)).substring(0, 8)));
  }

  private static SnapshotNodeQueryState unboundState() {
    ChainReader emptyReader =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(Point.ORIGIN, 0L);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.empty();
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }
        };
    return new SnapshotNodeQueryState(null, null, emptyReader);
  }

  @Test
  void gatherRefusesWithoutTheSlotMap() {
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.gather(unboundState(), 5L, false));
    assertTrue(e.getMessage().contains("slot-to-epoch map"));
  }

  @Test
  void gatherRefusesWithoutASnapshotEpoch() {
    SnapshotNodeQueryState state = unboundState();
    state.bindPulserProposals(epoch -> Optional.empty(), slot -> 100L);
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.gather(state, 100L, false));
    assertTrue(e.getMessage().contains("snapshot epoch"));
  }

  @Test
  void gatherRefusesPastTheSnapshotEpoch() {
    SnapshotNodeQueryState state = unboundState();
    state.bindPulserProposals(epoch -> Optional.empty(), slot -> 100L);
    state.bindSnapshotPulser(5L, Map.of());
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.gather(state, 100L, false));
    assertTrue(e.getMessage().contains("past the snapshot epoch"));
  }

  @Test
  void gatherRefusesWithoutSnapshotBytes() {
    SnapshotNodeQueryState state = unboundState();
    state.bindPulserProposals(epoch -> Optional.empty(), slot -> 5L);
    state.bindSnapshotPulser(5L, Map.of());
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.gather(state, 5L, false));
    assertTrue(e.getMessage().contains("snapshot bytes"));
  }

  @Test
  void serveRefusesWithoutATip() {
    // The old arm refused every tag-8 query by throwing; the splice refuses with its
    // fail-closed reason instead.
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.serve(unboundState(), 5L, false));
    assertTrue(e.getMessage().startsWith("DebugEpochState not servable: "));
  }

  @Test
  void sectionFailureNamesTheSection() {
    // R4/B3: the live mainnet tag-8 serve failed inside readSnapshot without saying which
    // section decode threw. Each section rides its name in the fail-closed refusal.
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () ->
                DebugEpochStateSplice.section(
                    "gov-state",
                    () -> {
                      throw new IllegalStateException("expected uint");
                    }));
    assertTrue(e.getMessage().contains("gov-state"));
    assertTrue(e.getMessage().contains("expected uint"));
  }

  @Test
  void sectionPassesValuesAndUnservablesThrough() {
    assertEquals(
        "ok", DebugEpochStateSplice.section("gov-state", () -> "ok"));
    DebugEpochStateSplice.Unservable named =
        new DebugEpochStateSplice.Unservable("snapshot carries no prevPParams");
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () ->
                DebugEpochStateSplice.section(
                    "prev-pparams",
                    () -> {
                      throw named;
                    }));
    assertTrue(e.getMessage().contains("snapshot carries no prevPParams"));
  }

  @Test
  void serveEnvelopeIsTag24OverTheEpochState() {
    // The envelope serve() applies: tag 24 wrapping the assembled bytes.
    byte[] epochState = DebugEpochStateSplice.assemble(minimalInputs(), stubUtxo(2), 1 << 20);
    byte[] wrapped = StakingQueryCodec.wrapCbor(epochState);
    CborReader r = readerOf(wrapped);
    assertEquals(24L, r.readTag());
    byte[] inner = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    assertEquals(HEX.formatHex(epochState), HEX.formatHex(inner));
    assertEquals(HEX.formatHex(epochState), HEX.formatHex(unwrap(wrapped)));
  }
}
