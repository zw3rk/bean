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
package com.zw3rk.bean.testkit.ledgerrules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolution of the {@code $ref} / {@code $override} indirection of the ledger-rules fixtures
 * (schema {@code RefOrOverride}): {@code {"$ref": "common/<dir>/<name>.json", "$override": {...}}}
 * names a shared document relative to the fixture data root and shallow-merges the override over it
 * (a top-level key of the override replaces the key of the document; there is no deep merge).
 *
 * <p>The {@code common/} prefix of a reference is the documentation's name for the data root: the
 * pinned checkout stores {@code common/era-history/x.json} at {@code <root>/era-history/x.json}. A
 * reference may not leave the root ({@code ..}, absolute paths, symlinks out of it), may not name a
 * scenario file, and the referenced document may not itself contain a {@code $ref}.
 */
public final class Refs {

  /** A resolved document and where it came from. */
  public record Resolved(Map<String, Object> doc, String ref, Set<String> overriddenKeys) {
    public Resolved {
      doc = Collections.unmodifiableMap(doc);
      overriddenKeys = Collections.unmodifiableSet(overriddenKeys);
    }
  }

  private static final String PREFIX = "common/";

  private Refs() {}

  /**
   * Resolve {@code node}, the value of the fixture field {@code field}: an inline object passes
   * through unchanged; a {@code $ref} object is loaded from {@code root} and overridden.
   *
   * @param id the fixture id, for error messages
   */
  public static Resolved resolve(String id, String field, Object node, Path root) {
    return resolve(id, field, node, List.of(root));
  }

  /**
   * Resolve {@code node} against {@code roots} in order: the first root holding the referenced
   * document wins. Every root gets the same confinement checks (no escape, no scenario files).
   *
   * @param id the fixture id, for error messages
   */
  @SuppressWarnings("unchecked")
  public static Resolved resolve(String id, String field, Object node, List<Path> roots) {
    if (!(node instanceof Map<?, ?> m)) {
      throw new FixtureFormatException(id, field + ": expected an object, got " + describe(node));
    }
    Map<String, Object> obj = (Map<String, Object>) m;
    if (!obj.containsKey("$ref")) {
      if (obj.containsKey("$override")) {
        throw new FixtureFormatException(id, field + ": $override without $ref");
      }
      return new Resolved(obj, null, Set.of());
    }
    for (String k : obj.keySet()) {
      if (!k.equals("$ref") && !k.equals("$override")) {
        throw new FixtureFormatException(id, field + ": unexpected key '" + k + "' beside $ref");
      }
    }
    if (!(obj.get("$ref") instanceof String ref)) {
      throw new FixtureFormatException(id, field + ".$ref: expected a string");
    }
    Map<String, Object> override = Map.of();
    if (obj.containsKey("$override")) {
      if (!(obj.get("$override") instanceof Map<?, ?> o)) {
        throw new FixtureFormatException(id, field + ".$override: expected an object");
      }
      override = (Map<String, Object>) o;
    }
    Map<String, Object> base = load(id, field, ref, roots);
    Map<String, Object> merged = new LinkedHashMap<>(base);
    merged.putAll(override);
    return new Resolved(merged, ref, new LinkedHashSet<>(override.keySet()));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> load(String id, String field, String ref, List<Path> roots) {
    if (!ref.startsWith(PREFIX) || ref.length() == PREFIX.length()) {
      throw new FixtureFormatException(id, field + ".$ref: must start with " + PREFIX + ": " + ref);
    }
    String rest = ref.substring(PREFIX.length());
    if (rest.startsWith("/") || rest.contains("..") || rest.contains("\\") || rest.contains("\0")) {
      throw new FixtureFormatException(id, field + ".$ref: path escapes the data root: " + ref);
    }
    if (rest.startsWith("scenarios/") || !rest.endsWith(".json")) {
      throw new FixtureFormatException(id, field + ".$ref: not a shared document: " + ref);
    }
    if (roots.isEmpty()) {
      throw new FixtureFormatException(id, field + ".$ref " + ref + ": no data root to resolve from");
    }
    FixtureFormatException missing = null;
    for (Path root : roots) {
      Path file = root.resolve(rest).normalize();
      try {
        Path real = file.toRealPath();
        if (!real.startsWith(root.toRealPath())) {
          throw new FixtureFormatException(
              id, field + ".$ref: resolves outside the data root: " + ref);
        }
        Object doc = Json.parse(Files.readString(real, StandardCharsets.UTF_8));
        if (!(doc instanceof Map<?, ?> m)) {
          throw new FixtureFormatException(
              id, field + ".$ref " + ref + ": document is not an object");
        }
        if (m.containsKey("$ref")) {
          throw new FixtureFormatException(id, field + ".$ref " + ref + ": nested $ref");
        }
        return (Map<String, Object>) m;
      } catch (IOException e) {
        if (missing == null) {
          missing = new FixtureFormatException(id, field + ".$ref " + ref + ": cannot read " + file, e);
        }
      } catch (IllegalArgumentException e) {
        throw new FixtureFormatException(id, field + ".$ref " + ref + ": " + e.getMessage(), e);
      }
    }
    throw missing;
  }

  private static String describe(Object o) {
    return o == null ? "null" : o.getClass().getSimpleName();
  }
}
