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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.BlobStore;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * Durably archives an off-chain CIP-26 token-registry entry (Workstream F;
 * lode/plan/bean-sentry-enrichment-design.md §F). Unlike a pool/DRep/governance anchor, a CIP-26
 * entry has <b>no on-chain hash</b> to verify against — it is third-party off-chain data ({@code
 * cardano-foundation/cardano-token-registry}) that rots like any URL. So we snapshot it: the entry
 * is serialised canonically, self-hashed (Blake2b-256), stored content-addressed in the same {@link
 * BlobStore} as the verified anchors ({@code raw/<network>/meta/<hash>}), and recorded as a {@code
 * metadata_anchor} row with {@code anchor_kind = 'cip26'}. The row's {@code hash_verified} is
 * {@code OK} meaning <em>archived</em> (self-consistent) — there is no registered hash to match —
 * and the parsed {@code ticker}/{@code name} are surfaced as the row's convenience fields.
 */
public final class Cip26Archive {

  private Cip26Archive() {}

  /** Snapshot {@code entry} into {@code store} and return its {@code metadata_anchor} row. */
  public static MetadataArchive.ArchiveRow archive(
      Cip26Entry entry, String network, BlobStore store, long nowEpochSec) {
    byte[] canonical = canonicalBytes(entry);
    String hashHex = HexFormat.of().formatHex(Blake2b.hash256(canonical));
    String key = "raw/" + network + "/meta/" + hashHex;
    store.put(key, canonical);
    return new MetadataArchive.ArchiveRow(
        network,
        "cip26",
        entry.subject(),
        orEmpty(entry.url()),
        hashHex,
        key,
        "OK",
        // A CIP-26 registry entry is self-archived, not HTTP-fetched: no fetch reason/status/URL.
        AnchorResolver.FailReason.NONE.name(),
        0,
        "",
        orEmpty(entry.ticker()),
        orEmpty(entry.name()),
        "",
        nowEpochSec,
        nowEpochSec,
        nowEpochSec);
  }

  /**
   * A deterministic JSON serialisation of the entry's fields in fixed order, so the same registry
   * entry always content-addresses to the same blob (idempotent archive / dedup). Absent fields are
   * the literal {@code null}.
   */
  static byte[] canonicalBytes(Cip26Entry e) {
    StringBuilder b = new StringBuilder(256).append('{');
    b.append("\"subject\":").append(q(e.subject())).append(',');
    b.append("\"name\":").append(q(e.name())).append(',');
    b.append("\"ticker\":").append(q(e.ticker())).append(',');
    b.append("\"decimals\":").append(e.decimals() == null ? "null" : e.decimals().toString());
    b.append(',').append("\"url\":").append(q(e.url())).append(',');
    b.append("\"description\":").append(q(e.description())).append(',');
    b.append("\"logo\":").append(q(e.logoBase64()));
    return b.append('}').toString().getBytes(StandardCharsets.UTF_8);
  }

  private static String orEmpty(String s) {
    return s == null ? "" : s;
  }

  /** JSON-encode a string, or the literal {@code null}. */
  private static String q(String s) {
    if (s == null) {
      return "null";
    }
    StringBuilder b = new StringBuilder(s.length() + 2).append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }
}
