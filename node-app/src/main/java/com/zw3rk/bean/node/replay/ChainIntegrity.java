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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.ConsensusProtocol;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The structural-integrity layer of the genesis-replay path (M8.1/M8.2): walk a contiguous run of
 * era-tagged blocks and check, for each, that (a) its body hashes to the value its header commits
 * to ({@link SegwitBlock#computedBodyHash} == header {@code block_body_hash}), and (b) it links to
 * its predecessor ({@code prev_hash == Blake2b256(previous header)}). This is the cryptographic
 * chain spine — header verification (leadership: VRF + overlay/{@code d}) and ledger application
 * layer on top of it.
 *
 * <p>Pure + side-effect-free. Era-dispatched via {@link ConsensusProtocol}: it decodes
 * <b>TPraos</b> headers (Shelley→Alonzo) and <b>Praos</b> headers (Babbage→Conway/Dijkstra), so the
 * spine spans the TPraos→Praos boundary. Byron OBFT headers are the remaining protocol (M8.8).
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by tests and integration tests
 * only — it has no main-source caller at all. Its output is a chain-spine report — a <b>harness
 * result, not consensus evidence</b>: the node never consults it to accept, reject, forge or serve
 * anything, and a divergence here cannot by itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class ChainIntegrity {

  private ChainIntegrity() {}

  /** The outcome of verifying a run: how many blocks checked, and the tip's header hash. */
  public record Result(int blocksVerified, byte[] tipHeaderHash) {
    public Result {
      tipHeaderHash = tipHeaderHash == null ? null : tipHeaderHash.clone();
    }
  }

  /**
   * Verify a contiguous run of raw {@code [blockArm, eraBlock]} blocks (e.g. from {@link
   * ImmutableChunk}). The first block's predecessor is not checked (it may start mid-chain); every
   * subsequent block must link to the one before.
   *
   * @throws IllegalStateException on a body-hash mismatch or a broken chain link
   * @throws IllegalArgumentException on an unsupported era's consensus protocol
   */
  public static Result verify(List<byte[]> rawBlocks) {
    byte[] prevHeaderHash = null;
    int index = 0;
    for (byte[] raw : rawBlocks) {
      SegwitBlock block = SegwitBlock.decode(raw);
      byte[] headerBytes = block.header();
      HeaderLink link = decodeHeaderLink(block, headerBytes);

      if (!bodyHashMatches(block, link.blockBodyHash)) {
        throw new IllegalStateException("block " + index + ": body hash != header commitment");
      }
      if (prevHeaderHash != null) {
        if (link.prevHash.isEmpty() || !Arrays.equals(link.prevHash.get(), prevHeaderHash)) {
          throw new IllegalStateException("block " + index + ": broken chain link to predecessor");
        }
      }
      prevHeaderHash = Blake2b.hash256(headerBytes); // header hash == block id / next prev_hash
      index++;
    }
    return new Result(index, prevHeaderHash);
  }

  /**
   * Whether the body hashes to the header's commitment. Dijkstra has two upstream rules and, per
   * the owner's rule of 2026-10-13, a body is accepted if it satisfies either. Pin (cardano-ledger
   * a8202cd7f3, {@code Dijkstra/BlockBody/Internal.hs:118}): one Blake2b-256 of the single
   * block_body, checked by the node's own accept-either framing check. Relays (conway-1.22.1.0,
   * same file {@code :213-239}, {@code hashDijkstraSegWits}): the merkle of the four or five
   * segments, which is {@link SegwitBlock#computedBodyHash}.
   */
  private static boolean bodyHashMatches(SegwitBlock block, byte[] committed) {
    if (Arrays.equals(committed, block.computedBodyHash())) {
      return true;
    }
    return block.era().filter(e -> e == Era.DIJKSTRA).isPresent()
        && block.segments().size() == 1
        && DijkstraNonSegregatedBody.bodyHashMatches(block.segments().get(0), committed);
  }

  /** The two header fields the chain spine needs, era-dispatched by consensus protocol. */
  private record HeaderLink(Optional<byte[]> prevHash, byte[] blockBodyHash) {}

  private static HeaderLink decodeHeaderLink(SegwitBlock block, byte[] headerBytes) {
    Era era = block.era().orElseThrow(() -> new IllegalArgumentException("unknown block era"));
    ConsensusProtocol protocol = ConsensusProtocol.forEra(era);
    return switch (protocol) {
      case TPRAOS -> {
        TPraosHeader h = TPraosHeader.decode(headerBytes);
        yield new HeaderLink(h.prevHash(), h.blockBodyHash());
      }
      case PRAOS -> {
        PraosHeader h = PraosHeader.decode(headerBytes);
        yield new HeaderLink(h.prevHash(), h.blockBodyHash());
      }
      case BYRON_OBFT ->
          throw new IllegalArgumentException(
              "Byron OBFT header dispatch not yet wired (TPraos + Praos so far)");
    };
  }
}
