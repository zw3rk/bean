---
type: Research
title: "Box A sentry-ingest: Cloudflare Tunnel vs bearer-gated (decision)"
date: 2026-07-04
---

# Ingest endpoint security: Tunnel or bearer-gated open?

## Question

Box A's sentry event-ingest endpoint (`intel.kalxas.com` → caddy → loopback `:8666`) is dialed by the fly.io
sentry fleet from **non-Cloudflare IPs**, so unlike the `/clickhouse` read path — it cannot be firewalled to
Cloudflare ranges without routing ingest **through** Cloudflare (a Cloudflare Tunnel or a thin ingest Worker).

**Should we route ingest via Cloudflare for CF-lockdown + WAF, or keep it open-but-bearer-gated as today?**

---

## Current state (option A: bearer-gated, open)

**Existing controls:**
- Bearer token (shared secret, `SENTRY_COLLECTOR_TOKEN`)
- `IngestServer.java:69–76` refuses to **start** unauthenticated on a non-loopback bind (code-enforced)
- Durable local spool (`/srv/sentry/ingest/events.cbor.log`, `events.jsonl`) — an outage grows the spool, **zero data loss**
- No WAF, no CF rate-limiting (burden on Box A + caller to behave)

**Endpoint placement:**
- Dialed by 50–200 fly sentries (non-CF IPs) over plain N2N
- Hetzner Box A public IP (`intel.kalxas.com` A record) is reachable directly

---

## Option B: Cloudflare Tunnel / ingest Worker

**Mechanism:** route ingest through CF before reaching Box A:
1. **Cloudflare Tunnel** — a long-lived outbound connection from Box A to CF, then CF proxies ingest traffic back to the origin.
2. **Thin ingest Worker** — CF Worker accepts `/v1/ingest/batch`, validates the bearer token, then forwards to Box A origin (or stores in R2/Durable Objects).

**Advantages:**
- Origin lockdown: firewall `:8666` to the Tunnel (CF→origin only) or Worker (CF Worker IP only).
- WAF rules, rate-limiting, and analytics at the CF edge.
- Hides the Hetzner IP from public DNS.
- Aligns with the general "perimeter behind Cloudflare" strategy (A4, A1).

**Disadvantages:**
- **Adds a hop to the crown-jewel event path** — ingest latency increases (CF round-trip + any Worker compute).
- **New failure mode:** CF Tunnel down = ingest broken for all fly sentries; Worker cold-start / overload = ingest fails. Today's spool + bearer buys graceful degradation.
- **Bearer token still needed** — the Worker must validate it server-side, so the token doesn't move to Cloudflare KV (else a KV compromise leaks it). Worker forwards to the origin.
- **Tunnel complexity** — adds a new operational surface (Tunnel health, metrics, tunnel authentication).
- **Limited WAF value** — the ingest is bearer-gated, so WAF rules are redundant with auth (not a *client* surface like `/clickhouse` or the observatory).

---

## Analysis

The ingest endpoint is **not** a public, client-facing surface like the `/clickhouse` read path or the observatory.
It is **infrastructure-to-infrastructure** (fly sentries → Box A): callers are known (our fleet), authenticated
(bearer token), and should already exhibit good behaviour (batching, rate-discipline). The durable spool
absorbs transient collector outages with **zero data loss** — which Cloudflare can never guarantee.

**If an ingest call is expensive or abusive, the attack surface is at the *source*:**
- Fly sentiment misconfiguration (e.g., a sentry dumps unbatched events) → fix the sentry, not the ingest.
- Bearer token leaked → rotate the token (I3: split, rotate).
- Hetzner IP hammered → that's a network issue, not an ingest auth problem.

By contrast, a Tunnel failure cascades: CF Tunnel down → ingest down → all fly sentries lose the collector
→ spools grow indefinitely (on *every* sentry, concurrently) → capacity risk. The bearer + spool today
isolates the failure to Box A (spool grows locally; sentries keep spooling; ingest recovers and drains).

**WAF, rate-limiting, and caching belong on client-facing public routes** (`/clickhouse`, Box B APIs,
`/v1/stream`, etc.), where they meaningfully raise the blast radius. The ingest is an **authenticated
internal endpoint** — bearer token + code-enforced loopback refusal are sufficient.

---

## Recommendation

**DEFER the Tunnel.** Keep the bearer-gated, open status quo.

The existing controls are strong and the failure modes of a Tunnel are worse than the (negligible) risk
of ingest endpoint abuse.

### Conditions to flip (revisit if any occur)

1. **Actual abuse of the ingest endpoint** — e.g., a bearer token leaked, a sentry flooded it with invalid
   traffic, or the Hetzner IP was listed as abusive. Then: add CF Tunnel + rate-limiting.

2. **Volume or latency requirements demand it** — e.g., fly sentries see unacceptable ingest latency and
   the critical path analysis shows a Tunnel would help (unlikely; ingest is async/batched).

3. **Broader infrastructure decision** — if the org later decides *all* Box A endpoints must be CF-proxied
   for regulatory/compliance reasons. Then: revisit the cost/complexity trade-off as a package.

4. **Durable spool failure** — if the spool mechanism (disk I/O, rotation, retention) proves fragile, then
   a Tunnel's "immediate rejection on auth failure" (no spool) becomes less attractive. But this is a
   spool robustness issue, not an ingest issue.

### Concrete next steps

- A5 (this task) closes with "no implementation" — the decision is recorded so it isn't lost.
- Monitor ingest endpoint health (latency, error rate, spool depth) — if abuse appears, open a follow-up.
- Continue the perimeter hardening (A1, A4, B1, B2, B3) on the *actual* public/client surfaces.

---

## References

- [bean-sentry-infrastructure.md](../../plan/bean-sentry-infrastructure.md) §2 (ingest service).
- [bean-sentry-central-deploy.md](../../runbooks/bean-sentry-central-deploy.md) §0 (decisions & architecture).
- [kalxas-infra-hardening-blueprint.md](../../plan/kalxas-infra-hardening-blueprint.md) § Workstream A (perimeter lockdown, task A5).
