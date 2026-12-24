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
package com.zw3rk.bean.consensus;

/**
 * The CIP-0203 self-reported software tag a block header carries as its protocol-minor version —
 * cardano-node {@code #6817} ("Tag forged block headers with the node version as of CIP-0203",
 * {@code Cardano.Node.Protocol.SoftwareTag} + {@code cip-0203-payload-definition.json}).
 *
 * <p>A tag is scheme 0: a 22-bit payload above an 8-bit implementation identifier. Layout 0 of
 * the payload definition lays the payload out as {@code releaseMajor} (bits 8–15), {@code
 * releaseMinor} (bits 4–7) and {@code releasePatch} (bits 0–3); bits 20–21 hold the layout
 * version (0 here) and bits 16–19 are reserved 0. For cardano-node 12.0.0 the tag is {@code
 * 0x000c0010} = {@value #CARDANO_NODE_12_0_0}; for 11.3.0 it was {@code 0x000b3010} = 733200.
 *
 * <p>Bean's forge path stamps {@link BlockForge#protocolMinor()} instead (default {@code 67},
 * overridable by {@code -Dcardano.bean.forge.protocolMinor}) — the minor is consensus-irrelevant
 * (only the major is validated), so this helper is deliberately <em>not</em> wired into the
 * default: it exists so a bean operator can stamp the interoperable 12.0.0 tag with {@code
 * -Dcardano.bean.forge.protocolMinor=786448}, and so tests can pin decoding/validation of a
 * 12.0.0-tagged header byte-for-byte.
 */
public final class Cip0203SoftwareTag {

  /** The CIP-0203 implementation identifier of cardano-node (upstream {@code SoftwareTag.hs}). */
  public static final int CARDANO_NODE_IMPLEMENTATION_ID = 16;

  /** cardano-node 12.0.0's software tag: {@code 0x000c0010} = 786448 ({@code #6817}). */
  public static final int CARDANO_NODE_12_0_0 = mkSoftwareTag(CARDANO_NODE_IMPLEMENTATION_ID, versionPayload(12, 0, 0));

  private Cip0203SoftwareTag() {}

  /** A scheme-0 tag: the 22-bit payload above the 8-bit implementation identifier. */
  public static int mkSoftwareTag(int implementationId, int payload) {
    if (implementationId < 0 || implementationId > 0xFF) {
      throw new IllegalArgumentException(
          "implementation id must fit 8 bits: " + implementationId);
    }
    return ((payload & 0x3FFFFF) << 8) | implementationId;
  }

  /**
   * The version as layout 0 of {@code cip-0203-payload-definition.json} lays it out, or 0 if a
   * component does not fit its bits (major {@code < 256}, minor/patch {@code < 16}) — upstream's
   * {@code versionPayload} rule.
   */
  public static int versionPayload(int major, int minor, int patch) {
    if (major < 0 || major >= 256) {
      return 0;
    }
    if (minor < 0 || minor >= 16 || patch < 0 || patch >= 16) {
      return 0;
    }
    return (major << 8) | (minor << 4) | patch;
  }

  /** The 8-bit implementation identifier of {@code tag}. */
  public static int implementationId(int tag) {
    return tag & 0xFF;
  }

  /** The 22-bit payload of {@code tag}. */
  public static int payload(int tag) {
    return (tag >>> 8) & 0x3FFFFF;
  }

  /** Layout-0 {@code releaseMajor}: payload bits 8–15. */
  public static int releaseMajor(int tag) {
    return (payload(tag) >>> 8) & 0xFF;
  }

  /** Layout-0 {@code releaseMinor}: payload bits 4–7. */
  public static int releaseMinor(int tag) {
    return (payload(tag) >>> 4) & 0xF;
  }

  /** Layout-0 {@code releasePatch}: payload bits 0–3. */
  public static int releasePatch(int tag) {
    return payload(tag) & 0xF;
  }
}
