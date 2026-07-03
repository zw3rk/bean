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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * The <b>LeiosNotify</b> mini-protocol of the live Leios testnet (mux id <b>18</b>) — the exact
 * demo wire of {@code LeiosDemoOnlyTestNotify} (ch1bo PR #2074). One pull/credit stream carries EB
 * announcements, fetch offers, and committee votes. Tags ({@code [key, …]}):
 *
 * <pre>
 *   [0]                              MsgLeiosNotificationRequestNext   (consumer)
 *   [1, [ebHash, ebSize]]            MsgLeiosBlockAnnouncement
 *   [2, point, word32 size]          MsgLeiosBlockOffer
 *   [3, point]                       MsgLeiosBlockTxsOffer
 *   [4, [* vote]]                    MsgLeiosVotes   (vote = [slot, ebHash, word16 voterId, dsig])
 *   [5]                              MsgDone
 * </pre>
 *
 * Decoded with the lenient {@link DemoCbor} (the testnet emits fixed-width ints); encoded with
 * bean's canonical {@code CborWriter} (cborg accepts canonical). See {@code
 * lode/research/leios/testnet-wire.md}. PIN-AT-BUILD: prototype wire with <b>mocked DSIGN
 * votes</b>.
 */
public sealed interface DemoLeiosNotify {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 18;

  /** {@code [ebHash, ebSize]} — an announced EB and its byte size. */
  record Announcement(byte[] ebHash, long ebSize) {
    public Announcement {
      ebHash = ebHash.clone();
    }

    @Override
    public byte[] ebHash() {
      return ebHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Announcement a && a.ebSize == ebSize && Arrays.equals(a.ebHash, ebHash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(ebSize) + Arrays.hashCode(ebHash);
    }

    @Override
    public String toString() {
      return "Announcement(eb=" + HexFormat.of().formatHex(ebHash) + ", size=" + ebSize + ")";
    }
  }

  /** A committee vote: {@code [slot, ebHash, word16 voterId, dsig]} (mocked DSIGN signature). */
  record Vote(long slot, byte[] ebHash, int voterId, byte[] signature) {
    public Vote {
      ebHash = ebHash.clone();
      signature = signature.clone();
    }

    @Override
    public byte[] ebHash() {
      return ebHash;
    }

    @Override
    public byte[] signature() {
      return signature;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Vote v
          && v.slot == slot
          && v.voterId == voterId
          && Arrays.equals(v.ebHash, ebHash)
          && Arrays.equals(v.signature, signature);
    }

    @Override
    public int hashCode() {
      int h = Long.hashCode(slot);
      h = 31 * h + voterId;
      h = 31 * h + Arrays.hashCode(ebHash);
      return 31 * h + Arrays.hashCode(signature);
    }

    /**
     * The verbatim single-vote CBOR array {@code [slot, ebHash, word16 voterId, dsig]} — the same
     * per-vote shape emitted inside a {@link Votes} message. Used as the {@code rawBytes}
     * traceability bytes when this demo-wire vote is normalized into the index (forward-graft
     * #164).
     */
    public byte[] encode() {
      CborWriter w = new CborWriter();
      w.writeArrayHeader(4)
          .writeUInt(slot)
          .writeBytes(ebHash)
          .writeUInt(voterId)
          .writeBytes(signature);
      return w.toByteArray();
    }
  }

  record RequestNext() implements DemoLeiosNotify {}

  record BlockAnnouncement(Announcement announcement) implements DemoLeiosNotify {}

  record BlockOffer(DemoPoint point, long ebSize) implements DemoLeiosNotify {}

  record BlockTxsOffer(DemoPoint point) implements DemoLeiosNotify {}

  record Votes(List<Vote> votes) implements DemoLeiosNotify {
    public Votes {
      votes = List.copyOf(votes);
    }
  }

  record Done() implements DemoLeiosNotify {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext ignored -> w.writeArrayHeader(1).writeUInt(0);
      case BlockAnnouncement m -> {
        w.writeArrayHeader(2).writeUInt(1);
        w.writeArrayHeader(2)
            .writeBytes(m.announcement().ebHash())
            .writeUInt(m.announcement().ebSize());
      }
      case BlockOffer m -> {
        w.writeArrayHeader(3).writeUInt(2);
        m.point().encode(w);
        w.writeUInt(m.ebSize());
      }
      case BlockTxsOffer m -> {
        w.writeArrayHeader(2).writeUInt(3);
        m.point().encode(w);
      }
      case Votes m -> {
        w.writeArrayHeader(2).writeUInt(4);
        w.writeArrayHeader(m.votes().size());
        for (Vote v : m.votes()) {
          w.writeArrayHeader(4)
              .writeUInt(v.slot())
              .writeBytes(v.ebHash())
              .writeUInt(v.voterId())
              .writeBytes(v.signature());
        }
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(5);
    }
    return w.toByteArray();
  }

  static DemoLeiosNotify decode(byte[] bytes) {
    return decode(new DemoCbor(bytes));
  }

  static DemoLeiosNotify decode(DemoCbor r) {
    r.readArrayLen();
    int key = Math.toIntExact(r.readUInt());
    return switch (key) {
      case 0 -> new RequestNext();
      case 1 -> {
        r.readArrayLen(); // [ebHash, ebSize]
        byte[] ebHash = r.readBytes();
        long ebSize = r.readUInt();
        yield new BlockAnnouncement(new Announcement(ebHash, ebSize));
      }
      case 2 -> {
        DemoPoint p = DemoPoint.decode(r);
        long sz = r.readUInt();
        yield new BlockOffer(p, sz);
      }
      case 3 -> new BlockTxsOffer(DemoPoint.decode(r));
      case 4 -> {
        long n = r.readArrayLen();
        List<Vote> votes = new ArrayList<>((int) Math.min(n, 1 << 16));
        for (long i = 0; i < n; i++) {
          r.readArrayLen(); // 4
          long slot = r.readUInt();
          byte[] ebHash = r.readBytes();
          int voterId = Math.toIntExact(r.readUInt());
          byte[] sig = r.readBytes();
          votes.add(new Vote(slot, ebHash, voterId, sig));
        }
        yield new Votes(votes);
      }
      case 5 -> new Done();
      default -> throw new IllegalStateException("unexpected LeiosNotify key " + key);
    };
  }
}
