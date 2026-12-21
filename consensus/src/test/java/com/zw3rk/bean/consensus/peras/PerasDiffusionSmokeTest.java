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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusionInbound;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusionOutbound;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * PerasCert/PerasVote ObjectDiffusion smoke replay (upstream {@code PerasCert/Smoke.hs} / {@code
 * PerasVote/Smoke.hs}) over paired in-memory muxes: the server node serves its stores' ticket
 * cursors on N2N 16/17; the client node pulls through the admission pipeline into its own stores.
 * Verifies ticket ordering, pipelining across batches, and admission-on-receipt.
 */
final class PerasDiffusionSmokeTest {

  @TempDir Path dir;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private void connect() throws IOException {
    PipedInputStream aIn = new PipedInputStream(1 << 16);
    PipedInputStream bIn = new PipedInputStream(1 << 16);
    PipedOutputStream aOut = new PipedOutputStream(bIn);
    PipedOutputStream bOut = new PipedOutputStream(aIn);
    clientMux = new Mux(new StreamBearer(aIn, aOut));
    serverMux = new Mux(new StreamBearer(bIn, bOut));
    clientMux.acceptedPerasSupport(true);
    serverMux.acceptedPerasSupport(true);
    clientMux.start();
    serverMux.start();
  }

  private static PerasBoostedBlock boostedAt(long slot) {
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0xBB);
    return PerasBoostedBlock.ofPoint(slot, hash);
  }

  private static PerasCert certAt(long round, byte sigFill) {
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, sigFill);
    return new PerasCert(
        new PerasRoundNo(round),
        boostedAt(0),
        new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
        sig);
  }

  private static PerasVote vote(PerasCommittee committee, int seat, long round) {
    return PerasVoteVerifier.forgeVoteIfEligible(
            committee, seat, PerasP1TestSupport.secretKey(seat), new PerasRoundNo(round), boostedAt(0))
        .orElseThrow();
  }

  private static void awaitUntil(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        fail("timed out waiting for: " + what);
      }
      Thread.sleep(10);
    }
  }

  @Test
  @Timeout(60)
  void certsAndVotesDiffuseThroughAdmissionIntoClientStores() throws Exception {
    connect();
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasEpochContextResolver.BoundedContext context =
        new PerasEpochContextResolver.BoundedContext(
            10, new PerasRoundNo(1), new PerasRoundNo(1_000_000), committee, 0L, 90L);
    PerasEpochContextResolver resolver = new PerasEpochContextResolver(context);
    PerasVoteStore.ContextResolver voteContexts =
        round -> resolver.resolve(round).resolvedContext().filter(ctx -> ctx.contains(round));

    // Server node stores (filled directly: stores are the validated-object layer).
    PerasCertStore serverCerts = PerasCertStore.open(dir.resolve("server-certs"), PerasParams.DEFAULT_CONSENSUS);
    PerasVoteStore serverVotes = new PerasVoteStore(voteContexts, 10_000, 10_000, 1_000_000, new PerasRoundNo(10));
    List<PerasCert> certs = List.of(certAt(5, (byte) 0xA1), certAt(6, (byte) 0xA2), certAt(7, (byte) 0xA3));
    long arrival = 0;
    for (PerasCert cert : certs) {
      serverCerts.addCert(cert, ++arrival);
    }
    List<PerasVote> votes = List.of(vote(committee, 0, 5), vote(committee, 1, 5), vote(committee, 2, 5));
    for (PerasVote v : votes) {
      assertEquals(PerasVoteStore.Admission.ADMITTED, serverVotes.admit(v));
    }

    // Client node stores + admission (spy verifiers: crypto itself is PerasAdmissionTest's job).
    PerasCertStore clientCerts = PerasCertStore.open(dir.resolve("client-certs"), PerasParams.DEFAULT_CONSENSUS);
    PerasVoteStore clientVotes = new PerasVoteStore(voteContexts, 10_000, 10_000, 1_000_000, new PerasRoundNo(10));
    PerasMetrics metrics = new PerasMetrics();
    PerasObjectAdmission admission =
        new PerasObjectAdmission(
            clientCerts,
            clientVotes,
            resolver,
            (ctx, cert) -> true,
            (ctx, v) -> true,
            metrics,
            () -> new PerasRoundNo(10),
            () -> new PerasRoundNo(0),
            () -> 9_000L,
            new PerasPeerRateLimiter(10_000, 0, () -> 0L),
            null);

    AtomicReference<Throwable> clientError = new AtomicReference<>();
    AtomicReference<Throwable> serverError = new AtomicReference<>();
    List<Thread> threads = new ArrayList<>();
    threads.add(
        Thread.ofVirtual()
            .name("smoke-cert-outbound")
            .uncaughtExceptionHandler((t, e) -> serverError.compareAndSet(null, e))
            .start(
                PerasCertDiffusion.outbound(
                        serverMux.responderChannel(MiniProtocolId.PERAS_CERT),
                        serverCerts,
                        "smoke-server",
                        ProtocolViolationLog.shared())
                    ::run));
    threads.add(
        Thread.ofVirtual()
            .name("smoke-vote-outbound")
            .uncaughtExceptionHandler((t, e) -> serverError.compareAndSet(null, e))
            .start(
                PerasVoteDiffusion.outbound(
                        serverMux.responderChannel(MiniProtocolId.PERAS_VOTE),
                        serverVotes,
                        "smoke-server",
                        ProtocolViolationLog.shared())
                    ::run));
    threads.add(
        Thread.ofVirtual()
            .name("smoke-cert-inbound")
            .uncaughtExceptionHandler((t, e) -> clientError.compareAndSet(null, e))
            .start(
                PerasCertDiffusion.inbound(
                        clientMux.channel(MiniProtocolId.PERAS_CERT),
                        clientCerts,
                        admission,
                        "smoke-client",
                        ProtocolViolationLog.shared(),
                        null)
                    ::run));
    threads.add(
        Thread.ofVirtual()
            .name("smoke-vote-inbound")
            .uncaughtExceptionHandler((t, e) -> clientError.compareAndSet(null, e))
            .start(
                PerasVoteDiffusion.inbound(
                        clientMux.channel(MiniProtocolId.PERAS_VOTE),
                        clientVotes,
                        admission,
                        "smoke-client",
                        ProtocolViolationLog.shared(),
                        null)
                    ::run));

    awaitUntil(
        "all certs and votes diffused",
        () -> clientCerts.size() == 3 && clientVotes.size() == 3);
    assertEquals(null, clientError.get(), "client driver failed");
    assertEquals(null, serverError.get(), "server driver failed");

    // Ticket order at the client matches the server's insertion order.
    List<PerasRoundNo> clientCertRounds =
        clientCerts.getCertsAfter(0, 10).values().stream().map(PerasCertStore.StoredCert::roundNo).toList();
    assertEquals(certs.stream().map(PerasCert::roundNo).toList(), clientCertRounds);
    List<PerasVoteId> clientVoteIds =
        clientVotes.getVotesAfter(0, 10).values().stream().map(PerasVoteId::of).toList();
    assertEquals(votes.stream().map(PerasVoteId::of).toList(), clientVoteIds);
    assertEquals(3, metrics.certsAdmitted());
    assertEquals(3, metrics.votesAdmitted());

    // A late cert published after catch-up reaches the client via its blocking wait.
    serverCerts.addCert(certAt(8, (byte) 0xA4), ++arrival);
    awaitUntil("late cert diffused", () -> clientCerts.size() == 4);
    assertEquals(new PerasRoundNo(8), clientCerts.latestCertSeen().orElseThrow().roundNo());

    clientMux.close();
    serverMux.close();
    for (Thread t : threads) {
      t.join(TimeUnit.SECONDS.toMillis(1));
    }
    serverCerts.close();
    clientCerts.close();
    // C-3: ALL drivers — including outbound responders parked in the stores' blocking ticket
    // await — must have terminated within 1 s of the mux close (close-hook interrupt).
    for (int i = 0; i < threads.size(); i++) {
      assertEquals(
          Thread.State.TERMINATED,
          threads.get(i).getState(),
          "driver " + i + " (" + threads.get(i).getName() + ") must exit within 1s of mux close");
    }
    assertEquals(null, serverError.get(), "server driver failed");
    assertEquals(null, clientError.get(), "client driver failed");
  }

  @Test
  @Timeout(60)
  void outboundResponderExitsOnPeerDisconnectWithin1s() throws Exception {
    connect();
    PerasCertStore serverCerts =
        PerasCertStore.open(dir.resolve("disc-certs"), PerasParams.DEFAULT_CONSENSUS);
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread outbound =
        Thread.ofVirtual()
            .name("disc-cert-outbound")
            .uncaughtExceptionHandler((t, e) -> error.compareAndSet(null, e))
            .start(
                PerasCertDiffusion.outbound(
                        serverMux.responderChannel(MiniProtocolId.PERAS_CERT),
                        serverCerts,
                        "disc-server",
                        ProtocolViolationLog.shared())
                    ::run);
    // Peer sends MsgInit + a blocking ids request, then vanishes (TCP/mux disconnect).
    var codec = PerasCertDiffusion.codec();
    clientMux
        .channel(MiniProtocolId.PERAS_CERT)
        .send(codec.encode(new com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion.Init<>()));
    clientMux
        .channel(MiniProtocolId.PERAS_CERT)
        .send(
            codec.encode(
                new com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion.RequestObjectIds<>(
                    true, 0, 10)));
    Thread.sleep(300); // let the responder park in awaitCertsAfter
    clientMux.close();
    outbound.join(TimeUnit.SECONDS.toMillis(1));
    assertEquals(
        Thread.State.TERMINATED, outbound.getState(), "outbound must exit <1s on peer disconnect");
    assertEquals(null, error.get(), "clean disconnect must not surface as a driver error");
    serverCerts.close();
  }

  @Test
  @Timeout(60)
  void outboundResponderExitsOnStoreCloseWithin1s() throws Exception {
    connect();
    PerasCertStore serverCerts =
        PerasCertStore.open(dir.resolve("close-certs"), PerasParams.DEFAULT_CONSENSUS);
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread outbound =
        Thread.ofVirtual()
            .name("close-cert-outbound")
            .uncaughtExceptionHandler((t, e) -> error.compareAndSet(null, e))
            .start(
                PerasCertDiffusion.outbound(
                        serverMux.responderChannel(MiniProtocolId.PERAS_CERT),
                        serverCerts,
                        "close-server",
                        ProtocolViolationLog.shared())
                    ::run);
    var codec = PerasCertDiffusion.codec();
    clientMux
        .channel(MiniProtocolId.PERAS_CERT)
        .send(codec.encode(new com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion.Init<>()));
    clientMux
        .channel(MiniProtocolId.PERAS_CERT)
        .send(
            codec.encode(
                new com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion.RequestObjectIds<>(
                    true, 0, 10)));
    Thread.sleep(300); // parked in awaitCertsAfter with the channel still OPEN
    serverCerts.close(); // C-3: must wake the waiter cleanly (no IllegalStateException escape)
    outbound.join(TimeUnit.SECONDS.toMillis(1));
    assertEquals(
        Thread.State.TERMINATED, outbound.getState(), "outbound must exit <1s on store close");
    assertEquals(null, error.get(), "store close must not surface as a driver error");
  }

  @Test
  @Timeout(60)
  void ticketCursorsAreMonotonicAndBounded() throws Exception {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasEpochContextResolver.BoundedContext context =
        new PerasEpochContextResolver.BoundedContext(
            10, new PerasRoundNo(1), new PerasRoundNo(1_000_000), committee, 0L, 90L);
    PerasEpochContextResolver resolver = new PerasEpochContextResolver(context);
    PerasVoteStore votes =
        new PerasVoteStore(
            r -> resolver.resolve(r).resolvedContext().filter(ctx -> ctx.contains(r)),
            10_000,
            10_000,
            1_000_000,
            new PerasRoundNo(10));
    assertEquals(0, votes.nextTicket());
    votes.admit(vote(committee, 0, 5));
    votes.admit(vote(committee, 1, 5));
    assertEquals(2, votes.nextTicket());
    assertEquals(List.of(0, 1), votes.getVotesAfter(0, 10).values().stream().map(PerasVote::seatIndex).toList());
    assertEquals(List.of(1), votes.getVotesAfter(1, 10).values().stream().map(PerasVote::seatIndex).toList());
    assertTrue(votes.getVotesAfter(2, 10).isEmpty());
    assertTrue(votes.containsVote(new PerasRoundNo(5), 0));
  }
}
