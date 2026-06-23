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

import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.networknt.schema.resource.InputStreamSource;
import com.networknt.schema.resource.SchemaLoader;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Test-only oracle: validates bean's Ogmios JSON-RPC <em>response</em> strings against the vendored
 * <b>ogmios.dev v7.0</b> JSON schema (`bean-index/src/test/resources/ogmios/v7.0/`, pinned — see
 * PROVENANCE.md). A response for method <i>M</i> is validated against {@code
 * ogmios.json#/properties/<M>Response} (the full {@code {jsonrpc,method,result|error,id}}
 * envelope), with the {@code cardano.json} ledger-type {@code $ref}s resolved off the classpath.
 *
 * <p>This is the conformance gate of {@code lode/plan/ogmios-conformance.md}: each remediation task
 * turns one {@link #assertConforms} (or {@link #validate}) from red to green.
 */
final class OgmiosSchema {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Resolve `ogmios.json` / `cardano.json` (by filename suffix) to the vendored test resources. */
  private static final SchemaLoader LOADER =
      iri -> {
        String name = iri.toString();
        final String resource;
        if (name.endsWith("cardano.json")) {
          resource = "/ogmios/v7.0/cardano.json";
        } else if (name.endsWith("ogmios.json")) {
          resource = "/ogmios/v7.0/ogmios.json";
        } else {
          return null; // not ours — let other loaders try
        }
        return (InputStreamSource) () -> new ByteArrayInputStream(loadPatched(resource));
      };

  /**
   * Load a vendored schema resource and apply documented patches for genuine upstream-schema bugs —
   * cases where the published Ogmios schema rejects shapes real Ogmios actually emits. The on-disk
   * files stay verbatim (see PROVENANCE.md); patches are applied only to the in-memory validator.
   */
  private static byte[] loadPatched(String resource) {
    try (var in = OgmiosSchema.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new FileNotFoundException("missing vendored schema: " + resource);
      }
      JsonNode root = MAPPER.readTree(in);
      if (resource.endsWith("cardano.json")) {
        // Upstream bug: `Value.propertyNames` forces EVERY key to match ^[0-9a-f]{56}$ (a policy
        // id),
        // yet the same object `require`s "ada" — which can never match, so a real `{ada,…}` Value
        // is
        // unvalidatable. Widen the key pattern to also permit "ada" (no policy id equals "ada").
        JsonNode pn = root.path("definitions").path("Value").path("propertyNames");
        if (pn instanceof ObjectNode o) {
          o.put("pattern", "^([0-9a-f]{56}|ada)$");
        }
      }
      return MAPPER.writeValueAsBytes(root);
    } catch (IOException e) {
      throw new UncheckedIOException("loading schema " + resource, e);
    }
  }

  private static final JsonSchemaFactory FACTORY =
      JsonSchemaFactory.getInstance(
          SpecVersion.VersionFlag.V7, b -> b.schemaLoaders(l -> l.add(LOADER)));

  private OgmiosSchema() {}

  /** The schema validation messages for {@code response} against {@code <responseName>}. */
  static Set<ValidationMessage> validate(String responseName, String response) {
    // Absolute (classpath-schemed) base so the schema's relative `$id: "ogmios.json"` and its
    // `cardano.json#/...` refs resolve to absolute IRIs the LOADER serves off the test classpath.
    JsonSchema schema =
        FACTORY.getSchema(
            SchemaLocation.of("classpath:ogmios/v7.0/ogmios.json#/properties/" + responseName));
    final JsonNode node;
    try {
      node = MAPPER.readTree(response);
    } catch (Exception e) {
      throw new IllegalArgumentException("bean response is not valid JSON: " + response, e);
    }
    return schema.validate(node);
  }

  /** Assert {@code response} conforms to the Ogmios {@code <responseName>} schema. */
  static void assertConforms(String responseName, String response) {
    Set<ValidationMessage> errors = validate(responseName, response);
    if (!errors.isEmpty()) {
      fail(
          responseName
              + " is NOT Ogmios-v7.0-conformant:\n  "
              + errors.stream()
                  .map(ValidationMessage::getMessage)
                  .collect(Collectors.joining("\n  "))
              + "\n  response was: "
              + response);
    }
  }

  /**
   * Assert {@code json} conforms to a {@code cardano.json#/definitions/<definition>} ledger type
   * (e.g. {@code Block}) — used to validate a rendered object directly, not wrapped in a JSON-RPC
   * response envelope.
   */
  static void assertConformsType(String definition, String json) {
    JsonSchema schema =
        FACTORY.getSchema(
            SchemaLocation.of("classpath:ogmios/v7.0/cardano.json#/definitions/" + definition));
    final JsonNode node;
    try {
      node = MAPPER.readTree(json);
    } catch (Exception e) {
      throw new IllegalArgumentException("not valid JSON: " + json, e);
    }
    Set<ValidationMessage> errors = schema.validate(node);
    if (!errors.isEmpty()) {
      fail(
          "cardano.json/"
              + definition
              + " is NOT conformant:\n  "
              + errors.stream()
                  .map(ValidationMessage::getMessage)
                  .collect(Collectors.joining("\n  "))
              + "\n  json was: "
              + json);
    }
  }
}
