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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The tx-submission V2 inbound loop over a loopback mux, against a scripted provider: upstream's
 * rules at ouroboros-network {@code 2f1c154f} ({@code Inbound/V2.hs}, {@code V2/State.hs}, {@code
 * V2/Tier.hs}, {@code V2/Policy.hs}). Each rule has a positive and a negative case.
 */
final class TxSubmission2InboundV2Test {

  private static final long MS = 1_000_000L;

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  // ----- fixtures ----------------------------------------------------------------------------

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /**
   * HC81: a tx large enough that its advertised size minus 33 is still a size. With {@link #tx} the
   * advertised size is ~13 bytes, so the "−32 / −33" vectors were negative and went out as uint64s
   * near 2^64 — not a {@code Word32} upstream can decode, and now refused at decode here too.
   */
  private static byte[] paddedTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeMapHeader(1) // auxiliary data: metadata {0: a 60-character text}
        .writeUInt(0)
        .writeText("x".repeat(60))
        .toByteArray();
  }

  /** {@link #tx}'s body with a small metadata item: the same txid, different bytes (RV4). */
  private static byte[] taggedTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeText("v")
        .toByteArray();
  }

  private static byte[] txId(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    return Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** As cardano-node and w44 bean advertise: the HardFork GenTx size. */
  private static TxSubmission2Message.TxIdAndSize ad(byte[] tx) {
    return ad(tx, 0);
  }

  private static TxSubmission2Message.TxIdAndSize ad(byte[] tx, long delta) {
    return new TxSubmission2Message.TxIdAndSize(
        txId(tx), TxSubmission2.advertisedTxSize(tx.length) + delta);
  }

  private static TxInboundV2Policy policy(
      int maxReq, int fastPeers, long cadenceNanos, double jitter, long initDelayNanos) {
    return policy(maxReq, fastPeers, cadenceNanos, jitter, initDelayNanos, 2);
  }

  private static TxInboundV2Policy policy(
      int maxReq,
      int fastPeers,
      long cadenceNanos,
      double jitter,
      long initDelayNanos,
      int multiplicity) {
    TxInboundV2Policy d = TxInboundV2Policy.defaults();
    return new TxInboundV2Policy(
        maxReq,
        d.maxUnacknowledgedTxIds(),
        d.txsSizeInflightPerPeer(),
        multiplicity,
        d.bufferedTxsMinLifetimeNanos(),
        d.scoreRate(),
        d.scoreMax(),
        d.scoreAcceptDecrement(),
        d.interTxSpaceNanos(),
        d.inflightTimeoutNanos(),
        d.maxPeerClaimDelayNanos(),
        fastPeers,
        cadenceNanos,
        jitter,
        d.txTierRotationNanos(),
        d.txSourceRate(),
        d.txSourceWindowNanos(),
        initDelayNanos);
  }

  /** Upstream's defaults, no initial delay. */
  private static TxInboundV2Policy fast() {
    return policy(10, 20, 500 * MS, 0.2, 0);
  }

  /**
   * As {@link #fast()} with {@code txInflightMultiplicity} 1: a txid one peer claimed is never
   * fetched from a second unless the first releases it, so a test can tell release from lease
   * expiry.
   */
  private static TxInboundV2Policy single() {
    return policy(10, 20, 500 * MS, 0.2, 0, 1);
  }

  private static TxInboundLogic v2(TxInboundV2Policy policy, Predicate<String> roots) {
    return new TxInboundLogic(
        TxSubmissionLogicVersion.V2,
        new TxInboundV2Registry(policy, System::nanoTime, 99, roots),
        policy.initDelayNanos());
  }

  /** A mempool shared by every session of one test. */
  private static final class Pool implements TxConsumer {
    final List<byte[]> admitted = new CopyOnWriteArrayList<>();
    final Set<String> held = ConcurrentHashMap.newKeySet();
    final boolean binding;

    Pool(boolean binding) {
      this.binding = binding;
    }

    Pool() {
      this(true);
    }

    @Override
    public boolean hasTx(byte[] id) {
      return held.contains(HexFormat.of().formatHex(id));
    }

    @Override
    public void receive(byte[] tx) {
      admit(tx);
    }

    @Override
    public Verdict admit(byte[] tx) {
      admitted.add(tx);
      held.add(HexFormat.of().formatHex(txId(tx)));
      return Verdict.ACCEPTED;
    }

    @Override
    public boolean enforceReturnedTxBinding() {
      return binding;
    }
  }

  private record Session(MuxChannel provider, Thread server, List<ProtocolViolation> flagged) {}

  private Session start(TxInboundLogic logic, Pool pool, String label) throws IOException {
    return start(logic, pool, label, TxSubmission2Server.IdlePolicy.defaults(), false);
  }

  private Session start(
      TxInboundLogic logic,
      Pool pool,
      String label,
      TxSubmission2Server.IdlePolicy idle,
      boolean pipeline)
      throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux client = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux server = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(client);
    muxes.add(server);
    client.start();
    server.start();
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    TxSubmission2Server responder =
        new TxSubmission2Server(
            server.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            pool,
            label,
            ProtocolViolationLog.counting(flagged::add),
            new TxIngestActivity(System::nanoTime),
            idle,
            () -> {},
            pipeline,
            logic);
    Thread t = Thread.ofVirtual().start(responder::run);
    MuxChannel provider = client.channel(MiniProtocolId.TX_SUBMISSION2);
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    return new Session(provider, t, flagged);
  }

  private static TxSubmission2Message next(MuxChannel provider) {
    return provider.receive(TxSubmission2::decode, 10_000 * MS);
  }

  private static TxSubmission2Message.RequestTxIds expectTxIds(MuxChannel provider) {
    return assertInstanceOf(TxSubmission2Message.RequestTxIds.class, next(provider));
  }

  private static TxSubmission2Message.RequestTxs expectTxs(MuxChannel provider) {
    return assertInstanceOf(TxSubmission2Message.RequestTxs.class, next(provider));
  }

  private static void offer(MuxChannel provider, TxSubmission2Message.TxIdAndSize... ids) {
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(ids))));
  }

  private static void bodies(MuxChannel provider, byte[]... txs) {
    provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(txs))));
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static List<String> hexes(List<byte[]> bs) {
    return bs.stream().map(TxSubmission2InboundV2Test::hex).toList();
  }

  private static void assertEnded(Session s, String upstreamError) throws InterruptedException {
    s.server().join(TimeUnit.SECONDS.toMillis(10));
    assertTrue(!s.server().isAlive(), "the responder ended");
    assertEquals(1, s.flagged().size(), "one violation, attributed: " + s.flagged());
    assertTrue(
        s.flagged().get(0).detail().contains(upstreamError),
        "named as upstream: " + s.flagged().get(0).detail());
  }

  // ----- requests ----------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a round requests 10 txids (maxNumTxIdsToRequest), fetches, admits, acks all")
  void aRoundRequestsTenFetchesAdmitsAndAcknowledges() throws Exception {
    Pool pool = new Pool();
    Session s = start(v2(fast(), l -> false), pool, "in 1.1.1.1:1");
    TxSubmission2Message.RequestTxIds first = expectTxIds(s.provider());
    assertTrue(first.blocking());
    assertEquals(0, first.ackNo());
    assertEquals(10, first.reqNo(), "Policy.hs:114");
    byte[] a = tx(1);
    byte[] b = tx(2);
    offer(s.provider(), ad(a), ad(b));
    TxSubmission2Message.RequestTxs fetch = expectTxs(s.provider());
    assertEquals(List.of(hex(txId(a)), hex(txId(b))), hexes(fetch.txIds()));
    bodies(s.provider(), a, b);
    TxSubmission2Message.RequestTxIds second = expectTxIds(s.provider());
    assertEquals(2, second.ackNo(), "the whole batch is acknowledged once resolved");
    assertEquals(List.of(hex(a), hex(b)), hexes(pool.admitted));
    assertEquals(0, s.flagged().size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) more txids than requested is ProtocolErrorTxIdsNotRequested")
  void moreTxIdsThanRequestedEndsTheSession() throws Exception {
    Session s = start(v2(policy(3, 20, 500 * MS, 0.2, 0), l -> false), new Pool(), "p");
    assertEquals(3, expectTxIds(s.provider()).reqNo());
    offer(s.provider(), ad(tx(1)), ad(tx(2)), ad(tx(3)), ad(tx(4)));
    assertEnded(s, "ProtocolErrorTxIdsNotRequested");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) 11 txids for the default 10 is ProtocolErrorTxIdsNotRequested too")
  void elevenTxIdsForTenEndTheSession() throws Exception {
    Session s = start(v2(fast(), l -> false), new Pool(), "p");
    assertEquals(10, expectTxIds(s.provider()).reqNo());
    List<TxSubmission2Message.TxIdAndSize> ids = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      ids.add(ad(tx(i)));
    }
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(ids)));
    assertEnded(s, "ProtocolErrorTxIdsNotRequested");
  }

  // ----- body checks -------------------------------------------------------------------------

  /**
   * #5458: a txid twice in one {@code MsgReplyTxs} is invalid (ouroboros-network {@code 7732e7ec5}
   * {@code handleReceivedTxs}: {@code invalidTxs | not (null invalidTxs) = throwError
   * (ProtocolErrorTxNotRequested ...)}). This replaces the RV4 rule ({@code Map.fromList} collapsed
   * the pair and kept the last body with no violation); the V1 loop still tolerates a repeated body
   * (see {@code Regression_rv4_capture_consumer_tolerates_a_repeated_body}).
   */
  @Test
  @Timeout(30)
  @DisplayName("(-) a txid twice in MsgReplyTxs is ProtocolErrorTxNotRequested")
  void aDuplicateBodyIsTxNotRequested() throws Exception {
    Pool pool = new Pool();
    Session s = start(v2(fast(), l -> false), pool, "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    byte[] b = tx(2);
    offer(s.provider(), ad(a), ad(b));
    expectTxs(s.provider());
    bodies(s.provider(), a, a, b);
    assertEnded(s, "ProtocolErrorTxNotRequested");
    assertEquals(0, pool.admitted.size(), "the reply is checked before any of it is admitted");
  }

  /** #5458: same-txid different bytes is still a repeated txid, and still invalid. */
  @Test
  @Timeout(30)
  @DisplayName("(-) of two bodies with one txid the reply is ProtocolErrorTxNotRequested")
  void ofTwoBodiesWithOneTxIdIsTxNotRequested() throws Exception {
    Pool pool = new Pool();
    Session s = start(v2(fast(), l -> false), pool, "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    byte[] aVariant = taggedTx(1); // the same body, so the same txid; other bytes
    assertEquals(hex(txId(a)), hex(txId(aVariant)));
    offer(s.provider(), ad(a));
    expectTxs(s.provider());
    bodies(s.provider(), a, aVariant);
    assertEnded(s, "ProtocolErrorTxNotRequested");
    assertEquals(0, pool.admitted.size(), "the reply is checked before any of it is admitted");
  }

  /** RV4: deduplication does not relax the subset rule; a repeat beside a stranger still fails. */
  @Test
  @Timeout(30)
  @DisplayName("(-) a repeated body beside an unrequested one is ProtocolErrorTxNotRequested")
  void aRepeatBesideAnUnrequestedBodyIsTxNotRequested() throws Exception {
    Pool pool = new Pool();
    Session s = start(v2(fast(), l -> false), pool, "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    offer(s.provider(), ad(a));
    expectTxs(s.provider());
    bodies(s.provider(), a, a, tx(7));
    assertEnded(s, "ProtocolErrorTxNotRequested");
    assertEquals(0, pool.admitted.size(), "the reply is checked before any of it is admitted");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a body for a txid not requested is ProtocolErrorTxNotRequested")
  void anUnrequestedBodyIsTxNotRequested() throws Exception {
    Session s = start(v2(fast(), l -> false), new Pool(), "p");
    expectTxIds(s.provider());
    offer(s.provider(), ad(tx(1)));
    expectTxs(s.provider());
    bodies(s.provider(), tx(7));
    assertEnded(s, "ProtocolErrorTxNotRequested");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) bodies in another order than requested are accepted (V1 refuses)")
  void bodiesOutOfRequestOrderAreAcceptedAndSubmittedInAnnouncementOrder() throws Exception {
    Pool pool = new Pool();
    Session s = start(v2(fast(), l -> false), pool, "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    byte[] b = tx(2);
    offer(s.provider(), ad(a), ad(b));
    expectTxs(s.provider());
    bodies(s.provider(), b, a);
    assertEquals(2, expectTxIds(s.provider()).ackNo());
    assertEquals(List.of(hex(a), hex(b)), hexes(pool.admitted), "announcement order");
    assertEquals(0, s.flagged().size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) an omitted body is allowed: the session continues and acknowledges it")
  void anOmittedBodyIsAllowed() throws Exception {
    Pool pool = new Pool();
    Session s = start(v2(fast(), l -> false), pool, "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    offer(s.provider(), ad(a), ad(tx(2)));
    expectTxs(s.provider());
    bodies(s.provider(), a);
    assertEquals(2, expectTxIds(s.provider()).ackNo());
    assertEquals(List.of(hex(a)), hexes(pool.admitted));
    assertEquals(0, s.flagged().size());
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) sizes within ±32 of the advertised one pass: exact, pre-w44 bean (−2), ±32")
  void sizesWithinTheToleranceAreAccepted() throws Exception {
    for (long delta : new long[] {0, -2, 32, -32}) {
      Pool pool = new Pool();
      Session s = start(v2(fast(), l -> false), pool, "p" + delta);
      expectTxIds(s.provider());
      byte[] a = paddedTx(1);
      offer(s.provider(), ad(a, delta));
      expectTxs(s.provider());
      bodies(s.provider(), a);
      assertEquals(1, expectTxIds(s.provider()).ackNo(), "delta " + delta);
      assertEquals(1, pool.admitted.size(), "delta " + delta);
      assertEquals(0, s.flagged().size(), "delta " + delta);
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) a size 33 off the advertised one is ProtocolErrorTxSizeError")
  void sizesOutsideTheToleranceAreTxSizeError() throws Exception {
    for (long delta : new long[] {33, -33}) {
      Pool pool = new Pool();
      Session s = start(v2(fast(), l -> false), pool, "p" + delta);
      expectTxIds(s.provider());
      byte[] a = paddedTx(1);
      offer(s.provider(), ad(a, delta));
      expectTxs(s.provider());
      bodies(s.provider(), a);
      assertEnded(s, "ProtocolErrorTxSizeError");
      assertEquals(0, pool.admitted.size());
    }
  }

  // ----- the shared tx table -----------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a txid two peers advertise is fetched from one; the other acks it unfetched")
  void aTxAdvertisedByTwoPeersIsFetchedOnce() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(fast(), l -> false);
    Session one = start(logic, pool, "one");
    Session two = start(logic, pool, "two");
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    offer(one.provider(), ad(a));
    expectTxs(one.provider());
    offer(two.provider(), ad(a));
    bodies(one.provider(), a);
    assertEquals(1, expectTxIds(one.provider()).ackNo());
    TxSubmission2Message.RequestTxIds twoNext = expectTxIds(two.provider());
    assertEquals(1, twoNext.ackNo(), "two acknowledges without a RequestTxs");
    assertEquals(1, pool.admitted.size(), "fetched and admitted once");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) when the claimant omits the body, the other advertiser fetches it")
  void anOmissionHandsTheTxToTheOtherAdvertiser() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(fast(), l -> false);
    Session one = start(logic, pool, "one");
    Session two = start(logic, pool, "two");
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    offer(one.provider(), ad(a));
    expectTxs(one.provider());
    offer(two.provider(), ad(a));
    bodies(one.provider()); // omitted
    assertEquals(1, expectTxIds(one.provider()).ackNo());
    TxSubmission2Message.RequestTxs fetch = expectTxs(two.provider());
    assertEquals(List.of(hex(txId(a))), hexes(fetch.txIds()));
    bodies(two.provider(), a);
    assertEquals(1, expectTxIds(two.provider()).ackNo());
    assertEquals(1, pool.admitted.size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a stalled claimant's lease lapses after 250 ms: the second peer fetches too")
  void aStalledClaimantIsJoinedAfterItsLease() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(fast(), l -> false);
    Session one = start(logic, pool, "one");
    Session two = start(logic, pool, "two");
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    offer(one.provider(), ad(a));
    expectTxs(one.provider()); // one never answers
    long offered = System.nanoTime();
    offer(two.provider(), ad(a));
    expectTxs(two.provider());
    long waited = System.nanoTime() - offered;
    assertTrue(waited >= 200 * MS, "two waited out one's interTxSpace lease: " + waited / MS);
    bodies(two.provider(), a);
    assertEquals(1, expectTxIds(two.provider()).ackNo());
    assertEquals(1, pool.admitted.size());
  }

  // ----- tiers and delays --------------------------------------------------------------------

  private static long secondRequestGap(Session s) {
    expectTxIds(s.provider());
    byte[] a = tx(1);
    offer(s.provider(), ad(a));
    expectTxs(s.provider());
    bodies(s.provider(), a);
    long t1 = System.nanoTime();
    expectTxIds(s.provider());
    return System.nanoTime() - t1;
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a slow-tier peer's txid requests are spaced by the cadence")
  void aSlowTierPeerIsSpacedByTheCadence() throws Exception {
    Session s = start(v2(policy(10, 0, 400 * MS, 0.0, 0), l -> false), new Pool(), "slow");
    long gap = secondRequestGap(s);
    assertTrue(gap >= 300 * MS, "gated by the 400 ms cadence: " + gap / MS + " ms");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a local root on the same policy is fast: no gate")
  void aLocalRootIsNotGated() throws Exception {
    Session s =
        start(v2(policy(10, 0, 2_000 * MS, 0.0, 0), l -> l.equals("root")), new Pool(), "root");
    long gap = secondRequestGap(s);
    assertTrue(gap < 1_000 * MS, "a root is never gated: " + gap / MS + " ms");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the first txid request waits TxSubmissionInitDelay after MsgInit")
  void theFirstRequestWaitsTheInitialDelay() throws Exception {
    long sent = System.nanoTime();
    Session s = start(v2(policy(10, 20, 500 * MS, 0.2, 500 * MS), l -> false), new Pool(), "p");
    expectTxIds(s.provider());
    long waited = System.nanoTime() - sent;
    assertTrue(waited >= 450 * MS, "init delay 500 ms: " + waited / MS + " ms");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a capture consumer (binding waived) keeps the V1 loop: no initial delay")
  void aCaptureConsumerKeepsV1() throws Exception {
    long sent = System.nanoTime();
    Session s =
        start(v2(policy(10, 20, 500 * MS, 0.2, 20_000 * MS), l -> false), new Pool(false), "cap");
    TxSubmission2Message.RequestTxIds first = expectTxIds(s.provider());
    assertTrue(System.nanoTime() - sent < 10_000 * MS, "V1 asks at once");
    assertEquals(TxSubmission2Server.MAX_UNACKED, first.reqNo());
  }

  // ----- ordering, release and the give-up bound across sessions -----------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a body is not admitted ahead of an earlier txid another peer is fetching")
  void aLaterBodyWaitsForAnEarlierTxIdInFlightElsewhere() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(single(), l -> false);
    Session one = start(logic, pool, "one");
    Session two = start(logic, pool, "two");
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    byte[] b = tx(2);
    offer(one.provider(), ad(a));
    expectTxs(one.provider()); // one holds A
    offer(two.provider(), ad(a), ad(b));
    TxSubmission2Message.RequestTxs fetch = expectTxs(two.provider());
    assertEquals(List.of(hex(txId(b))), hexes(fetch.txIds()), "two may fetch only B");
    bodies(two.provider(), b);
    Thread.sleep(300);
    assertEquals(0, pool.admitted.size(), "B waits behind A, which one has not delivered");
    bodies(one.provider(), a);
    assertEquals(1, expectTxIds(one.provider()).ackNo());
    assertEquals(2, expectTxIds(two.provider()).ackNo());
    assertEquals(List.of(hex(a), hex(b)), hexes(pool.admitted), "A before B");
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) an omission releases the claim at once: the other advertiser fetches promptly")
  void anOmissionReleasesTheClaimForTheOtherSessionAtOnce() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(single(), l -> false);
    Session one = start(logic, pool, "one");
    Session two = start(logic, pool, "two");
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    offer(one.provider(), ad(a));
    expectTxs(one.provider());
    offer(two.provider(), ad(a));
    Thread.sleep(400); // past one's lease: with multiplicity 1 only a release lets two claim
    long omitted = System.nanoTime();
    bodies(one.provider());
    TxSubmission2Message.RequestTxs fetch = expectTxs(two.provider());
    assertTrue(System.nanoTime() - omitted < 2_000 * MS, "released, not timed out");
    assertEquals(List.of(hex(txId(a))), hexes(fetch.txIds()));
    bodies(two.provider(), a);
    assertEquals(1, expectTxIds(two.provider()).ackNo());
    assertEquals(1, pool.admitted.size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a txid stuck at another peer is acknowledged unresolved after responseNanos")
  void aTxIdStuckElsewhereIsGivenUpAfterTheResponseBound() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(single(), l -> false);
    Session one = start(logic, pool, "one");
    TxSubmission2Server.IdlePolicy oneSecond =
        new TxSubmission2Server.IdlePolicy(1_000 * MS, 0, 0, 30_000 * MS);
    Session two = start(logic, pool, "two", oneSecond, false);
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    offer(one.provider(), ad(a));
    expectTxs(one.provider()); // one never answers
    long before = TxSubmission2InboundV2.unresolvedAcks();
    long offered = System.nanoTime();
    offer(two.provider(), ad(a));
    TxSubmission2Message.RequestTxIds next = expectTxIds(two.provider());
    long waited = System.nanoTime() - offered;
    assertEquals(1, next.ackNo(), "acknowledged without a RequestTxs");
    assertTrue(waited >= 900 * MS, "only after the 1 s bound: " + waited / MS + " ms");
    assertTrue(TxSubmission2InboundV2.unresolvedAcks() > before, "counted");
    assertEquals(0, pool.admitted.size());
  }

  // ----- pipelining ---------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName(
      "(+) pipeline flag: the acknowledging request follows the body request in one flight")
  void withThePipelineFlagTheAcknowledgingRequestFollowsTheBodyRequest() throws Exception {
    Pool pool = new Pool();
    Session s =
        start(v2(fast(), l -> false), pool, "p", TxSubmission2Server.IdlePolicy.defaults(), true);
    expectTxIds(s.provider());
    byte[] a = tx(1);
    byte[] b = tx(2);
    offer(s.provider(), ad(a), ad(b));
    expectTxs(s.provider());
    TxSubmission2Message.RequestTxIds next = expectTxIds(s.provider()); // before any body
    assertTrue(next.blocking());
    assertEquals(2, next.ackNo(), "its own requested txids are acknowledged");
    bodies(s.provider(), a, b);
    long deadline = System.nanoTime() + 5_000 * MS;
    while (pool.admitted.size() < 2 && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(List.of(hex(a), hex(b)), hexes(pool.admitted));
    assertEquals(0, s.flagged().size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) without the flag nothing follows the body request until the bodies arrive")
  void withoutTheFlagUpstreamsRuleHoldsTheAcknowledgement() throws Exception {
    Session s = start(v2(fast(), l -> false), new Pool(), "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    offer(s.provider(), ad(a));
    expectTxs(s.provider());
    try {
      TxSubmission2Message early = s.provider().receive(TxSubmission2::decode, 300 * MS);
      throw new AssertionError("nothing may follow before the bodies, got " + early);
    } catch (com.zw3rk.bean.network.mux.MuxException expected) {
      // nothing was sent
    }
    bodies(s.provider(), a);
    assertEquals(1, expectTxIds(s.provider()).ackNo());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) upstream pipelining: a resolved prefix is acknowledged non-blocking mid-fetch")
  void aResolvedPrefixIsAcknowledgedNonBlockingWhileBodiesAreInFlight() throws Exception {
    Pool pool = new Pool();
    byte[] x = tx(9);
    pool.held.add(hex(txId(x))); // already in the mempool
    Session s = start(v2(fast(), l -> false), pool, "p");
    expectTxIds(s.provider());
    byte[] a = tx(1);
    offer(s.provider(), ad(x), ad(a));
    TxSubmission2Message.RequestTxs fetch = expectTxs(s.provider());
    assertEquals(List.of(hex(txId(a))), hexes(fetch.txIds()));
    TxSubmission2Message.RequestTxIds mid = expectTxIds(s.provider());
    assertTrue(!mid.blocking(), "non-blocking: a stays unacknowledged (State.hs:598-608)");
    assertEquals(1, mid.ackNo(), "only the resolved prefix");
    assertEquals(9, mid.reqNo(), "the window's room: 10 - 1 unacknowledged");
    bodies(s.provider(), a); // replies in request order
    offer(s.provider());
    TxSubmission2Message.RequestTxIds last = expectTxIds(s.provider());
    assertTrue(last.blocking());
    assertEquals(1, last.ackNo());
    assertEquals(List.of(hex(a)), hexes(pool.admitted));
  }

  // CN178 (+) and regression: with the pipeline flag, a head stuck at another peer does not stall
  // txid gossip: an ack=0 non-blocking request still goes out; (-) after an empty reply it backs off.
  @Test
  @Timeout(30)
  @DisplayName("(+/-) CN178: ack=0 pipelined request while the head is unackable, then backs off")
  void cn178_anUnackableHeadStillRequestsMoreTxIdsThenBacksOffAfterAnEmptyReply()
      throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(single(), l -> false);
    Session one = start(logic, pool, "one");
    TxSubmission2Server.IdlePolicy tenSeconds =
        new TxSubmission2Server.IdlePolicy(10_000 * MS, 0, 0, 30_000 * MS);
    Session two = start(logic, pool, "two", tenSeconds, true);
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    byte[] a = tx(1);
    offer(one.provider(), ad(a));
    expectTxs(one.provider()); // one never answers: a stays unresolved elsewhere
    offer(two.provider(), ad(a));
    TxSubmission2Message.RequestTxIds ahead = expectTxIds(two.provider());
    assertTrue(!ahead.blocking(), "pipelined");
    assertEquals(0, ahead.ackNo(), "nothing ackable yet");
    assertEquals(9, ahead.reqNo(), "the window's room: 10 - 1 unacknowledged");
    offer(two.provider()); // an empty reply: no progress
    expectSilence(two.provider(), 400 * MS); // backed off, no ack=0 spin
  }

  // ----- the per-peer in-flight bounds -------------------------------------------------------

  /** A tx of about {@code bytes} bytes: the body carries a byte string under a spare key. */
  private static byte[] bigTx(int n, int bytes) {
    byte[] pad = new byte[bytes];
    pad[0] = (byte) n;
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeUInt(n)
            .writeUInt(7)
            .writeBytes(pad)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static void expectSilence(MuxChannel provider, long nanos) {
    try {
      TxSubmission2Message early = provider.receive(TxSubmission2::decode, nanos);
      throw new AssertionError("expected nothing, got " + early);
    } catch (com.zw3rk.bean.network.mux.MuxException expected) {
      // nothing was sent
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the in-flight byte budget (6 × 65540) bounds body requests, soft by one tx")
  void theInFlightByteBudgetBoundsBodyRequests() throws Exception {
    Session s = start(v2(fast(), l -> false), new Pool(), "big");
    expectTxIds(s.provider());
    List<TxSubmission2Message.TxIdAndSize> ids = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      ids.add(ad(bigTx(i, 45_000)));
    }
    assertTrue(8 * ids.get(0).size() <= TxInboundV2Policy.defaults().txsSizeInflightPerPeer());
    assertTrue(9 * ids.get(0).size() > TxInboundV2Policy.defaults().txsSizeInflightPerPeer());
    s.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(ids)));
    assertEquals(8, expectTxs(s.provider()).txIds().size(), "8 × 45 kB fit the 393 kB budget");
    assertEquals(
        1,
        expectTxs(s.provider()).txIds().size(),
        "the 33 kB left take one more, soft (State.hs:554-557); the 10th waits");
    expectSilence(s.provider(), 300 * MS); // in flight ≥ the limit: nothing until bodies arrive
  }

  // ----- #5458 window bound ---------------------------------------------------------------

  /**
   * #5458 {@code txIdsToRequest}: {@code 0} while txids sit unacknowledged with nothing ackable.
   * Ten txids claimed by peer one are unackable for peer two, so two sends no txid request — never
   * an ack-0 request in between — until one's deliveries make them ackable: what one advertises but
   * never delivers stays bounded by the window instead of growing the queue. Two then acknowledges
   * the ackable prefix (in one request, or split over several as admissions land — both are
   * upstream's {@code pickRequestTxIdsAction} behaviour) and re-asks exactly the freed window.
   */
  @Test
  @Timeout(30)
  @DisplayName("(+) a full window of unackable txids asks for nothing until the ack frees it")
  void aFullWindowOfUnackableTxidsAsksForNothingUntilAcked() throws Exception {
    Pool pool = new Pool();
    TxInboundLogic logic = v2(fast(), l -> false);
    Session one = start(logic, pool, "one");
    Session two = start(logic, pool, "two");
    expectTxIds(one.provider());
    expectTxIds(two.provider());
    List<byte[]> txs = new ArrayList<>();
    List<TxSubmission2Message.TxIdAndSize> ids = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      txs.add(tx(100 + i));
      ids.add(ad(txs.get(i)));
    }
    // One claims all ten first, so every one of two's copies is unackable from the start.
    one.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(ids)));
    assertEquals(10, expectTxs(one.provider()).txIds().size(), "one fetches all ten");
    two.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(ids)));
    // One delivers: two's ten become ackable as the admissions land, and two acknowledges the
    // ackable prefix and re-asks exactly the freed window. Admissions land one by one while two's
    // loop runs concurrently, so the ack may arrive split over several requests; accumulate them.
    // (A request that has not yet acked everything is non-blocking, so answering it empty to free
    // the next one is legal — an empty reply to a blocking request would be a protocol violation,
    // but a blocking request acks the whole remainder.)
    bodies(one.provider(), txs.toArray(new byte[0][]));
    assertEquals(10, expectTxIds(one.provider()).ackNo());
    int acked = 0;
    while (acked < 10) {
      TxSubmission2Message.RequestTxIds twoNext = expectTxIds(two.provider());
      acked += twoNext.ackNo();
      // Each request re-asks exactly the window freed so far: room = min(maxReq, maxUnacked -
      // remaining) with a 10-window, so reqNo equals the cumulative ack count.
      assertEquals(acked, twoNext.reqNo(), "request re-asks exactly the window freed so far");
      if (acked < 10) {
        two.provider().send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of())));
      }
    }
    assertEquals(10, acked, "nothing asked while nothing was ackable");
    assertEquals(10, pool.admitted.size(), "fetched and admitted once");
  }

  /**
   * #5458 {@code txIdsToRequest = min(maxUnacked - unackedReq + acked, maxReq - requested)}: a
   * window of 3 caps even the first (blocking) request at 3, and the next request after the ack
   * asks for 3 again.
   */
  @Test
  @Timeout(30)
  @DisplayName("(+) a window of 3 caps the blocking request at 3, then asks for 3 again")
  void aWindowOfThreeCapsRequestsAtThree() throws Exception {
    TxInboundV2Policy d = TxInboundV2Policy.defaults();
    TxInboundV2Policy narrow =
        new TxInboundV2Policy(
            d.maxNumTxIdsToRequest(),
            3,
            d.txsSizeInflightPerPeer(),
            d.txInflightMultiplicity(),
            d.bufferedTxsMinLifetimeNanos(),
            d.scoreRate(),
            d.scoreMax(),
            d.scoreAcceptDecrement(),
            d.interTxSpaceNanos(),
            d.inflightTimeoutNanos(),
            d.maxPeerClaimDelayNanos(),
            d.txFastPeers(),
            d.txSlowCadenceNanos(),
            d.txSlowJitter(),
            d.txTierRotationNanos(),
            d.txSourceRate(),
            d.txSourceWindowNanos(),
            0);
    Pool pool = new Pool();
    Session s = start(v2(narrow, l -> false), pool, "narrow");
    assertEquals(3, expectTxIds(s.provider()).reqNo(), "min(maxReq, window)");
    byte[] a = tx(201);
    byte[] b = tx(202);
    byte[] c = tx(203);
    offer(s.provider(), ad(a), ad(b), ad(c));
    expectTxs(s.provider());
    bodies(s.provider(), a);
    TxSubmission2Message.RequestTxIds next = expectTxIds(s.provider());
    assertEquals(3, next.ackNo(), "the omitted two release at once");
    assertEquals(3, next.reqNo(), "room is the whole window again");
    assertEquals(1, pool.admitted.size());
  }
}
