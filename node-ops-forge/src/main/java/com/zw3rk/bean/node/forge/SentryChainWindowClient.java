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
package com.zw3rk.bean.node.forge;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Narrow, pure-JDK client for the fields passive adoption analysis needs from {@code /v1/chain}.
 *
 * <p>This intentionally does not reuse the retained node's broader passive-fork tooling. The parser
 * rejects bodies larger than 4 MiB, nesting deeper than 32, strings larger than 1 MiB, and more
 * than 50,000 aggregate object/array entries.
 */
public final class SentryChainWindowClient {

  public static final String DEFAULT_BASE_URL = "https://sentry-api.kalxas.com";
  public static final String DEFAULT_AUTH_HEADER = "Basic a2FseGFzOmJldGE=";
  public static final String AUTH_ENV_VAR = "SENTRY_API_BASIC_AUTH";

  private static final int MAX_BODY_CHARS = 4 * 1024 * 1024;
  private static final int MAX_DEPTH = 32;
  private static final int MAX_STRING_CHARS = 1024 * 1024;
  private static final int MAX_ENTRIES = 50_000;

  private final String baseUrl;
  private final String basicAuthHeader;
  private final Transport transport;

  public SentryChainWindowClient(String baseUrl, String basicAuthHeader, Transport transport) {
    this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
    this.basicAuthHeader = Objects.requireNonNull(basicAuthHeader, "basicAuthHeader");
    this.transport = Objects.requireNonNull(transport, "transport");
  }

  public static SentryChainWindowClient defaults() {
    String env = System.getenv(AUTH_ENV_VAR);
    String auth = env == null || env.isBlank() ? DEFAULT_AUTH_HEADER : env;
    return new SentryChainWindowClient(DEFAULT_BASE_URL, auth, jdkTransport());
  }

  public Snapshot fetch(String network, int minutes) throws IOException {
    Objects.requireNonNull(network, "network");
    int boundedMinutes = Math.max(1, Math.min(360, minutes));
    URI uri =
        URI.create(
            baseUrl
                + "/v1/chain?network="
                + URLEncoder.encode(network, StandardCharsets.UTF_8)
                + "&minutes="
                + boundedMinutes);
    String body = transport.get(uri, Map.of("Authorization", basicAuthHeader));
    try {
      return parse(body);
    } catch (RuntimeException e) {
      throw new IOException("invalid /v1/chain response for network=" + network, e);
    }
  }

  private static Snapshot parse(String body) {
    Object parsed = new Parser(body).parse();
    Map<?, ?> root = requireMap(parsed, "root");
    int settleDepth = Math.toIntExact(requireLong(root, "settle_depth"));
    Object rawBlocks = root.get("blocks");
    if (!(rawBlocks instanceof List<?> blocks)) {
      throw new IllegalArgumentException("expected blocks array");
    }
    List<Block> result = new ArrayList<>(blocks.size());
    for (Object value : blocks) {
      Map<?, ?> block = requireMap(value, "blocks[]");
      result.add(
          new Block(
              requireString(block, "block_hash"),
              requireString(block, "prev_hash"),
              requireStringLong(block, "slot_no"),
              requireStringLong(block, "block_no")));
    }
    return new Snapshot(settleDepth, result);
  }

  private static Map<?, ?> requireMap(Object value, String where) {
    if (!(value instanceof Map<?, ?> map)) {
      throw new IllegalArgumentException("expected object at " + where);
    }
    return map;
  }

  private static String requireString(Map<?, ?> map, String key) {
    Object value = map.get(key);
    if (!(value instanceof String string)) {
      throw new IllegalArgumentException("expected string field " + key);
    }
    return string;
  }

  private static long requireStringLong(Map<?, ?> map, String key) {
    return Long.parseLong(requireString(map, key));
  }

  private static long requireLong(Map<?, ?> map, String key) {
    Object value = map.get(key);
    if (value instanceof Long number) {
      return number;
    }
    if (value instanceof Double number) {
      return number.longValue();
    }
    throw new IllegalArgumentException("expected number field " + key);
  }

  public record Block(String hash, String prevHash, long slot, long blockNo) {
    public Block {
      Objects.requireNonNull(hash, "hash");
      Objects.requireNonNull(prevHash, "prevHash");
    }
  }

  public record Snapshot(int settleDepth, List<Block> blocks) {
    public Snapshot {
      blocks = List.copyOf(blocks);
    }
  }

  @FunctionalInterface
  public interface Transport {
    String get(URI uri, Map<String, String> headers) throws IOException;
  }

  private static Transport jdkTransport() {
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    return (uri, headers) -> {
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET();
      headers.forEach(builder::header);
      HttpResponse<String> response;
      try {
        response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted while fetching " + uri, e);
      }
      if (response.statusCode() != 200) {
        throw new IOException("HTTP " + response.statusCode() + " fetching " + uri);
      }
      return response.body();
    };
  }

  /**
   * Small bounded JSON reader for this external contract; unknown fields are parsed then ignored.
   */
  private static final class Parser {
    private final String input;
    private int index;
    private int entries;

    Parser(String input) {
      if (input == null || input.length() > MAX_BODY_CHARS) {
        throw new IllegalArgumentException("JSON body is null or exceeds limit");
      }
      this.input = input;
    }

    Object parse() {
      Object value = value(0);
      whitespace();
      if (index != input.length()) {
        throw error("trailing content");
      }
      return value;
    }

    private Object value(int depth) {
      if (depth > MAX_DEPTH) {
        throw error("nesting limit exceeded");
      }
      whitespace();
      if (index >= input.length()) {
        throw error("unexpected end");
      }
      return switch (input.charAt(index)) {
        case '{' -> object(depth + 1);
        case '[' -> array(depth + 1);
        case '"' -> string();
        case 't' -> literal("true", Boolean.TRUE);
        case 'f' -> literal("false", Boolean.FALSE);
        case 'n' -> literal("null", null);
        default -> number();
      };
    }

    private Map<String, Object> object(int depth) {
      expect('{');
      LinkedHashMap<String, Object> result = new LinkedHashMap<>();
      whitespace();
      if (take('}')) {
        return result;
      }
      while (true) {
        whitespace();
        String key = string();
        whitespace();
        expect(':');
        result.put(key, value(depth));
        countEntry();
        whitespace();
        if (take('}')) {
          return result;
        }
        expect(',');
      }
    }

    private List<Object> array(int depth) {
      expect('[');
      ArrayList<Object> result = new ArrayList<>();
      whitespace();
      if (take(']')) {
        return result;
      }
      while (true) {
        result.add(value(depth));
        countEntry();
        whitespace();
        if (take(']')) {
          return result;
        }
        expect(',');
      }
    }

    private String string() {
      expect('"');
      StringBuilder result = new StringBuilder();
      while (index < input.length()) {
        char c = input.charAt(index++);
        if (c == '"') {
          return result.toString();
        }
        if (c == '\\') {
          if (index >= input.length()) {
            throw error("truncated escape");
          }
          char escaped = input.charAt(index++);
          switch (escaped) {
            case '"', '\\', '/' -> result.append(escaped);
            case 'b' -> result.append('\b');
            case 'f' -> result.append('\f');
            case 'n' -> result.append('\n');
            case 'r' -> result.append('\r');
            case 't' -> result.append('\t');
            case 'u' -> result.append(unicode());
            default -> throw error("invalid escape");
          }
        } else {
          if (c < 0x20) {
            throw error("control character in string");
          }
          result.append(c);
        }
        if (result.length() > MAX_STRING_CHARS) {
          throw error("string limit exceeded");
        }
      }
      throw error("unterminated string");
    }

    private char unicode() {
      if (index + 4 > input.length()) {
        throw error("truncated unicode escape");
      }
      int code = 0;
      for (int i = 0; i < 4; i++) {
        int digit = Character.digit(input.charAt(index++), 16);
        if (digit < 0) {
          throw error("invalid unicode escape");
        }
        code = code * 16 + digit;
      }
      return (char) code;
    }

    private Object number() {
      int start = index;
      if (take('-') && index >= input.length()) {
        throw error("truncated number");
      }
      digits();
      boolean decimal = false;
      if (take('.')) {
        decimal = true;
        digits();
      }
      if (index < input.length() && (input.charAt(index) == 'e' || input.charAt(index) == 'E')) {
        decimal = true;
        index++;
        if (index < input.length() && (input.charAt(index) == '+' || input.charAt(index) == '-')) {
          index++;
        }
        digits();
      }
      String token = input.substring(start, index);
      try {
        return decimal ? Double.parseDouble(token) : Long.parseLong(token);
      } catch (NumberFormatException e) {
        throw error("invalid number");
      }
    }

    private void digits() {
      int start = index;
      while (index < input.length() && Character.isDigit(input.charAt(index))) {
        index++;
      }
      if (start == index) {
        throw error("expected digit");
      }
    }

    private Object literal(String token, Object value) {
      if (!input.startsWith(token, index)) {
        throw error("invalid literal");
      }
      index += token.length();
      return value;
    }

    private void countEntry() {
      if (++entries > MAX_ENTRIES) {
        throw error("entry limit exceeded");
      }
    }

    private void whitespace() {
      while (index < input.length() && Character.isWhitespace(input.charAt(index))) {
        index++;
      }
    }

    private boolean take(char expected) {
      if (index < input.length() && input.charAt(index) == expected) {
        index++;
        return true;
      }
      return false;
    }

    private void expect(char expected) {
      if (!take(expected)) {
        throw error("expected '" + expected + "'");
      }
    }

    private IllegalArgumentException error(String message) {
      return new IllegalArgumentException(message + " at character " + index);
    }
  }
}
