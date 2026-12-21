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
import java.util.TreeMap;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusion;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusionInbound;
import com.zw3rk.bean.network.protocols.objectdiffusion.ObjectDiffusionOutbound;
import java.util.List;
import java.util.NavigableMap;
import java.util.function.BooleanSupplier;

/**
 * PerasVote ObjectDiffusion specialization (N2N {@link MiniProtocolId#PERAS_VOTE} 17): id {@code
 * PerasVoteId (roundNo, seatIndex)}, object {@code PerasVote}, caps {@code (50, 50, 50)}
 * (upstream {@code NodeToNode.hs}: maxUnacked from {@code miniProtocolParameters}, ids/objects
 * requests fixed at 50 with the tweag#97 TODO), frame cap {@value #FRAME_CAP_BYTES}. The
 * outbound reader serves the vote store's monotonic ticket cursor; the inbound writer runs
 * every received vote through the {@link PerasObjectAdmission} pre-crypto pipeline.
 */
public final class PerasVoteDiffusion {

  private PerasVoteDiffusion() {}

  /** Upstream caps: maxUnacked = perasVoteDiffusionMaxObjectsUnacknowledged (50), 50/50. */
  public static final ObjectDiffusion.Caps CAPS = new ObjectDiffusion.Caps(50, 50, 50);

  /** Frame cap (upstream ingress queue 50 × 1_000 + 10%): the mux-level batch bound. */
  public static final int FRAME_CAP_BYTES = 55_000;

  /** Single-object cap (M-7): one {@code [7, vote]} envelope bounded at 1_000 B on decode. */
  public static final int SINGLE_OBJECT_CAP_BYTES = PerasObjectAdmission.VOTE_MAX_ENCODED_BYTES;

  /** Dijkstra era index for the HardFork {@code [era, payload]} envelope (C-1). */
  public static final int ERA_INDEX = Era.DIJKSTRA.telescopeIndex();

  /**
   * The typed codec: vote-id ids (bare {@code [roundNo, seatIndex]}, no era tag upstream), vote
   * objects wrapped in the {@code OneEraPerasVote} envelope {@code [7, vote]} (C-1), with the
   * single-object bound enforced on the raw slice before decode (M-7).
   */
  public static ObjectDiffusion.Codec<PerasVoteId, PerasVote> codec() {
    return new ObjectDiffusion.Codec<>(
        (w, id) -> id.writeTo(w),
        PerasVoteId::readFrom,
        (w, vote) -> {
          w.writeArrayHeader(2);
          w.writeUInt(ERA_INDEX);
          vote.writeTo(w);
        },
        r -> {
          MemorySegment raw = r.readRawItem();
          if (raw.byteSize() > SINGLE_OBJECT_CAP_BYTES) {
            throw new CborException(
                "PerasVote wire object exceeds single-object cap: "
                    + raw.byteSize()
                    + " > "
                    + SINGLE_OBJECT_CAP_BYTES);
          }
          CborReader inner = new CborReader(raw);
          long arity = inner.readArrayHeader();
          if (arity != 2) {
            throw new CborException(
                "OneEraPerasVote: expected [eraIndex, vote] array of length 2, got " + arity);
          }
          long era = inner.readUInt();
          if (era != ERA_INDEX) {
            throw new CborException(
                "OneEraPerasVote: expected Dijkstra era index "
                    + ERA_INDEX
                    + ", got "
                    + Long.toUnsignedString(era));
          }
          return PerasVote.readFrom(inner);
        });
  }

  /** The ticket-cursor reader over {@code store} (upstream {@code makePerasVotePoolReader…}). */
  public static ObjectDiffusionOutbound.PoolReader<PerasVoteId, PerasVote> poolReader(
      PerasVoteStore store) {
    return new ObjectDiffusionOutbound.PoolReader<>() {
      @Override
      public PerasVoteId idOf(PerasVote vote) {
        return PerasVoteId.of(vote);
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
      public NavigableMap<Long, PerasVote> objectsAfter(long ticket, int max) {
        try {
          return store.getVotesAfter(ticket, max);
        } catch (IllegalStateException storeClosed) {
          return new TreeMap<>();
        }
      }

      @Override
      public NavigableMap<Long, PerasVote> awaitObjectsAfter(long ticket, int max)
          throws InterruptedException {
        try {
          return store.awaitVotesAfter(ticket, max);
        } catch (IllegalStateException storeClosed) {
          return new TreeMap<>();
        }
      }
    };
  }

  /** The admission-backed writer (upstream {@code makePerasVotePoolWriter…}). */
  public static ObjectDiffusionInbound.PoolWriter<PerasVoteId, PerasVote> poolWriter(
      PerasVoteStore store, PerasObjectAdmission admission, String peer) {
    return new ObjectDiffusionInbound.PoolWriter<>() {
      @Override
      public PerasVoteId idOf(PerasVote vote) {
        return PerasVoteId.of(vote);
      }

      @Override
      public boolean hasObject(PerasVoteId id) {
        // M-2: a closed vote store pre-acks everything so inbound exits cleanly on shutdown.
        return store.isClosed() || store.containsVote(id.roundNo(), id.seatIndex());
      }

      @Override
      public void addObjects(List<PerasVote> objects) {
        for (PerasVote vote : objects) {
          admission.admitVote(peer, vote);
        }
      }
    };
  }

  /** Outbound (responder) driver on {@code channel} serving {@code store}. */
  public static ObjectDiffusionOutbound<PerasVoteId, PerasVote> outbound(
      MuxChannel channel, PerasVoteStore store, String peer, ProtocolViolationLog violations) {
    return new ObjectDiffusionOutbound<>(
        channel, codec(), CAPS.maxUnacked(), poolReader(store), peer, violations);
  }

  /** Inbound (initiator) driver on {@code channel}, admitting through {@code admission}. */
  public static ObjectDiffusionInbound<PerasVoteId, PerasVote> inbound(
      MuxChannel channel,
      PerasVoteStore store,
      PerasObjectAdmission admission,
      String peer,
      ProtocolViolationLog violations,
      BooleanSupplier terminateRequested) {
    return new ObjectDiffusionInbound<>(
        channel, codec(), CAPS, poolWriter(store, admission, peer), peer, violations, terminateRequested);
  }
}
