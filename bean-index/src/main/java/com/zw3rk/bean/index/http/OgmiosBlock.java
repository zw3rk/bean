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
package com.zw3rk.bean.index.http;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;

/**
 * Render a stored (era-tagged) Conway block into the Ogmios {@code Block<Praos>} JSON shape (T1.10,
 * #61) for the chain-sync firehose's {@code RollForward}. We render the block <em>header</em> — the
 * fields Ogmios requires ({@code id, era, type, ancestor, height, size, slot, protocol, issuer}) —
 * by re-parsing the Conway {@code header_body} (the authoritative 10-field layout, mirroring {@link
 * BlockHeader}); the optional {@code transactions} array is omitted (Ogmios marks it non-required,
 * and bean streams the full block bytes alongside as {@code cbor}). A non-Conway view yields {@code
 * null} (the caller falls back to a cbor-only block).
 *
 * <p>All hashes/keys are lower-hex. The {@code header_body} field offsets are read directly from
 * the decoded header, never inferred.
 */
final class OgmiosBlock {

  private static final HexFormat HEX = HexFormat.of();

  private OgmiosBlock() {}

  /**
   * Render {@code blockBytes} (an era-tagged block, as stored) to an Ogmios {@code Block<Praos>}
   * object, or {@code null} if the block is not a decodable Conway block.
   */
  static String render(byte[] blockBytes) {
    BlockView view;
    try {
      view = BlockView.decode(blockBytes);
    } catch (RuntimeException notDecodable) {
      return null;
    }
    if (!view.isConway() || view.headerCbor().length == 0) {
      return null;
    }
    CborReader h = new CborReader(MemorySegment.ofArray(view.headerCbor()));
    h.readArrayHeader(); // header = [header_body, body_signature]
    h.readArrayHeader(); // header_body (10 fields)
    long blockNo = h.readUInt(); // 0 block_number
    long slot = h.readUInt(); // 1 slot
    byte[] prevHash = readPrevHash(h); // 2 prev_hash ($hash32 / nil at the genesis successor)
    byte[] issuerVkey = bytes(h); // 3 issuer cold vkey
    byte[] vrfVkey = bytes(h); // 4 vrf_vkey
    h.readArrayHeader(); // 5 vrf_cert = [output, proof]
    byte[] vrfOutput = bytes(h);
    byte[] vrfProof = bytes(h);
    long bodySize = h.readUInt(); // 6 block_body_size (unused: Ogmios size = whole-block bytes)
    bytes(h); // 7 block_body_hash (not part of the Ogmios block object)
    h.readArrayHeader(); // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
    byte[] hotVkey = bytes(h);
    long opcertCounter = h.readUInt();
    long kesPeriod = h.readUInt();
    bytes(h); // sigma (the KES signature over the opcert; not in the Ogmios opcert object)
    h.readArrayHeader(); // 9 protocol_version = [major, minor]
    long protocolMajor = h.readUInt();
    long protocolMinor = h.readUInt();

    String issuer =
        Json.obj()
            .str("verificationKey", HEX.formatHex(issuerVkey))
            .str("vrfVerificationKey", HEX.formatHex(vrfVkey))
            .raw(
                "operationalCertificate",
                Json.obj()
                    .num("count", opcertCounter)
                    .raw(
                        "kes",
                        Json.obj()
                            .num("period", kesPeriod)
                            .str("verificationKey", HEX.formatHex(hotVkey))
                            .build())
                    .build())
            .raw(
                "leaderValue",
                Json.obj()
                    .str("output", HEX.formatHex(vrfOutput))
                    .str("proof", HEX.formatHex(vrfProof))
                    .build())
            .build();

    Json.Obj block =
        Json.obj()
            .str("type", "praos")
            .str("era", "conway")
            .str("id", HEX.formatHex(view.headerHash()))
            .num("height", blockNo)
            .raw("size", Json.obj().num("bytes", blockBytes.length).build())
            .num("slot", slot)
            .raw(
                "protocol",
                Json.obj()
                    .raw(
                        "version",
                        Json.obj().num("major", protocolMajor).num("minor", protocolMinor).build())
                    .build())
            .raw("issuer", issuer);
    // ancestor: the parent block hash (Digest) — or the GenesisHash form at the genesis successor.
    if (prevHash.length == 0) {
      block.str("ancestor", "genesis");
    } else {
      block.str("ancestor", HEX.formatHex(prevHash));
    }
    return block.build();
  }

  /**
   * The Ogmios {@code Tip} ({@code {slot, id, height}}) of a block — used for the chain-sync
   * firehose's {@code tip} field, which (unlike {@code queryNetwork/tip}'s {@code PointOrOrigin})
   * requires the block {@code height}. {@code null} for a non-Conway/undecodable block.
   */
  static String tipOf(byte[] blockBytes) {
    BlockView view;
    try {
      view = BlockView.decode(blockBytes);
    } catch (RuntimeException notDecodable) {
      return null;
    }
    if (!view.isConway() || view.headerCbor().length == 0) {
      return null;
    }
    CborReader h = new CborReader(MemorySegment.ofArray(view.headerCbor()));
    h.readArrayHeader(); // [header_body, body_signature]
    h.readArrayHeader(); // header_body
    long blockNo = h.readUInt(); // 0 block_number
    long slot = h.readUInt(); // 1 slot
    return Json.obj()
        .num("slot", slot)
        .str("id", HEX.formatHex(view.headerHash()))
        .num("height", blockNo)
        .build();
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  /** prev_hash is a 32-byte hash, or null (CBOR major type 7) for the genesis successor. */
  private static byte[] readPrevHash(CborReader h) {
    if (h.peekMajorType() == 7) {
      h.readNull();
      return new byte[0];
    }
    return bytes(h);
  }
}
