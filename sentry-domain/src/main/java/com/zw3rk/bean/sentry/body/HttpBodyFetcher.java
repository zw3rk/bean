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
package com.zw3rk.bean.sentry.body;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * Production body fetcher: GET {@code <coordinatorUrl>/v1/bodies/<suffix>} and return the bytes.
 * Non-200 responses and transport failures are transient misses.
 */
public final class HttpBodyFetcher implements BodyFetcher {

  private final String base;
  private final HttpClient client;

  public HttpBodyFetcher(String coordinatorUrl) {
    this.base = coordinatorUrl.endsWith("/") ? coordinatorUrl : coordinatorUrl + "/";
    this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  @Override
  public Optional<byte[]> apply(String suffix) {
    try {
      HttpRequest req =
          HttpRequest.newBuilder(URI.create(base + "v1/bodies/" + suffix))
              .timeout(Duration.ofSeconds(20))
              .GET()
              .build();
      HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
      return resp.statusCode() == 200 ? Optional.of(resp.body()) : Optional.empty();
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return Optional.empty();
    }
  }
}
