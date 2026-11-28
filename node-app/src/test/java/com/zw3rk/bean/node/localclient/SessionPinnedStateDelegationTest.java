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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Every N2C session answers through a per-session {@code PinnedTipState} (NET3-2: the tip, era
 * and protocol parameters are frozen at acquire; every <em>content</em> query delegates to the
 * live state). The wrapper overrides each {@link NodeQueryState} content method explicitly — a
 * method added to the interface without a matching delegation silently answers the interface
 * default instead of the live state. That is exactly what happened to {@code GetPoolDistr}
 * (inner tag 21, served empty on every live node while the direct-dispatcher tests passed) and
 * to the live {@code PraosNonces} (served as {@code NeutralNonce} placeholders, so {@code query
 * leadership-schedule --current} computed against the wrong randomness).
 *
 * <p>(+) a session's tag-21 and protocol-state answers come from the live state. (-) the
 * tip/protocol-parameters pinning is unaffected. Regression: the reflection guard fails the
 * build the next time the interface grows without the wrapper following it.
 */
final class SessionPinnedStateDelegationTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  /**
   * Content methods the wrapper intentionally does NOT delegate: {@code tip} and {@code
   * protocolParametersCbor} are frozen at acquire by design; {@code protocolParametersInEpoch}
   * defaults through {@code protocolParametersCbor}, so it inherits the pin automatically; {@code
   * atPoint} defaults to {@code null} (fail closed), which is correct for a session already pinned
   * to one point — delegating would un-pin it.
   */
  private static final Set<String> PINNED_BY_DESIGN =
      Set.of("tip", "protocolParametersCbor", "protocolParametersInEpoch", "atPoint");

  @Test
  void everyContentQueryDelegatesToLive() throws Exception {
    // The private per-session wrapper: every interface method except the pinned-by-design ones
    // must have an explicit override, or a session silently answers the interface default.
    Class<?> wrapper =
        Class.forName(
            "com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher$PinnedTipState");
    Set<String> declared = new HashSet<>();
    for (Method m : wrapper.getDeclaredMethods()) {
      if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
        continue;
      }
      StringBuilder sig = new StringBuilder(m.getName()).append('(');
      for (Class<?> p : m.getParameterTypes()) {
        sig.append(p.getName()).append(',');
      }
      declared.add(sig.toString());
    }
    for (Method m : NodeQueryState.class.getMethods()) {
      if (m.getDeclaringClass() == Object.class || PINNED_BY_DESIGN.contains(m.getName())) {
        continue;
      }
      StringBuilder sig = new StringBuilder(m.getName()).append('(');
      for (Class<?> p : m.getParameterTypes()) {
        sig.append(p.getName()).append(',');
      }
      assertTrue(
          declared.contains(sig.toString()),
          "PinnedTipState must delegate " + m + " (or pin it by design like tip)");
    }
  }

  /** A session's tag-21 answer is the live state's bytes, not the interface-default empty map. */
  @Test
  void sessionServesTag21FromLiveState() {
    byte[] live = StakingQueryCodec.wrapCbor(hex("a1 581c 010203 82 d81e 820101 5820 040506"));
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
          public byte[] poolDistr1Cbor(byte[] maybePoolIdSetCbor) {
            return live;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, stub);
    byte[] out = d.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 82 15 80"));
    // The session must answer the live state's bytes (interface default would be the wrapped
    // empty map d818 41 a0). Unwrap the era envelope and compare the payload verbatim.
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    assertArrayEquals(
        live, r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** A session's protocol-state nonces are the live chain's, in the 7-field 0.10.0.0 order. */
  @Test
  void sessionServesLiveNonces() {
    byte[] evolving = filled((byte) 0x11);
    byte[] candidate = filled((byte) 0x22);
    byte[] epoch = filled((byte) 0x33);
    byte[] lab = filled((byte) 0x44);
    byte[] lastEpochBlock = filled((byte) 0x55);
    com.zw3rk.bean.ledger.conway.PraosNonces nonces =
        new com.zw3rk.bean.ledger.conway.PraosNonces(
            new com.zw3rk.bean.ledger.conway.Nonce(epoch),
            new com.zw3rk.bean.ledger.conway.Nonce(evolving),
            new com.zw3rk.bean.ledger.conway.Nonce(candidate),
            new com.zw3rk.bean.ledger.conway.Nonce(lab),
            new com.zw3rk.bean.ledger.conway.Nonce(lastEpochBlock));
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
          public com.zw3rk.bean.ledger.conway.PraosNonces chainNonces() {
            return nonces;
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, stub);
    byte[] out = d.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 81 0d"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    CborReader inner = new CborReader(r.readCborInCbor());
    assertEquals(2, inner.readArrayHeader());
    assertEquals(0, inner.readUInt());
    assertEquals(7, inner.readArrayHeader());
    assertEquals(1, inner.readArrayHeader());
    assertEquals(0, inner.readUInt());
    assertEquals(0, inner.readMapHeader());
    // The live nonces in 0.10.0.0 order: evolving, candidate, epoch, lab, lastEpochBlock.
    assertNonce(inner, evolving);
    assertNonce(inner, candidate);
    assertNonce(inner, epoch);
    assertNonce(inner, lab);
    assertNonce(inner, lastEpochBlock);
  }

  /** A session's tag-8 answer is the live state's bytes, not a silent refusal. */
  @Test
  void sessionServesTag8FromLiveState() {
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
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, stub);
    byte[] out = d.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 81 08"));
    // The session must answer the live state's bytes (the interface default null would refuse
    // fail-closed with "tag 8 needs snapshot query state"). Unwrap the era envelope and compare
    // the payload verbatim.
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    assertArrayEquals(
        live, r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** A session with no servable epoch state refuses fail-closed, naming the gap. */
  @Test
  void sessionWithoutEpochStateRefusesTag8() {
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
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, stub);
    org.junit.jupiter.api.Assertions.assertThrows(
        DebugEpochStateSplice.Unservable.class,
        () -> d.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 81 08")));
  }

  /**
   * R4 admission (+): a second concurrent tag-8 refuses fail-closed while one assembly runs; a
   * later sequential one serves. The latch-blocked stub holds the first assembly inside the
   * splice call so the overlap is deterministic.
   */
  @Test
  void concurrentTag8RefusesSingleFlight() throws Exception {
    byte[] live = StakingQueryCodec.wrapCbor(hex("82 a0 01"));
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
          public byte[] debugEpochStateCbor(boolean dijkstra) {
            entered.countDown();
            try {
              assertTrue(release.await(30, TimeUnit.SECONDS), "test latch released");
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return live;
          }
        };
    LocalStateQueryDispatcher first = new LocalStateQueryDispatcher(2, stub);
    LocalStateQueryDispatcher second = new LocalStateQueryDispatcher(2, stub);
    AtomicReference<Throwable> secondFailure = new AtomicReference<>();
    Thread holder =
        new Thread(
            () -> first.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 81 08")));
    Thread contender =
        new Thread(
            () -> {
              try {
                second.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 81 08"));
              } catch (Throwable t) {
                secondFailure.set(t);
              }
            });
    holder.start();
    assertTrue(entered.await(30, TimeUnit.SECONDS), "first assembly entered");
    contender.start();
    contender.join(30000);
    Throwable refused = secondFailure.get();
    assertTrue(
        refused instanceof DebugEpochStateSplice.Unservable,
        "concurrent tag-8 must refuse, got " + refused);
    assertTrue(
        refused.getMessage().contains("already running"),
        "refusal names single-flight, got " + refused.getMessage());
    release.countDown();
    holder.join(30000);
    // The flag is released: a later sequential tag-8 serves.
    byte[] out = second.snapshotForSession().answer(hex("82 00 82 00 82 06 82 09 81 08"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    assertArrayEquals(
        live, r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** R4 forge yield: the worker's priority is restored after the assembly. */
  @Test
  void tag8RestoresWorkerPriority() {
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
    int before = Thread.currentThread().getPriority();
    new LocalStateQueryDispatcher(2, stub)
        .snapshotForSession()
        .answer(hex("82 00 82 00 82 06 82 09 81 08"));
    assertEquals(before, Thread.currentThread().getPriority());
  }

  private static byte[] filled(byte b) {
    byte[] out = new byte[32];
    Arrays.fill(out, b);
    return out;
  }

  private static void assertNonce(CborReader r, byte[] expected) {
    assertEquals(2, r.readArrayHeader(), "a valued Nonce is [1, bstr32]");
    assertEquals(1, r.readUInt());
    assertArrayEquals(expected, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }
}
