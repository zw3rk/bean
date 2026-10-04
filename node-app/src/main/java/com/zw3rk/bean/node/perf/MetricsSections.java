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
package com.zw3rk.bean.node.perf;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Extra Prometheus text appended to {@code /metrics}, registered late and removed on close (plan
 * section 10 item 3). The Mithril signer starts after the metrics server, so it cannot be handed to
 * the server's constructor; it registers a section here instead. With nothing registered the
 * exposition is unchanged. A section that throws is skipped, never failing the scrape.
 *
 * <p>One process-wide instance ({@link #shared()}), like {@code TxIngestActivity.shared()}; tests
 * register and close their own sections.
 */
public final class MetricsSections {

  private static final System.Logger LOG = System.getLogger(MetricsSections.class.getName());
  private static final MetricsSections SHARED = new MetricsSections();

  /** A registered section; closing it removes the section. */
  public interface Registration extends AutoCloseable {
    @Override
    void close();
  }

  private record Section(String name, Supplier<String> text) {}

  private final List<Section> sections = new CopyOnWriteArrayList<>();

  /** The process-wide registry the node's {@code /metrics} handler renders. */
  public static MetricsSections shared() {
    return SHARED;
  }

  /** Add a section; {@code text} must return complete Prometheus lines and be cheap and safe. */
  public Registration register(String name, Supplier<String> text) {
    Section s = new Section(name, text);
    sections.add(s);
    return () -> sections.remove(s);
  }

  /** All registered sections, in registration order; empty when none is registered. */
  public String render() {
    StringBuilder out = new StringBuilder();
    for (Section s : sections) {
      try {
        String t = s.text().get();
        if (t != null) {
          out.append(t);
        }
      } catch (RuntimeException failed) {
        LOG.log(
            System.Logger.Level.WARNING, "[metrics] section " + s.name() + " failed: " + failed);
      }
    }
    return out.toString();
  }
}
