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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusionInbound;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusionOutbound;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/**
 * PerasCert ObjectDiffusion specialization (N2N {@link MiniProtocolId#PERAS_CERT} 16): id {@code
 * PerasRoundNo}, object {@code PerasCert}, caps {@code (10, 10, 10)} (upstream {@code
 * NodeToNode.hs}: maxUnacked from {@code miniProtocolParameters}, ids/objects requests fixed at
 * 10 with the tweag#97 TODO), frame cap {@value #FRAME_CAP_BYTES}. The outbound reader serves
 * the cert store's monotonic ticket cursor; the inbound writer runs every received cert through
 * the {@link PerasObjectAdmission} pre-crypto pipeline before it touches the store.
 */
public final class PerasCertDiffusion {

  private PerasCertDiffusion() {}

  /** Upstream caps: maxUnacked = perasCertDiffusionMaxObjectsUnacknowledged (10), 10/10. */
  public static final ObjectDiffusion.Caps CAPS = new ObjectDiffusion.Caps(10, 10, 10);

  /** Frame cap (upstream ingress queue 10 × 20_000 + 10%): the mux-level batch bound. */
  public static final int FRAME_CAP_BYTES = 220_000;

  /** Single-object cap (M-7): one {@code [7, cert]} envelope bounded at 20_000 B on decode. */
  public static final int SINGLE_OBJECT_CAP_BYTES = PerasObjectAdmission.CERT_MAX_ENCODED_BYTES;

  /** Dijkstra era index for the HardFork {@code [era, payload]} envelope (C-1). */
  public static final int ERA_INDEX = Era.DIJKSTRA.telescopeIndex();

  /**
   * The typed codec: round-no ids (bare, no era tag upstream), cert objects wrapped in the
   * HardFork Combinator {@code OneEraPerasCert} envelope {@code [7, cert]} (C-1, upstream {@code
   * encodeNS}/{@code decodeNS}), with the single-object bound enforced on the raw slice before
   * any voters map is allocated (M-7).
   */
  public static ObjectDiffusion.Codec<PerasRoundNo, PerasCert> codec() {
    return new ObjectDiffusion.Codec<>(
        (w, id) -> id.writeTo(w),
        PerasRoundNo::readFrom,
        (w, cert) -> {
          w.writeArrayHeader(2);
          w.writeUInt(ERA_INDEX);
          cert.writeTo(w);
        },
        r -> {
          MemorySegment raw = r.readRawItem();
          if (raw.byteSize() > SINGLE_OBJECT_CAP_BYTES) {
            throw new CborException(
                "PerasCert wire object exceeds single-object cap: "
                    + raw.byteSize()
                    + " > "
                    + SINGLE_OBJECT_CAP_BYTES);
          }
          CborReader inner = new CborReader(raw);
          long arity = inner.readArrayHeader();
          if (arity != 2) {
            throw new CborException(
                "OneEraPerasCert: expected [eraIndex, cert] array of length 2, got " + arity);
          }
          long era = inner.readUInt();
          if (era != ERA_INDEX) {
            throw new CborException(
                "OneEraPerasCert: expected Dijkstra era index "
                    + ERA_INDEX
                    + ", got "
                    + Long.toUnsignedString(era));
          }
          return PerasCert.readFrom(inner);
        });
  }

  /** The ticket-cursor reader over {@code store} (upstream {@code makePerasCertPoolReader…}). */
  public static ObjectDiffusionOutbound.PoolReader<PerasRoundNo, PerasCert> poolReader(
      PerasCertStore store) {
    return new ObjectDiffusionOutbound.PoolReader<>() {
      @Override
      public PerasRoundNo idOf(PerasCert cert) {
        return cert.roundNo();
      }

      @Override
      public long zeroTicket() {
        return 0L;
      }

      @Override
      public boolean isClosed() {
        return store.isClosed();
      }

      @Override
      public NavigableMap<Long, PerasCert> objectsAfter(long ticket, int max) {
        NavigableMap<Long, PerasCert> out = new TreeMap<>();
        try {
          store.getCertsAfter(ticket, max).forEach((t, stored) -> out.put(t, stored.cert()));
        } catch (IllegalStateException storeClosed) {
          return out; // C-3/M-2: a closed store reads as empty; the driver exits on isClosed()
        }
        return out;
      }

      @Override
      public NavigableMap<Long, PerasCert> awaitObjectsAfter(long ticket, int max)
          throws InterruptedException {
        NavigableMap<Long, PerasCert> out = new TreeMap<>();
        try {
          store.awaitCertsAfter(ticket, max).forEach((t, stored) -> out.put(t, stored.cert()));
        } catch (IllegalStateException storeClosed) {
          return out;
        }
        return out;
      }
    };
  }

  /** The admission-backed writer (upstream {@code makePerasCertPoolWriter…}). */
  public static ObjectDiffusionInbound.PoolWriter<PerasRoundNo, PerasCert> poolWriter(
      PerasCertStore store, PerasObjectAdmission admission, String peer) {
    return new ObjectDiffusionInbound.PoolWriter<>() {
      @Override
      public PerasRoundNo idOf(PerasCert cert) {
        return cert.roundNo();
      }

      @Override
      public boolean hasObject(PerasRoundNo id) {
        try {
          // M-6: pruned rounds (summaries + floor) count as known, not as downloadable.
          return store.hasKnownRound(id);
        } catch (IllegalStateException storeClosed) {
          return true; // M-2: closed store pre-acks everything; inbound must not crash on shutdown
        }
      }

      @Override
      public void addObjects(List<PerasCert> objects) {
        for (PerasCert cert : objects) {
          admission.admitCert(peer, cert);
        }
      }
    };
  }

  /** Outbound (responder) driver on {@code channel} serving {@code store}. */
  public static ObjectDiffusionOutbound<PerasRoundNo, PerasCert> outbound(
      MuxChannel channel, PerasCertStore store, String peer, ProtocolViolationLog violations) {
    return new ObjectDiffusionOutbound<>(
        channel, codec(), CAPS.maxUnacked(), poolReader(store), peer, violations);
  }

  /** Inbound (initiator) driver on {@code channel}, admitting through {@code admission}. */
  public static ObjectDiffusionInbound<PerasRoundNo, PerasCert> inbound(
      MuxChannel channel,
      PerasCertStore store,
      PerasObjectAdmission admission,
      String peer,
      ProtocolViolationLog violations,
      BooleanSupplier terminateRequested) {
    return new ObjectDiffusionInbound<>(
        channel, codec(), CAPS, poolWriter(store, admission, peer), peer, violations, terminateRequested);
  }
}
