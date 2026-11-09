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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ZD191 to ZD200: the small hardening fixes of the mithril package, one test group each. */
final class Regression_zd191_zd200_misc {

  // ---- ZD191: Beacon.asEpoch is an exact non-negative integer ----------------------------

  private static Optional<Beacon> beacon(String json) {
    return Beacon.parse(DiagnosticsJson.parse(json));
  }

  @Test
  void zd191_exactIntegerEpochParses() {
    assertEquals(
        Optional.of(new Beacon.MithrilStakeDistribution(659)),
        beacon("{\"MithrilStakeDistribution\":659}"));
  }

  @Test
  void zd191_fractionalNegativeAndOversizedEpochsAreRefused() {
    assertTrue(beacon("{\"MithrilStakeDistribution\":659.5}").isEmpty());
    assertTrue(beacon("{\"MithrilStakeDistribution\":-1}").isEmpty());
    assertTrue(beacon("{\"MithrilStakeDistribution\":99999999999999999999999}").isEmpty());
    assertTrue(beacon("{\"CardanoTransactions\":[659,1.25]}").isEmpty());
  }

  // ---- ZD192: the chain walk has an aggregate download budget ----------------------------

  @Test
  void zd192_chainWalkIsBoundedInAggregateDownloadBytes() {
    FakeCertifyingAggregator fake =
        new FakeCertifyingAggregator().addCdb(659, 9232, "c9232", "bb".repeat(32));
    SignerAggregatorClient heavy =
        (SignerAggregatorClient)
            Proxy.newProxyInstance(
                SignerAggregatorClient.class.getClassLoader(),
                new Class<?>[] {SignerAggregatorClient.class},
                (p, m, args) -> {
                  try {
                    Object r = m.invoke(fake, args);
                    if (m.getName().equals("certificate") && r instanceof Optional<?> o) {
                      var e = (SignerAggregatorClient.CertificateEntry) o.orElseThrow();
                      return Optional.of(
                          new SignerAggregatorClient.CertificateEntry(
                              e.certificate(),
                              e.beacon(),
                              MithrilAggregatorClient.CHAIN_MAX_BYTES + 1));
                    }
                    return r;
                  } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getCause();
                  }
                });
    CertifiedRoots roots = new CertifiedRoots(heavy, new byte[32], (chain, key) -> true);
    MithrilVerificationException e =
        assertThrows(MithrilVerificationException.class, () -> roots.newestCdbWithin(9233));
    assertTrue(e.getMessage().contains("download budget"), e.getMessage());
  }

  @Test
  void zd192_smallChainStillVerifies() throws IOException {
    FakeCertifyingAggregator fake =
        new FakeCertifyingAggregator().addCdb(659, 9232, "c9232", "bb".repeat(32));
    CertifiedRoots roots = new CertifiedRoots(fake, new byte[32], (chain, key) -> true);
    assertTrue(roots.newestCdbWithin(9233).isPresent());
  }

  // ---- ZD193: an interrupted rebuild resumes from its finished scratch -------------------

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);

  private static ImmutableDb store(Path dir, long... slots) {
    return store(dir, (byte) 0x12, slots);
  }

  private static ImmutableDb store(Path dir, byte payload, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      byte[] h = new byte[32];
      Arrays.fill(h, (byte) (0x40 + i));
      byte[] body = {
        (byte) 0x82, 0x06, (byte) 0x82, 0x43, 0x10, 0x11, payload, 0x40
      };
      db.append(i, slots[i], h, new byte[] {0}, body);
    }
    return db;
  }

  @Test
  void zd193_aFinishedScratchIsReusedWithoutRehashing(@TempDir Path dir) throws IOException {
    Path mithril = dir.resolve("mithril");
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    ImmutableDb db = store(dir.resolve("db"), 0, 5, 12, 15, 22);
    // The state a crash between the two publishing moves leaves: a finished scratch cache...
    try (FileImmutableDigestCache scratch =
        FileImmutableDigestCache.open(mithril.resolve("rebuild.tmp"), 1)) {
      assertEquals(2, digester.extend(db, scratch));
    }
    // ...and the same store: the scratch validates against it and is published.
    try (FileImmutableDigestCache rebuilt =
        FileImmutableDigestCache.rebuild(mithril, 1, db, digester, 2)) {
      assertEquals(2L, rebuilt.contiguousFrom0());
    }
    assertFalse(Files.exists(mithril.resolve("rebuild.tmp")), "scratch dropped once published");
  }

  @Test
  void zd193_aScratchFromADifferentStoreIsNotReused(@TempDir Path dir) throws IOException {
    Path mithril = dir.resolve("mithril");
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    ImmutableDb storeA = store(dir.resolve("a"), (byte) 0x12, 0, 5, 12, 15, 22);
    ImmutableDb storeB = store(dir.resolve("b"), (byte) 0x13, 0, 5, 12, 15, 22);
    try (FileImmutableDigestCache scratch =
        FileImmutableDigestCache.open(mithril.resolve("rebuild.tmp"), 1)) {
      assertEquals(2, digester.extend(storeA, scratch));
    }
    try (FileImmutableDigestCache expectedB =
            FileImmutableDigestCache.open(dir.resolve("expectedB"), 1);
        FileImmutableDigestCache rebuilt =
            FileImmutableDigestCache.rebuild(mithril, 1, storeB, digester, 2)) {
      digester.extend(storeB, expectedB);
      assertEquals(2L, rebuilt.contiguousFrom0());
      for (long i = 0; i < 2; i++) {
        for (ImmutableDigestCache.DigestKind k : ImmutableDigestCache.DigestKind.values()) {
          assertTrue(
              Arrays.equals(expectedB.digest(i, k).get(), rebuilt.digest(i, k).get()),
              "chunk " + i + " " + k + " must be store B's, not the stale scratch's");
        }
      }
    }
  }

  @Test
  void zd193_publishedFilesSurviveAndNoNewFilesRemain(@TempDir Path dir) throws IOException {
    Path mithril = dir.resolve("mithril");
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    ImmutableDb db = store(dir.resolve("db"), 0, 5, 12, 15, 22);
    try (FileImmutableDigestCache rebuilt =
        FileImmutableDigestCache.rebuild(mithril, 1, db, digester, 2)) {
      assertEquals(2L, rebuilt.contiguousFrom0());
    }
    assertFalse(Files.exists(mithril.resolve("cdb-digests.bin.new")));
    try (FileImmutableDigestCache reopened = FileImmutableDigestCache.open(mithril, 1)) {
      assertEquals(2L, reopened.contiguousFrom0());
    }
  }

  @Test
  void zd193_withNoScratchAnEmptyStoreStillCannotRebuild(@TempDir Path dir) {
    ImmutableDb empty = new ImmutableDb(dir.resolve("empty"));
    assertThrows(
        IOException.class,
        () ->
            FileImmutableDigestCache.rebuild(
                dir.resolve("mithril"), 1, empty, new IncrementalTrioDigester(TINY), 2));
  }

  @Test
  void zd196_transient4xxStatusesDoNotResetTheConsecutive500Counter(@TempDir Path dir) {
    for (int transientStatus : new int[] {408, 425, 429}) {
      EntityPolicy p =
          new EntityPolicy(
              new FileBeaconLedger(dir.resolve("l" + transientStatus)),
              dir.resolve("p" + transientStatus));
      SignedEntityKind k = SignedEntityKind.CARDANO_DATABASE;
      p.onHttpStatus(k, 500);
      p.onHttpStatus(k, transientStatus);
      p.onHttpStatus(k, 500);
      assertFalse(p.isEnabled(k), transientStatus + " must not reset the 500 counter");
    }
    EntityPolicy q = new EntityPolicy(new FileBeaconLedger(dir.resolve("lq")), dir.resolve("pq"));
    q.onHttpStatus(SignedEntityKind.CARDANO_DATABASE, 500);
    q.onHttpStatus(SignedEntityKind.CARDANO_DATABASE, 404);
    q.onHttpStatus(SignedEntityKind.CARDANO_DATABASE, 500);
    assertTrue(q.isEnabled(SignedEntityKind.CARDANO_DATABASE), "a real 4xx still resets");
  }

  // ---- ZD195: the in-flight timers survive, the oldest are evicted -----------------------

  @Test
  void zd195_evictionDropsTheOldestAndKeepsTheNewest() {
    Map<String, Integer> m = new LinkedHashMap<>();
    for (int i = 0; i < 70; i++) {
      m.put("k" + i, i);
    }
    MithrilEntityRuntime.evictOldestBeyond(m, 63);
    assertEquals(63, m.size());
    assertFalse(m.containsKey("k0"));
    assertTrue(m.containsKey("k69"), "the newest in-flight timer is kept");
    MithrilEntityRuntime.evictOldestBeyond(m, 100);
    assertEquals(63, m.size(), "under the bound nothing is evicted");
  }

  // ---- ZD196: the hold file is written through an fsync'd channel ------------------------

  @Test
  void zd196_writeDurablyRoundTripsAndReplaces(@TempDir Path dir) throws IOException {
    Path tmp = dir.resolve("x.held.tmp");
    MithrilEntityRuntime.writeDurably(tmp, "long-key-aaaa\n123".getBytes(StandardCharsets.UTF_8));
    MithrilEntityRuntime.writeDurably(tmp, "k\n9".getBytes(StandardCharsets.UTF_8));
    assertEquals("k\n9", Files.readString(tmp), "truncates a previous longer payload");
    MithrilEntityRuntime.forceDirectory(dir);
  }

  // ---- ZD198: a failing ProxySelector is not a silent direct dial ------------------------

  @Test
  void zd198_aFailingProxySelectorRefusesTheDial() throws Exception {
    ProxySelector saved = ProxySelector.getDefault();
    try {
      ProxySelector.setDefault(
          new ProxySelector() {
            @Override
            public List<java.net.Proxy> select(URI uri) {
              throw new IllegalStateException("selector exploded");
            }

            @Override
            public void connectFailed(URI uri, java.net.SocketAddress sa, IOException ioe) {}
          });
      var target =
          new MithrilFetchPolicy.ValidatedFetch(
              URI.create("https://aggregator.example/x"),
              "aggregator.example",
              443,
              List.of(InetAddress.getByAddress(new byte[] {93, (byte) 184, (byte) 216, 34})));
      assertThrows(IOException.class, () -> PinnedHttpsTransport.proxyFor(target));
    } finally {
      ProxySelector.setDefault(saved);
    }
  }

  // ---- ZD199: exactly 100 header lines are accepted --------------------------------------

  private static ByteArrayInputStream headers(int n) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < n; i++) {
      sb.append("X-H").append(i).append(": v\r\n");
    }
    sb.append("\r\n");
    return new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.US_ASCII));
  }

  @Test
  void zd199_oneHundredHeaderLinesPassAndOneMoreIsRefused() throws IOException {
    var ok = PinnedHttpsTransport.readHeadersCounted(headers(PinnedHttpsTransport.MAX_HEAD_LINES));
    assertEquals(PinnedHttpsTransport.MAX_HEAD_LINES, ok.lines());
    assertThrows(
        IOException.class,
        () ->
            PinnedHttpsTransport.readHeadersCounted(
                headers(PinnedHttpsTransport.MAX_HEAD_LINES + 1)));
  }

  // ---- ZD200: a numbering gap on the walked chain is loud --------------------------------

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static ChainDb.Block block(long blockNo, byte[] prevHash) {
    byte[] txBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(1000 + blockNo)
            .toByteArray();
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(
                SyntheticConwayChain.header(
                    blockNo, 100L + blockNo, prevHash, (int) blockNo + 1, ISSUER, 0))
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
            .writeMapHeader(0)
            .writeArrayHeader(0);
    byte[] raw = w.toByteArray();
    BlockHeader header = BlockView.decode(raw).header();
    byte[] stored =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    return new ChainDb.Block(
        header.blockNo(), header.slot(), header.headerHash(), header.prevHash(), stored, raw);
  }

  private static ChainDb chain(Path dir, long skipped) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
    byte[] prev = new byte[0];
    List<Long> numbers = new ArrayList<>();
    for (long i = 0; i < 16; i++) {
      if (i != skipped) {
        numbers.add(i);
      }
    }
    for (long n : numbers) {
      ChainDb.Block b = block(n, prev);
      assertTrue(db.addBlock(b), "block " + n);
      prev = b.hash();
    }
    return db;
  }

  @Test
  void zd200_aDenseWindowTailsAndAGapIsRefused(@TempDir Path dir) throws IOException {
    ChainDb dense = chain(dir.resolve("a"), -1);
    try {
      assertEquals(1, VolatileTxTail.tail(dense, 0, 14).size());
    } finally {
      dense.close();
    }
    ChainDb gap = chain(dir.resolve("b"), 7);
    try {
      IOException e = assertThrows(IOException.class, () -> VolatileTxTail.tail(gap, 0, 14));
      assertTrue(e.getMessage().contains("no block numbered 7"), e.getMessage());
    } finally {
      gap.close();
    }
  }
}
