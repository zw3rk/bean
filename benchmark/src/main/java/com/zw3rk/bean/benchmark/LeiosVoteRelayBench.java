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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.math.BigInteger;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * rc-2026w47 relay path, per peer vote: what {@link LeiosRelayStore#putVotes} costs for each class
 * of vote a storm delivers, and what a G1 point check ({@link BlsVote#isSignaturePoint}, blst
 * uncompress + subgroup check through the FFI) would add before a vote is relayed. Measures only:
 * the decision whether to check rests on these numbers (owner, 2026-11-22).
 *
 * <ul>
 *   <li>{@code pointCheckValid} / {@code pointCheckJunk}: one point check on a real vote signature
 *       / on 48 random bytes with the compression flag set (about half off the curve, the rest on
 *       it but outside the subgroup).
 *   <li>{@code relayFresh}: a new votable vote, relayed (window, dedup, log append, observer no-op).
 *   <li>{@code relayDuplicate}: a vote already relayed (the storm's common case once deduped).
 *   <li>{@code relaySeatTaken}: another signature for a seat that already relayed one (round 4,
 *       "per seat, first valid wins": refused before any point check).
 *   <li>{@code relayNotVotable}: a vote for a point outside the window (delivery-only node).
 * </ul>
 *
 * Every vote is built in the benchmark (two array clones, as the wire decoder does). The relay
 * benchmarks run with {@code check=shape} (the flag check only: the relay path before the point
 * check) and {@code check=point} (with {@code BlsVote::isSignaturePoint} installed).
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 2)
@State(Scope.Thread)
public class LeiosVoteRelayBench {

    private static final int SIGS = 1024;
    private static final int SEATS = 900; // magic-164 leiosCommitteeSize

    private byte[][] valid;
    private byte[][] junk;
    private byte[][] points;
    private byte[] outside;
    private int sigIndex;

    /** The relay store under test, with or without the point check. */
    @State(Scope.Thread)
    public static class Relay {
        @Param({"shape", "point"})
        public String check;

        LeiosRelayStore store;
        DemoLeiosNotify.Vote known;
        long next;
        int sigIndex;

        @Setup(Level.Trial)
        public void setup(LeiosVoteRelayBench bench) {
            store = new LeiosRelayStore();
            // Votable: every point but `outside` (the chain window answers from a cached array).
            if (check.equals("point")) {
                store.setVotable(rb -> rb[0] == 0x11, BlsVote::isSignaturePoint);
            } else {
                store.setVotable(rb -> rb[0] == 0x11);
            }
            known = new DemoLeiosNotify.Vote(bench.points[0], SEATS + 1, bench.valid[0]);
            store.putVotes(List.of(known));
        }
    }

    @Setup(Level.Trial)
    public void setup() {
        valid = new byte[SIGS][];
        junk = new byte[SIGS][];
        Random random = new Random(0x2534);
        for (int i = 0; i < SIGS; i++) {
            byte[] pool = new byte[BlsVote.POOL_ID_SIZE];
            random.nextBytes(pool);
            BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(pool);
            byte[] message = new byte[34];
            message[0] = 0x58;
            message[1] = 0x20;
            byte[] rest = new byte[32];
            random.nextBytes(rest);
            System.arraycopy(rest, 0, message, 2, 32);
            message[2] = (byte) i;
            message[3] = (byte) (i >>> 8);
            valid[i] = BlsVote.signDemoVote(sk, message);
            byte[] j = new byte[48];
            random.nextBytes(j);
            j[0] = (byte) ((j[0] & 0x1F) | 0x80); // compressed, not infinity, sign bit clear
            junk[i] = j;
        }
        points = new byte[64][];
        for (int i = 0; i < points.length; i++) {
            points[i] = new byte[32];
            points[i][0] = 0x11;
            points[i][31] = (byte) i;
        }
        outside = new byte[32];
        outside[0] = 0x22;
    }

    @Benchmark
    public boolean pointCheckValid() {
        return BlsVote.isSignaturePoint(valid[sigIndex++ & (SIGS - 1)]);
    }

    @Benchmark
    public boolean pointCheckJunk() {
        return BlsVote.isSignaturePoint(junk[sigIndex++ & (SIGS - 1)]);
    }

    @Benchmark
    public void relayFresh(Relay r) {
        long n = r.next++;
        int seat = (int) (n % SEATS);
        byte[] point = points[(int) ((n / SEATS) % points.length)];
        if (seat == 0) {
            long round = n / SEATS / points.length; // a fresh hash each time round
            point[30] = (byte) round;
            point[29] = (byte) (round >>> 8);
        }
        r.store.putVotes(
            List.of(new DemoLeiosNotify.Vote(point, seat, valid[seat & (SIGS - 1)])));
    }

    @Benchmark
    public void relayDuplicate(Relay r) {
        r.store.putVotes(
            List.of(
                new DemoLeiosNotify.Vote(r.known.rbHash(), r.known.voterId(), r.known.signature())));
    }

    /** Another signature for a seat that already relayed one (round 4: refused, no check). */
    @Benchmark
    public void relaySeatTaken(Relay r) {
        r.store.putVotes(
            List.of(
                new DemoLeiosNotify.Vote(
                    r.known.rbHash(), r.known.voterId(), valid[1 + (r.sigIndex++ & (SIGS - 2))])));
    }

    @Benchmark
    public void relayNotVotable(Relay r) {
        r.store.putVotes(
            List.of(new DemoLeiosNotify.Vote(outside, 0, valid[r.sigIndex++ & (SIGS - 1)])));
    }
}
