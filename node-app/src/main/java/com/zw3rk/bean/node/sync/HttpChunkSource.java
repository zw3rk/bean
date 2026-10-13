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
package com.zw3rk.bean.node.sync;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * A {@link ChunkSource} that pulls immutable {@code *.chunk} files over HTTP from a mirror — the
 * turbo bulk-download path (M8-net #29), the daedalus-turbo model: fetch whole chunks from a CDN /
 * file server in parallel, bypassing the ChainSync header protocol entirely. The mirror is
 * <b>untrusted plumbing</b>: every block is re-validated downstream ({@link ChainStore}: UTXOW
 * witnesses + value conservation + chain-link continuity), so a corrupt or hostile mirror is
 * caught, not believed — only the genesis config (and a weak-subjectivity tip checkpoint) is
 * trusted.
 *
 * <p>Chunk {@code i} is {@code <baseUrl>/<NNNNN>.chunk} (zero-padded, matching the on-disk
 * ImmutableDB layout). {@link java.net.http.HttpClient} is thread-safe, so the turbo engine fans
 * out {@link #fetchChunk} across its pool. {@code chunkCount} is supplied by the operator (or
 * probed elsewhere); a 404 / non-200 surfaces as an exception that fails the run rather than
 * corrupting it.
 */
public final class HttpChunkSource implements ChunkSource {

  /**
   * AR4-09b: hard ceiling on a single downloaded chunk (generously above any real Mithril chunk).
   */
  private static final int MAX_CHUNK_BYTES = 256 * 1024 * 1024;

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
  private final String baseUrl;
  private final long count;
  private final int padWidth;

  /**
   * @param baseUrl the mirror base (e.g. {@code https://mirror.example/mainnet/immutable}); a
   *     trailing slash is optional
   * @param chunkCount the number of chunks to fetch (indices {@code 0..chunkCount-1})
   * @param padWidth the chunk-file zero-pad width (cardano-node uses 5: {@code 00000.chunk})
   */
  public HttpChunkSource(String baseUrl, long chunkCount, int padWidth) {
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.count = chunkCount;
    this.padWidth = padWidth;
  }

  @Override
  public long chunkCount() {
    return count;
  }

  @Override
  public byte[] fetchChunk(long index) {
    String url = baseUrl + "/" + String.format("%0" + padWidth + "d.chunk", index);
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(5)).GET().build();
    try {
      // AR4-09b: cap the download. ofByteArray() buffers whatever a mirror returns with no ceiling
      // ("untrusted plumbing", this class's own javadoc). A Mithril immutable-DB chunk is bounded;
      // MAX_CHUNK_BYTES is a generous ceiling above any real chunk, so an honest fetch is
      // unaffected
      // but a hostile/broken mirror cannot drive unbounded heap. Reject a declared Content-Length
      // over the cap up front, and enforce it again while reading (a lying length).
      HttpResponse<java.io.InputStream> resp =
          http.send(req, HttpResponse.BodyHandlers.ofInputStream());
      if (resp.statusCode() != 200) {
        // N23: never drain an error body (the cap below applies to 200 only): closing cancels the
        // subscription and drops the connection, so a mirror cannot make us read without bound.
        try {
          resp.body().close();
        } catch (IOException ignored) {
          // best-effort close
        }
        throw new IOException("chunk " + index + " HTTP " + resp.statusCode() + " from " + url);
      }
      long declared = resp.headers().firstValueAsLong("content-length").orElse(-1L);
      if (declared > MAX_CHUNK_BYTES) {
        // Q27: release the connection before refusing.
        try {
          resp.body().close();
        } catch (IOException ignored) {
          // best-effort close
        }
        throw new IOException(
            "chunk " + index + " declares " + declared + " bytes > cap " + MAX_CHUNK_BYTES);
      }
      try (java.io.InputStream in = resp.body()) {
        byte[] body = in.readNBytes(MAX_CHUNK_BYTES + 1);
        if (body.length > MAX_CHUNK_BYTES) {
          throw new IOException(
              "chunk " + index + " exceeded the " + MAX_CHUNK_BYTES + "-byte cap");
        }
        return body;
      }
    } catch (IOException e) {
      throw new java.io.UncheckedIOException("fetching chunk " + index + " from " + url, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("interrupted fetching chunk " + index, e);
    }
  }
}
