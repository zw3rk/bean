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
package com.zw3rk.bean.sentry.protocol;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Privacy-preserving peer identity (design §8). A peer's address is never uploaded raw; instead we
 * emit {@code HMAC-SHA256(dailySecret, "ip:port:magic")} as hex, keyed by a daily-rotated secret.
 * Within one key window the central side can still correlate a peer's behaviour, but long-term
 * cross-window tracking is bounded. Uses the JDK's {@code Mac} (no bean crypto dependency).
 */
public final class PeerHmac {

  private PeerHmac() {}

  /** The HMAC of {@code host:port:magic} under {@code dailySecret}, hex-encoded. */
  public static String of(byte[] dailySecret, String host, int port, long magic) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(dailySecret, "HmacSHA256"));
      byte[] digest =
          mac.doFinal((host + ":" + port + ":" + magic).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      throw new IllegalStateException("HmacSHA256 unavailable", e);
    }
  }
}
