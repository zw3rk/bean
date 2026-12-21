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

import com.zw3rk.bean.network.mux.MiniProtocolId;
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

  /** Frame/encoded cap (upstream ingress queue 10 × 20_000 + 10%). */
  public static final int FRAME_CAP_BYTES = PerasObjectAdmission.CERT_MAX_ENCODED_BYTES;

  /** The typed codec: round-no ids, cert objects. */
  public static ObjectDiffusion.Codec<PerasRoundNo, PerasCert> codec() {
    return new ObjectDiffusion.Codec<>(
        (w, id) -> id.writeTo(w),
        PerasRoundNo::readFrom,
        (w, cert) -> cert.writeTo(w),
        PerasCert::readFrom);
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
      public NavigableMap<Long, PerasCert> objectsAfter(long ticket, int max) {
        NavigableMap<Long, PerasCert> out = new TreeMap<>();
        store.getCertsAfter(ticket, max).forEach((t, stored) -> out.put(t, stored.cert()));
        return out;
      }

      @Override
      public NavigableMap<Long, PerasCert> awaitObjectsAfter(long ticket, int max)
          throws InterruptedException {
        NavigableMap<Long, PerasCert> out = new TreeMap<>();
        store.awaitCertsAfter(ticket, max).forEach((t, stored) -> out.put(t, stored.cert()));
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
        return store.cert(id).isPresent()
            || store.latestCertSeen().map(s -> s.roundNo().equals(id)).orElse(false);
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
