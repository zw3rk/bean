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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Era-neutral block→{@link IngestBlock} decode shared by both ingest sources ({@link
 * N2nBlockSource} live, {@link ImmutableDbBackfill} offline). bean-index indexes <b>Conway and
 * Dijkstra</b> ranking blocks: both carry the four Conway segwit body segments ({@code
 * transaction_bodies}, {@code transaction_witness_sets}, {@code auxiliary_data_set}, {@code
 * invalid_transactions}), positionally identical, so the transactions decode the same way for both.
 * A Dijkstra (Leios) ranking block appends <b>two trailing Leios cert-or-placeholder segments</b>
 * (confirmed: seg4 = {@code leios_cert}, seg5 = {@code peras_cert}), carried opaquely (raw bytes,
 * or absent for the no-cert placeholders {@code []} / CBOR {@code null}) so the existing
 * projections — which read only the transactions — index a Dijkstra block exactly as they do a
 * Conway one.
 *
 * <p>Skipping Dijkstra here would silently wedge the index at the Conway→Dijkstra hard fork (the
 * magic-164 Leios testnet forks at epoch&nbsp;4), so this decode accepts both eras and returns
 * {@link Optional#empty()} only for an era bean does not parse (Byron..Babbage backward, or a
 * future arm).
 */
final class CardanoBlockDecode {

  private CardanoBlockDecode() {}

  /** A CBOR {@code null} body segment is the single byte {@code 0xf6} — the {@code / nil} arm. */
  private static final byte[] CBOR_NULL = {(byte) 0xf6};

  /**
   * The dijkstra.cddl {@code leios_cert = []} (resp. {@code peras_cert = []}) no-cert placeholder
   * is the single byte {@code 0x80} — an empty CBOR array. On the live magic-164 chain a large
   * fraction of ranking blocks carry {@code leios_cert = []} (the rest carry {@code nil}); {@code
   * peras_cert} is always {@code nil}. Both {@code []} and {@code nil} mean "no certificate".
   */
  private static final byte[] CBOR_EMPTY_ARRAY = {(byte) 0x80};

  /**
   * Decode a parsed {@link BlockView} into an {@link IngestBlock}, or {@link Optional#empty()} to
   * skip it. Accepts Conway <b>or</b> Dijkstra; for Dijkstra the body hash is verified against the
   * header first (defence in depth — never feed a corrupt block to the index) and the two trailing
   * Leios segments are captured under neutral names.
   */
  static Optional<IngestBlock> decode(BlockView view, IndexPoint point, long blockNo) {
    if (view.isConway()) {
      ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
      return Optional.of(withHeader(view, point, blockNo, body.transactions(), Optional.empty()));
    }
    if (view.isDijkstra()) {
      return decodeDijkstra(view, point, blockNo);
    }
    // A recognised-but-not-parsed era (pre-Conway) or an unknown arm: bean-index only indexes the
    // Praos-shaped, segwit-bodied eras (Conway, Dijkstra). Skip it.
    return Optional.empty();
  }

  /**
   * Decode a Dijkstra ranking block: the transactions come from the first four (Conway) body
   * segments — the same call the live node follower uses ({@code NodeFollower}: {@code
   * ConwayBlockBody.decode(view.bodySegments().subList(0, 4))}); segments 4 ({@code leios_cert})
   * and 5 ({@code peras_cert}) are the two Leios cert-or-placeholder segments, captured verbatim
   * (or absent for the {@code []} / CBOR {@code null} placeholders). Before emitting, the
   * recomputed body hash (over <em>all six</em> segments) must equal the header's committed {@code
   * block_body_hash}; on mismatch we log and skip rather than admit a corrupt block.
   */
  private static Optional<IngestBlock> decodeDijkstra(
      BlockView view, IndexPoint point, long blockNo) {
    List<byte[]> segments = view.bodySegments();
    if (segments.size() != 6) {
      // A Dijkstra block has exactly six body segments (four Conway + two Leios). Anything else is
      // a malformed/ truncated body; refuse it rather than index a partial block.
      System.err.println(
          "[ingest] skipping Dijkstra block at "
              + point
              + ": expected 6 body segments, got "
              + segments.size());
      return Optional.empty();
    }
    if (!Arrays.equals(view.computedBodyHash(), view.header().bodyHash())) {
      // The header commits to Blake2b256(‖ Blake2b256(segᵢ)) over all six segments; a body whose
      // hash does not match must never reach the index (CONS-3 defence in depth).
      System.err.println("[ingest] skipping Dijkstra block at " + point + ": body-hash mismatch");
      return Optional.empty();
    }
    ConwayBlockBody body = ConwayBlockBody.decode(segments.subList(0, 4));
    // seg4 = leios_cert, seg5 = peras_cert (confirmed identity; both StrictMaybe, carried raw).
    IngestBlock.RbLeios leios =
        new IngestBlock.RbLeios(strictMaybe(segments.get(4)), strictMaybe(segments.get(5)));
    return Optional.of(withHeader(view, point, blockNo, body.transactions(), Optional.of(leios)));
  }

  /**
   * Build the {@link IngestBlock}, capturing the header protocol version (Koios {@code
   * epoch_block_protocols}) <b>and</b> the block issuer's pool id (the reward-calc input) from
   * {@link BlockView#header()} — for <b>both</b> the Conway and Dijkstra paths. {@code BlockView}
   * carries the decoded header for either era, so the era-neutral decode preserves master's
   * proto-version + issuer capture <em>everywhere</em> (fix 7264ffdfb), not just the Conway-only
   * path it originally landed on. {@code leios} carries the two trailing Leios segments for Dijkstra,
   * {@link Optional#empty()} for Conway.
   */
  private static IngestBlock withHeader(
      BlockView view,
      IndexPoint point,
      long blockNo,
      List<ConwayBlockBody.BlockTransaction> transactions,
      Optional<IngestBlock.RbLeios> leios) {
    return new IngestBlock(
        point,
        blockNo,
        transactions,
        (int) view.header().protocolMajor(),
        (int) view.header().protocolMinor(),
        view.header().issuerVkeyHash(),
        leios);
  }

  /**
   * A Leios cert-or-placeholder body segment classified to "absent vs present". Per dijkstra.cddl
   * (cardano-ledger @ {@code leios-prototype}) the field is {@code leios_cert / nil} (resp. {@code
   * peras_cert / nil}) where the no-cert placeholder {@code leios_cert = []} is an empty CBOR
   * array: <b>both</b> the empty-array placeholder ({@code 0x80}) and CBOR {@code null} ({@code
   * 0xf6}) mean "no certificate" ⇒ {@link Optional#empty()}. A real certificate is a populated
   * (non-empty) structure, carried verbatim as its raw bytes.
   *
   * <p>Mirrors the #125 fix in {@code consensus}'s {@code DijkstraBlock.strictMaybe} ({@code
   * a987211c3}). Treating only {@code nil} as absent over-reported {@code leios_cert} presence for
   * the {@code []} placeholder — inflating {@code OnChainLeiosIndex}'s certifying-RB counts (a
   * large fraction of live magic-164 RBs carry {@code leios_cert = []}). The segment
   * <em>identity</em> is confirmed (seg4 = leios_cert, seg5 = peras_cert) but the cert body is
   * deliberately <b>not</b> parsed here — the cert CDDL is not yet frozen (bean-index Leios plan,
   * Phase&nbsp;C); we only record presence/absence and the raw bytes.
   */
  static Optional<byte[]> strictMaybe(byte[] segment) {
    if (segment == null
        || Arrays.equals(segment, CBOR_NULL)
        || Arrays.equals(segment, CBOR_EMPTY_ARRAY)) {
      return Optional.empty();
    }
    return Optional.of(segment);
  }
}
