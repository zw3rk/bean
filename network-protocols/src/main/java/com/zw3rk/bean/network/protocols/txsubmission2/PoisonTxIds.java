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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Txids whose served bodies broke tx-submission2 (undecodable, unrequested, wrong size), so no
 * session requests their bodies again for a while: a violation now closes the connection
 * (OWNER 2026-12-18) and the peer redials, and a relay that re-offers the same tx after the redial
 * would otherwise cycle the link on every session. A known-poison id is treated like one the
 * mempool already holds: acknowledged, never fetched — upstream does the same for ids it has seen.
 *
 * <p>Bounded: at most {@code max} ids (oldest dropped), each for {@code ttl} — a tx that only
 * shared a reply with the poison is fetched again after that. One process-wide instance ({@link
 * #installed()}), disabled unless installed. A bean producer boot ({@code --producer}) installs
 * one ({@link #fromSystemProperties}: {@code -Dcardano.bean.txsub.poison.max}, default 4096, and
 * {@code -Dcardano.bean.txsub.poison.ttlSeconds}, default 1800; {@code
 * -Dcardano.bean.txsub.poison.enabled=false} skips it). Other bean boots, bean-relay (a separate
 * application) and the tests run without one unless they install it.
 */
public final class PoisonTxIds {

  private static final System.Logger LOG = System.getLogger(PoisonTxIds.class.getName());

  /** Property for the entry cap. */
  public static final String MAX_PROPERTY = "cardano.bean.txsub.poison.max";

  /** Property for the time an id stays poison, in seconds. */
  public static final String TTL_PROPERTY = "cardano.bean.txsub.poison.ttlSeconds";

  private static final PoisonTxIds DISABLED = new PoisonTxIds(0, 0);

  private static volatile PoisonTxIds installed = DISABLED;

  /** The process-wide set; disabled (holds nothing) until {@link #install}. */
  public static PoisonTxIds installed() {
    return installed;
  }

  /** Install {@code set} process-wide; {@code null} disables. */
  public static void install(PoisonTxIds set) {
    installed = set == null ? DISABLED : set;
  }

  /** A set with the {@link #MAX_PROPERTY} and {@link #TTL_PROPERTY} bounds. */
  public static PoisonTxIds fromSystemProperties() {
    return new PoisonTxIds(
        (int) Long.getLong(MAX_PROPERTY, 4096L).longValue(),
        Long.getLong(TTL_PROPERTY, 1800L) * 1_000_000_000L);
  }

  private final Map<ByteBuffer, Long> expiry = new LinkedHashMap<>(); // guarded by itself
  private final java.util.concurrent.atomic.LongAdder hits =
      new java.util.concurrent.atomic.LongAdder();
  private final int max;
  private final long ttlNanos;

  /** A set of at most {@code max} ids, each poison for {@code ttlNanos}. */
  public PoisonTxIds(int max, long ttlNanos) {
    this.max = max;
    this.ttlNanos = ttlNanos;
  }

  /** The time an id stays poison. */
  public long ttlNanos() {
    return ttlNanos;
  }

  /** Whether {@code txId} is poison now in the installed set; a hit is counted. */
  public static boolean contains(byte[] txId) {
    PoisonTxIds set = installed;
    if (set.has(txId)) {
      set.hits.increment();
      return true;
    }
    return false;
  }

  /** Offers of a poison id skipped since this set was installed ({@code /metrics}). */
  public long hits() {
    return hits.sum();
  }

  /** Whether {@code txId} is poison now. */
  public boolean has(byte[] txId) {
    if (max <= 0) {
      return false;
    }
    long now = System.nanoTime();
    synchronized (expiry) {
      Long until = expiry.get(ByteBuffer.wrap(txId));
      if (until == null) {
        return false;
      }
      if (until - now <= 0) {
        expiry.remove(ByteBuffer.wrap(txId));
        return false;
      }
      return true;
    }
  }

  /** How many ids are held (expired ones included until next touched). */
  public int size() {
    synchronized (expiry) {
      return expiry.size();
    }
  }

  /** Mark {@code txId} poison for the TTL; a no-op on a disabled set. */
  public void add(byte[] txId) {
    if (max <= 0) {
      return;
    }
    long until = System.nanoTime() + ttlNanos;
    synchronized (expiry) {
      ByteBuffer k = ByteBuffer.wrap(txId.clone());
      expiry.remove(k);
      expiry.put(k, until);
      Iterator<ByteBuffer> oldest = expiry.keySet().iterator();
      while (expiry.size() > max && oldest.hasNext()) {
        oldest.next();
        oldest.remove();
      }
    }
  }

  /** The txids a reply fault names: riding on the fault as a suppressed throwable. */
  private static final class Offending extends RuntimeException {
    private final List<byte[]> ids;

    private Offending(List<byte[]> ids) {
      super("offending txids", null, false, false);
      this.ids = ids;
    }
  }

  /**
   * Name the txids {@code fault} concerns (a body of the wrong size, a txid answered twice, a body
   * under another era arm than requested), so {@link #onBadReply} poisons exactly those. Returns
   * {@code fault}.
   */
  public static <T extends RuntimeException> T offending(T fault, List<byte[]> ids) {
    if (fault != null && ids != null && !ids.isEmpty()) {
      fault.addSuppressed(new Offending(List.copyOf(ids)));
    }
    return fault;
  }

  private static List<byte[]> carriedIds(Throwable fault) {
    if (fault == null) {
      return List.of();
    }
    for (Throwable s : fault.getSuppressed()) {
      if (s instanceof Offending o) {
        return o.ids;
      }
    }
    return List.of();
  }

  /**
   * A {@code MsgReplyTxs} for {@code requested} broke the protocol with {@code fault}: poison the
   * ids whose bodies failed, and return them. Owner intent: poison what failed to decode, leave the
   * rest to the redial backoff. So:
   *
   * <ul>
   *   <li>{@code reply} null (the whole message did not decode): every requested id, since none
   *       can be told apart;
   *   <li>a fault that names its txids ({@link #offending}): exactly those;
   *   <li>a body that does not decode: its id, by the hash of its first item when that is a
   *       requested id; an undecodable body that cannot be attributed poisons every requested id
   *       without a verified body;
   *   <li>anything else (a body answering an id we did not ask for, more bodies than requested):
   *       none.
   * </ul>
   *
   * Never throws.
   */
  public static List<byte[]> onBadReply(
      List<TxSubmission2Message.TxIdAndSize> requested,
      TxSubmission2Message.ReplyTxs reply,
      String peer,
      Throwable fault) {
    PoisonTxIds set = installed;
    if (set.max <= 0) {
      return List.of();
    }
    try {
      Set<ByteBuffer> asked = new HashSet<>();
      for (TxSubmission2Message.TxIdAndSize id : requested) {
        asked.add(ByteBuffer.wrap(id.txId()));
      }
      Set<ByteBuffer> poison = new HashSet<>();
      List<byte[]> named = carriedIds(fault);
      if (reply == null) {
        poison.addAll(asked);
      } else if (!named.isEmpty()) {
        for (byte[] id : named) {
          if (asked.contains(ByteBuffer.wrap(id))) {
            poison.add(ByteBuffer.wrap(id));
          }
        }
      } else {
        Set<ByteBuffer> verified = new HashSet<>();
        boolean unattributed = false;
        for (int t = 0; t < reply.txs().size(); t++) {
          byte[] tx = reply.txs().get(t);
          try {
            verified.add(ByteBuffer.wrap(TxSubmission2Server.txIdOf(tx, reply.eraOf(t))));
          } catch (RuntimeException undecodable) {
            byte[] h = firstItemHash(tx);
            if (h != null && asked.contains(ByteBuffer.wrap(h))) {
              poison.add(ByteBuffer.wrap(h));
            } else {
              unattributed = true;
            }
          }
        }
        if (unattributed) {
          for (ByteBuffer id : asked) {
            if (!verified.contains(id)) {
              poison.add(id);
            }
          }
        }
      }
      if (poison.isEmpty()) {
        return List.of();
      }
      List<byte[]> out = new ArrayList<>(poison.size());
      List<String> hex = new ArrayList<>();
      for (ByteBuffer id : poison) {
        byte[] b = new byte[id.remaining()];
        id.duplicate().get(b);
        set.add(b);
        out.add(b);
        if (hex.size() < 8) {
          hex.add(HexFormat.of().formatHex(b));
        }
      }
      LOG.log(
          System.Logger.Level.WARNING,
          "tx-submission2: "
              + out.size()
              + " txid(s) from "
              + peer
              + " are poison for "
              + set.ttlNanos / 1_000_000_000L
              + " s (their bodies are not requested again from any peer): "
              + String.join(",", hex)
              + (out.size() > hex.size() ? ",…" : ""));
      return out;
    } catch (RuntimeException e) {
      return List.of();
    }
  }

  /** Blake2b-256 of the first item of a {@code [body, …]} tx, or null when not even that reads. */
  static byte[] firstItemHash(byte[] tx) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(tx));
      r.readArrayHeader();
      return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    } catch (RuntimeException e) {
      return null;
    }
  }
}
