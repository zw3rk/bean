---
type: Plan
title: "PRD: Evaluate GraalVM Native Image vs HotSpot for 256 MiB Firecracker Java Workloads"
---

# PRD: Evaluate GraalVM Native Image vs HotSpot for 256 MiB Firecracker Java Workloads

**Status:** Draft for engineering review  
**Date:** 2026-07-02  
**Audience:** Runtime/platform engineering, application owners, SRE, security, CI/CD, observability  
**Decision target:** Decide whether to adopt GraalVM Native Image for memory-constrained Java workloads running inside 256 MiB Firecracker microVMs, and define the criteria for drafting a follow-on ADR.

---

## 1. Executive summary

We need to determine whether Java services should run as **GraalVM Native Image executables** instead of **HotSpot JVM processes** when deployed into **256 MiB Firecracker microVMs**.

The core hypothesis is that Native Image will materially reduce process RSS and startup time by ahead-of-time compiling the application into a platform-specific binary and removing much of the runtime JVM/JIT/class-loading overhead. This is especially valuable in 256 MiB microVMs, where the application must share memory with the guest kernel, init/userland, networking, libc, page cache, thread stacks, direct/off-heap memory, and safety headroom.

Native Image is not a free win. It changes how Java applications are built, tested, debugged, observed, and upgraded. The largest drawback is GraalVM's **closed-world assumption**: runtime-reachable code, reflection, JNI, dynamic proxies, resources, serialization, and dynamic class loading must be known or configured at build time. This can break libraries or application patterns that work normally on HotSpot.

The recommended evaluation path is a **hybrid decision**:

1. Treat Native Image as the preferred candidate for small, stateless, dependency-light services, queue consumers, HTTP handlers, and short-lived workers.
2. Keep a tuned HotSpot path for services with runtime plugins, Java agents, heavy reflection, broad dynamic class loading, or long-running CPU-bound workloads where HotSpot JIT throughput is materially better.
3. Use measured RSS, startup, latency, throughput, build cost, compatibility, and observability results to decide service-by-service.

---

## 2. Background

### 2.1 Firecracker memory constraints

Firecracker itself has a low host-side virtual machine manager memory overhead. The Firecracker specification documents VMM thread memory overhead of `<= 5 MiB` for a 1-vCPU microVM with 128 MiB RAM and a Firecracker-tuned guest kernel, with workload/configuration caveats. It also documents fast boot goals from `InstanceStart` to guest `/sbin/init` for minimal images. See [S1].

That host-side overhead does **not** mean Java has nearly all 256 MiB available. Inside the guest, memory is consumed by:

- guest kernel and kernel data structures
- init process and service supervisor
- libc and dynamic linker if dynamically linked
- DNS, TLS, CA certificates, `/tmp`, and runtime files
- network stack buffers
- page cache
- application process RSS
- Java/native heap
- thread stacks
- direct/off-heap buffers
- native libraries
- observability/logging/exporter buffers
- safety headroom for spikes

For a 256 MiB microVM, we should assume an application process peak RSS budget of roughly **160-190 MiB absolute maximum**, with a preferred steady-state target of **40-120 MiB** depending on service complexity. The exact budget must be validated with our actual kernel, rootfs, init, network configuration, and workload.

### 2.2 Why HotSpot is hard in 256 MiB

A tuned HotSpot JVM can run in small memory, but it still pays for JVM runtime structures, class metadata/metaspace, JIT/code cache, thread stacks, direct buffers, GC bookkeeping, and application heap. A normal Java service that is comfortable at 512 MiB or 1 GiB can become fragile at 256 MiB, especially under first-request class loading, TLS handshakes, burst allocations, logging spikes, connection churn, and GC peaks.

The fair baseline is **not** an untuned JVM. The evaluation should compare Native Image against a deliberately small HotSpot configuration using explicit heap, metaspace, code cache, direct-memory, stack, CPU, GC, and dependency settings.

### 2.3 Why GraalVM Native Image is promising

GraalVM Native Image builds a standalone executable from compiled Java code ahead of time. Spring Boot's documentation summarizes the core expected benefit: Native Images generally have a smaller memory footprint and start faster than JVM counterparts. See [S5].

For Firecracker, the potential benefits are:

- Lower process RSS
- Faster cold start
- Less or no JVM warmup
- Smaller runtime image because we do not need to ship a full JRE
- Better fit for short-lived microVMs and snapshot/restore workflows
- Potentially higher host density if process RSS is materially lower

Firecracker snapshots can also complement Native Image. Firecracker snapshot restore maps snapshot memory privately and loads pages on demand, allowing sharing of memory pages and read-only disks between microVMs until copy-on-write occurs. See [S2]. Native Image reduces the amount of state we need to boot and warm; snapshots reduce repeated startup cost.

---

## 3. Problem statement

We need Java applications to run reliably inside **256 MiB Firecracker microVMs** without frequent guest OOMs, excessive cold start, or unacceptable performance loss.

The current open question is whether GraalVM Native Image should become a supported or preferred runtime option instead of HotSpot for this class of workloads.

This PRD defines:

- the evaluation goals
- success metrics
- experiment matrix
- implementation requirements
- risk areas
- rollout gates
- data needed to support a final ADR

---

## 4. Goals

### 4.1 Product/runtime goals

- Run eligible Java services inside 256 MiB Firecracker microVMs with meaningful headroom.
- Reduce peak and steady-state RSS relative to tuned HotSpot.
- Reduce cold-start time for microVM-per-request, microVM-per-job, or burst-scaling patterns.
- Preserve functional correctness and production operability.
- Establish a repeatable evaluation harness that service teams can run before adopting Native Image.
- Produce enough evidence to make a formal ADR decision.

### 4.2 Engineering goals

- Create a reproducible Native Image build path for candidate services.
- Create a tuned HotSpot baseline for fair comparison.
- Measure memory with RSS/PSS/HWM, not heap alone.
- Test representative cold, warm, steady-state, burst, error, and connection-churn workloads.
- Identify incompatible dependencies and required reachability metadata.
- Define observability, debugging, and rollback patterns for native executables.

### 4.3 Business/platform goals

- Increase microVM density per host where Java workload density is currently memory-bound.
- Reduce cold-start latency for Java workloads.
- Preserve the ability to ship Java-based features without moving teams off Java.
- Avoid runtime-specific one-off hacks that cannot be standardized across services.

---

## 5. Non-goals

- Rewriting Java services in another language.
- Replacing Firecracker.
- Solving all 256 MiB memory issues through JVM or Native Image flags alone.
- Forcing every Java service to Native Image.
- Replacing all observability tooling before proving runtime viability.
- Optimizing every Linux kernel/rootfs setting in this PRD; rootfs/kernel tuning is adjacent work.
- Declaring Native Image universally faster than HotSpot. Startup and RSS are the primary focus; peak throughput must be benchmarked.

---

## 6. Key assumptions

These assumptions must be confirmed during evaluation:

| Area | Working assumption | Validation required |
|---|---|---|
| MicroVM size | 256 MiB RAM, usually 1 vCPU | Confirm actual production Firecracker config |
| Runtime model | One main application process per microVM | Confirm sidecars/agents are not required inside guest |
| Candidate services | Stateless or mostly stateless Java services are first candidates | Inventory service dependency and runtime behavior |
| Memory budget | App process should target <120 MiB steady RSS and <160-180 MiB peak RSS | Measure in actual guest image under workload |
| Native heap | Start with `-Xmx64m` and `-Xmx96m` Native Image runs | Validate per service |
| GC | Native Image Serial GC first; test G1 only for latency-sensitive workloads if memory allows | Benchmark pauses, throughput, RSS |
| Build environment | Native builds happen in CI/build workers, not inside 256 MiB microVMs | Size CI/build runners appropriately |
| Rollback | HotSpot artifact remains available until native path is proven | Confirm deployment supports per-service runtime selection |

---

## 7. Candidate workload classification

Use this classification to prioritize evaluation.

| Tier | Workload type | Native Image fit | Notes |
|---|---|---:|---|
| A | Small stateless HTTP handler, webhook, queue consumer, function-style worker | Excellent | Best initial pilots |
| B | Quarkus/Micronaut-style service with JSON, HTTP, metrics, DB client | Strong | Usually designed for build-time optimization |
| C | Spring Boot REST service without heavy JPA/Kafka/agent usage | Moderate to strong | Requires Spring AOT/native test coverage |
| D | Spring Boot + JPA/Hibernate + Kafka + tracing + multiple clients | Moderate | Possible, but likely needs dependency work and tighter memory validation |
| E | Plugin platform, dynamic class loading, scripting, runtime-loaded JARs, Java agents | Poor | Likely keep on HotSpot unless refactored |
| F | Long-running CPU-heavy service | Depends | Benchmark against tuned HotSpot; JIT may win throughput |
| G | Data-heavy/caching/in-memory-index service | Depends | Native Image does not remove real live-data requirements |

---

## 8. Expected impact hypothesis

This section contains planning estimates, not acceptance criteria. Final values must come from our measurements.

| App shape | Tuned HotSpot RSS hypothesis | Native Image RSS hypothesis | Expected savings |
|---|---:|---:|---:|
| Tiny HTTP worker/function | 80-140 MiB | 25-60 MiB | 40-90 MiB |
| Quarkus/Micronaut-style service | 120-220 MiB | 40-100 MiB | 70-140 MiB |
| Spring Boot REST service | 180-300+ MiB | 80-160 MiB | 80-180 MiB |
| Heavy JPA/Kafka/Netty/cache app | 250+ MiB | 120-220 MiB | Helpful but still tight |
| Data-heavy app | Mostly live-data-bound | Mostly live-data-bound | Smaller benefit |

Planning assumption: Native Image should save roughly **50-150 MiB RSS per eligible service** compared with typical JVM deployment, and potentially **1.5x-3x** compared with a carefully tuned HotSpot baseline. Some apps will do better; data-heavy or dynamic apps may do worse.

Evidence from public framework benchmarks should be treated as directional only. For example, Quarkus has published native RSS examples around ~33-36 MiB for a simple app with `-Xmx64m`, and its runtime performance material emphasizes RSS as the relevant measurement rather than Java heap alone. See [S9] and [S10]. Our services, rootfs, workload, TLS, clients, and observability setup will differ.

---

## 9. Memory budget model for 256 MiB microVMs

Initial budget to validate:

```text
Total microVM memory:                          256 MiB

Guest kernel + init + libc + network + misc:   25-45 MiB
Page cache / filesystem / runtime overhead:     5-20 MiB
Safety headroom for spikes:                    20-35 MiB

Preferred app process steady RSS:              40-120 MiB
Maximum app process peak RSS:                 160-180 MiB
Absolute guest high-water danger zone:        220-240 MiB
```

This model should be adjusted after measuring the actual production-like guest image. The main acceptance criterion is not just process RSS; it is **no guest OOM and sufficient headroom under representative peak load**.

Native Image memory still needs explicit tuning. GraalVM documents that with Native Image Serial GC, the default maximum Java heap can be 80% of physical memory if no maximum heap is specified. GraalVM also notes that maximum heap is not a cap on total memory because thread stacks, internal data structures, and some compiled/runtime data live outside the Java heap. See [S4]. Therefore every native evaluation must run with explicit heap limits.

Recommended first native heap test points:

```bash
./app -Xmx64m
./app -Xmx96m
./app -Xmx128m   # only if the service needs it and RSS headroom remains safe
```

Recommended build-time defaults, if we want the binary to carry safe defaults:

```bash
native-image \
  --gc=serial \
  -R:MinHeapSize=16m \
  -R:MaxHeapSize=64m \
  -R:MaxNewSize=16m \
  -H:+ReportExceptionStackTraces \
  --no-fallback \
  -o app \
  -jar app.jar
```

For latency-sensitive services, evaluate G1 only after the Serial GC baseline is known. GraalVM documents Serial GC as the default and optimized for low footprint/small heaps, while G1 is designed to improve latency/throughput and uses more memory in GraalVM's memory guide examples. See [S4].

---

## 10. Technical approach

### 10.1 Build both runtime artifacts

Each pilot service should produce two artifacts from the same source revision:

1. **HotSpot artifact**
   - JAR or custom JRE image.
   - Tuned JVM flags.
   - Optional `jlink` runtime image and CDS/AppCDS if currently supported by our build.

2. **Native Image artifact**
   - Platform-specific Linux binary.
   - Explicit heap defaults or documented runtime `-Xmx`.
   - Framework-native build configuration, such as Spring AOT, Quarkus native, Micronaut native, or direct `native-image`.
   - Reachability metadata checked into source where needed.

### 10.2 HotSpot baseline configuration

The HotSpot comparison must be intentionally small. Starting point:

```bash
JAVA_TOOL_OPTIONS="
  -XX:+UseSerialGC
  -Xms16m
  -Xmx96m
  -XX:MaxMetaspaceSize=64m
  -XX:ReservedCodeCacheSize=24m
  -XX:MaxDirectMemorySize=16m
  -Xss512k
  -XX:ActiveProcessorCount=1
  -XX:MaxHeapFreeRatio=10
  -XX:MinHeapFreeRatio=5
  -XX:-ShrinkHeapInSteps
  -XX:+ExitOnOutOfMemoryError
"

exec /app/jre/bin/java $JAVA_TOOL_OPTIONS -jar /app/app.jar
```

Additional HotSpot test points:

```text
-Xmx64m
-Xmx96m
-Xmx128m
```

Optional if using a JDK that supports it and testing proves compatibility:

```bash
-XX:+UseCompactObjectHeaders
```

### 10.3 Native Image build patterns

#### Generic Java service

```bash
native-image \
  --gc=serial \
  -R:MinHeapSize=16m \
  -R:MaxHeapSize=64m \
  -R:MaxNewSize=16m \
  -H:+ReportExceptionStackTraces \
  --no-fallback \
  -o app \
  -jar app.jar
```

#### Spring Boot service

Use Spring Boot's native-image/AOT support. Spring documents both Maven and Gradle paths and notes that Spring AOT generates assets such as reflection, resource, serialization, proxy, and JNI hint files. See [S5].

Maven example:

```bash
./mvnw -Pnative native:compile
./mvnw -PnativeTest test
```

Gradle example:

```bash
./gradlew nativeCompile
./gradlew nativeTest
```

#### Quarkus service

```bash
./mvnw package -Dnative
```

Evaluate Mandrel vs Oracle GraalVM distribution separately based on support, licensing, and compatibility requirements.

### 10.4 Rootfs/runtime packaging

Native executables do not eliminate all runtime filesystem requirements. The Firecracker rootfs must still include exactly what the service needs:

- executable binary
- dynamic libraries if dynamically or mostly-statically linked
- CA certificates
- DNS resolver configuration
- timezone data if required
- `/tmp` or configured temp directory
- non-root user/group files if the process runs as non-root
- logging target
- healthcheck endpoint or supervisor integration
- config/secrets injection mechanism

Static vs dynamic linking decision:

| Option | Pros | Cons |
|---|---|---|
| Dynamic glibc | Simple, compatible with common Linux rootfs | Needs libc and dynamic loader in guest |
| Mostly static | Smaller runtime dependency surface | Still needs libc if glibc-linked |
| Fully static musl | Minimal rootfs potential | More compatibility testing; native libs may complicate |

### 10.5 Firecracker snapshot compatibility

Snapshotting is optional but should be evaluated after baseline native results.

Pattern:

```text
base microVM:
  boot kernel/rootfs
  start runtime/app
  optionally warm core routes/classes/connections
  snapshot

clone microVM:
  restore snapshot
  reinitialize uniqueness-sensitive state
  handle workload
  terminate/recycle
```

Snapshot risks:

- duplicated random seeds
- duplicated request IDs or host IDs
- stale tokens/secrets
- stale sockets/connections
- copied monotonic assumptions
- app state reused across tenants/jobs

Firecracker snapshot files are trusted by Firecracker and must be protected by the platform. The Firecracker snapshot documentation notes that snapshots include guest memory and emulated hardware state, and that snapshot files require secure management. See [S2].

---

## 11. Experiment matrix

### 11.1 Runtime variants

| Variant | Purpose | Required? |
|---|---|---:|
| HotSpot untuned/current | Current-state comparison only | Yes, if available |
| HotSpot tuned, `-Xmx64m` | Low-memory baseline | Yes |
| HotSpot tuned, `-Xmx96m` | Likely fair baseline | Yes |
| HotSpot tuned, `-Xmx128m` | Upper-bound HotSpot feasibility | Yes |
| Native Image Serial GC, `-Xmx64m` | Primary native target | Yes |
| Native Image Serial GC, `-Xmx96m` | Primary native target | Yes |
| Native Image Serial GC, `-Xmx128m` | Only if needed | Conditional |
| Native Image G1 | Latency comparison if Serial pauses are too high | Conditional |
| Native Image + Firecracker snapshot | Startup/density optimization | Conditional after basic viability |

### 11.2 Workload scenarios

| Scenario | Purpose | Minimum run |
|---|---|---:|
| Idle after startup | Baseline RSS and startup behavior | 5 min |
| First request | Class/init/resource path validation | N requests |
| Warm steady load | Normal operating memory and latency | 30-60 min |
| Burst load | Allocation and direct-buffer spikes | 10-20 min |
| Connection churn | TLS/socket/client buffer behavior | 10-20 min |
| Large payload | Request/response buffer pressure | 10-20 min |
| Error path | Stack traces/logging/exception buffers | 5-10 min |
| Downstream timeout/retry | Queue/client/backoff behavior | 10-20 min |
| Long soak | Leak or slow RSS growth detection | 6-24 hr for finalists |

### 11.3 Metrics

Collect at minimum:

| Category | Metrics |
|---|---|
| Memory | process RSS, process PSS if available, VmHWM, `/proc/$PID/smaps_rollup`, guest `MemAvailable`, guest OOM events |
| Startup | process start to health-ready, first successful request, Firecracker boot/restore time if applicable |
| Performance | throughput, p50/p95/p99 latency, error rate, timeout rate |
| CPU | guest CPU, host CPU, steal/wait if visible, GC CPU where available |
| GC/runtime | GC pauses/logs, heap used/committed, native/off-heap estimates |
| Build | native build duration, build peak RSS, artifact size, CI worker size |
| Operability | logs emitted, metrics exported, tracing coverage, crash/stacktrace usefulness |
| Security | SBOM, vulnerability scan, secrets-in-binary check, static initializer review |

Memory must be measured as RSS/PSS/HWM, not heap alone. Quarkus's performance measurement guide explicitly calls out RSS as the relevant footprint measurement because JVM memory includes more than heap. See [S10].

---

## 12. Measurement commands

### 12.1 Inside the guest

```bash
PID="$(pidof app || pidof java)"

cat /proc/meminfo
cat /proc/$PID/status | egrep 'VmRSS|VmHWM|VmSize|Threads'
cat /proc/$PID/smaps_rollup
free -m
dmesg | grep -i -E 'oom|killed process' || true
```

### 12.2 HotSpot-specific diagnostics

Enable NMT only in test/canary because it has overhead:

```bash
JAVA_TOOL_OPTIONS="$JAVA_TOOL_OPTIONS -XX:NativeMemoryTracking=summary"
```

Then:

```bash
jcmd $PID VM.native_memory summary scale=MB
jcmd $PID GC.heap_info
jcmd $PID VM.flags
```

### 12.3 Native Image diagnostics

Basic:

```bash
/usr/bin/time -v ./app -Xmx64m
./app -XX:+PrintGC -Xmx64m
```

JFR, if needed, must be included at native-image build time. GraalVM documents `--enable-monitoring=jfr` for building native executables with JFR support, and runtime options such as `-XX:StartFlightRecording`. Native Image JFR support is not identical to HotSpot and has documented limitations. See [S8].

Example:

```bash
native-image --enable-monitoring=jfr -o app -jar app.jar
./app -XX:StartFlightRecording="filename=recording.jfr,dumponexit=true,duration=60s"
```

---

## 13. Acceptance criteria

A service is considered **Native Image viable for 256 MiB Firecracker** only if it satisfies all hard gates and an acceptable number of soft gates.

### 13.1 Hard gates

| Gate | Requirement |
|---|---|
| Functional correctness | Native artifact passes unit, integration, and representative end-to-end tests |
| Build reproducibility | Native binary builds from CI with pinned toolchain and repeatable configuration |
| Memory | No guest OOM under representative workload; peak guest memory remains below platform-defined danger zone |
| Process RSS | Native peak RSS is below service-specific budget, initially target <160 MiB peak and <120 MiB steady |
| Headroom | At least 10-20% guest memory remains available under normal peak workload |
| Startup | Native cold start is materially better than HotSpot or meets product target |
| Performance | p95/p99 latency and throughput meet service SLOs |
| Observability | Required logs, metrics, traces, healthchecks, and crash diagnostics work in native mode |
| Security | No secrets embedded in the binary; SBOM/scanning path exists; runtime initialization reviewed |
| Rollback | HotSpot artifact or previous deployment path remains available until production confidence is established |

### 13.2 Soft gates

| Gate | Target |
|---|---|
| RSS improvement | At least 50 MiB RSS saved vs tuned HotSpot, or at least 30% reduction |
| Startup improvement | At least 2x faster health-ready time vs tuned HotSpot |
| Artifact size | Smaller deployable runtime image than HotSpot+jre baseline |
| Build time | Native build time acceptable for CI workflow or isolated to release pipeline |
| Dependency health | No large custom reachability metadata set that is fragile or hard to maintain |
| Ops parity | Incident response/debugging runbook exists for native mode |

---

## 14. Major risks and mitigations

| Risk | Why it matters | Mitigation |
|---|---|---|
| Closed-world compilation breaks dynamic behavior | Runtime-reachable code must be known at build time; reflection, JNI, proxies, resources, serialization, and dynamic loading may need metadata | Inventory dynamic features; use framework AOT support; add native integration tests; use tracing agent only as helper, not substitute for tests |
| Runtime class loading not supported normally | Native Image cannot load arbitrary new bytecode at runtime in the same way HotSpot can | Exclude plugin/dynamic-JAR services or refactor plugins into build-time modules |
| Build time and build memory increase | Native Image build process can use significant CPU/RAM in CI | Dedicated build runners; set build resource limits; cache dependencies; separate native builds from fast PR loops |
| Platform-specific binaries | Need separate builds per OS/arch/libc target | Pin target matrix; build in production-like container; test on same rootfs family |
| Lower peak throughput | HotSpot JIT can outperform AOT for long-running CPU-heavy services | Benchmark; use PGO where justified; keep HotSpot for CPU-heavy services if needed |
| Observability gaps | Java agents, JMX/JFR/jcmd assumptions may not apply directly | Prefer SDK/starter instrumentation; build JFR support when needed; define native crash/diagnostic runbook |
| Hidden off-heap memory | Direct buffers, native libraries, thread stacks still consume RSS | Cap direct buffers; reduce threads; measure smaps; test TLS/connection churn |
| Build-time initialization freezes state | Static initializers executed at build time can persist state or secrets into image heap | Build in clean environment; review static initialization; use `--initialize-at-run-time` for sensitive classes |
| Harder debugging | Native crashes and AOT behavior can be harder to diagnose than JVM exceptions | Build debug symbols for non-prod; keep source maps/build reports; preserve HotSpot repro path |
| Security patch workflow changes | Runtime and libraries are compiled into the binary | Rebuild/redeploy on JDK/library CVEs; generate SBOM; scan binary/container/rootfs |

GraalVM's Native Image docs describe the closed-world assumption and metadata requirements for reflection, proxies, JNI, resources, and dynamic features. See [S3]. GraalVM's security guide also warns that build-time static initialization can persist state into the image heap, including sensitive information or random seeds. See [S7].

---

## 15. Dependency compatibility checklist

For every candidate service, complete this checklist before deeper benchmarking.

### 15.1 Application/framework

- [ ] Framework: Spring Boot / Quarkus / Micronaut / plain Java / other
- [ ] Framework native-image support available
- [ ] AOT plugin configured
- [ ] Native tests configured
- [ ] Runtime profiles/config behavior reviewed
- [ ] No runtime bean/plugin changes required after build

### 15.2 Dynamic Java features

- [ ] Reflection usage inventoried
- [ ] Serialization usage inventoried
- [ ] Dynamic proxies inventoried
- [ ] CGLIB/ByteBuddy/runtime bytecode generation reviewed
- [ ] `ServiceLoader` usage reviewed
- [ ] Classpath resource loading reviewed
- [ ] Runtime-loaded JARs/plugins absent or explicitly excluded from Native Image adoption

### 15.3 Libraries

- [ ] JSON library native support verified
- [ ] HTTP server/client native support verified
- [ ] JDBC driver native support verified
- [ ] ORM/JPA native support verified, if used
- [ ] Kafka or queue clients native support verified, if used
- [ ] TLS/crypto provider behavior verified
- [ ] Compression libraries verified
- [ ] JNI/JNA/native libraries verified
- [ ] Netty/direct-buffer configuration reviewed
- [ ] Observability libraries native-compatible

### 15.4 Operations

- [ ] Logs work without Java agent
- [ ] Metrics work without Java agent
- [ ] Tracing works without Java agent or has an alternative
- [ ] Health checks work
- [ ] Crash stack traces are useful
- [ ] Config/secrets injection works
- [ ] DNS/TLS/CA certs available in rootfs
- [ ] Rootfs contains all dynamic libraries required by binary

---

## 16. CI/CD requirements

### 16.1 Build requirements

- Pin GraalVM distribution and version.
- Pin target architecture and libc strategy.
- Build inside a production-like Linux builder image.
- Generate native build reports where practical.
- Capture build duration, build peak RSS, and artifact size.
- Fail builds if native tests fail.
- Generate SBOM for the native binary/container/rootfs.
- Publish HotSpot and Native artifacts separately until ADR decision is finalized.

GraalVM documents that the Native Image build process uses substantial resources in containers/CI by default: dedicated mode uses 85% of system memory, capped at 30 GiB, and actual RSS may be higher than the builder's Java heap limit. It also uses all available processors up to 32 threads unless configured. See [S6].

### 16.2 Suggested CI stages

```text
compile-jvm
unit-test-jvm
integration-test-jvm
build-hotspot-runtime
build-native-image
native-unit-or-native-test
package-firecracker-rootfs-hotspot
package-firecracker-rootfs-native
run-firecracker-smoke-test
run-memory-benchmark
publish-artifacts
```

### 16.3 PR workflow recommendation

Native builds are slower than normal JVM builds. Recommended workflow:

- Every PR: JVM unit/integration tests, AOT checks where cheap.
- Main branch: native compile + native smoke tests.
- Release candidate: full native benchmark matrix in Firecracker.
- Production promotion: service-specific memory/performance report attached.

---

## 17. Observability requirements

Native Image must not be adopted unless operational visibility is sufficient.

Required:

- structured logs
- health endpoint or process supervisor signal
- request/error metrics
- memory metrics from guest/process
- latency histograms
- trace propagation where required
- startup timing
- crash reason and stack trace
- build metadata/version endpoint

Preferred:

- optional JFR-enabled diagnostic build
- native debug-symbol build for non-prod
- memory profile/runbook
- startup profile/runbook
- service-specific dashboard comparing HotSpot vs Native

Java agents that rely on runtime bytecode instrumentation should be treated as suspect until proven compatible. Prefer explicit SDK/starter instrumentation for native services.

---

## 18. Security requirements

Security review must cover both the binary and the build process.

Required:

- Build native image in a clean, dedicated environment without production secrets.
- Review build-time initialization of classes that touch randomness, credentials, environment variables, files, network, host identity, or time.
- Use runtime initialization for sensitive classes where needed.
- Generate and store SBOM.
- Scan application dependencies, native binary/container, and rootfs.
- Rebuild native binary for JDK/GraalVM/library CVEs.
- Ensure Firecracker snapshot files are protected if snapshots are used.
- Ensure uniqueness-sensitive state is reinitialized after snapshot restore.

GraalVM's security guide warns that static initializers executed at build time can persist computed or obtained state into the native executable's image heap, including sensitive data or random seeds. See [S7].

---

## 19. Rollout plan

### Phase 0: Inventory and candidate selection

Output:

- List of candidate Java services.
- Classification by workload tier.
- Dependency compatibility checklist per service.
- Initial memory profile from current HotSpot deployment.
- Chosen pilot service.

Recommended first pilot:

- Stateless or mostly stateless.
- HTTP or queue worker.
- No Java agent dependency.
- Minimal dynamic class loading.
- Representative enough to stress platform constraints.

### Phase 1: Build feasibility

Output:

- Native binary builds reproducibly.
- Native tests pass.
- Reachability metadata is checked in and reviewed.
- Artifact can run locally and inside the target guest rootfs.
- Build time/resource data captured.

### Phase 2: Firecracker smoke test

Output:

- Native rootfs boots.
- App reaches healthy state.
- Basic request succeeds.
- DNS/TLS/config/secrets/logging work.
- Memory data collected at idle and first request.

### Phase 3: Benchmark matrix

Output:

- HotSpot tuned vs Native Image memory comparison.
- Startup comparison.
- Steady/burst/error/connection-churn workload results.
- p50/p95/p99 latency and throughput.
- Guest OOM/headroom results.
- Decision recommendation for pilot.

### Phase 4: Canary or shadow deployment

Output:

- Native artifact runs with real traffic pattern or mirrored load.
- SLOs met.
- Observability verified by SRE.
- Rollback tested.
- Security checklist completed.

### Phase 5: ADR decision

Output:

- ADR drafted from this PRD and measurement results.
- Runtime support policy documented.
- Service eligibility matrix finalized.
- Build/deployment templates published.

---

## 20. Decision framework

Score each candidate from 1-5.

| Criterion | Weight | Score | Notes |
|---|---:|---:|---|
| RSS reduction | 5 | TBD | Must be measured in Firecracker |
| Startup reduction | 4 | TBD | Include first request and health-ready |
| Functional compatibility | 5 | TBD | Native tests and workload coverage |
| Dependency compatibility | 4 | TBD | Reflection/proxy/native library risk |
| Runtime performance | 4 | TBD | Throughput and p95/p99 latency |
| Build complexity | 3 | TBD | Build time, CI cost, metadata maintenance |
| Observability | 5 | TBD | Logs/metrics/traces/debuggability |
| Security/update posture | 5 | TBD | SBOM, CVE rebuild, build-time init |
| Rollback ease | 4 | TBD | HotSpot fallback path |
| Team maintainability | 4 | TBD | Developer workflow and on-call readiness |

Suggested decision thresholds:

```text
Adopt Native Image for service:
  - all hard gates pass
  - weighted score >= 4.0/5
  - RSS improvement is material
  - on-call/SRE accepts observability and rollback posture

Keep HotSpot for service:
  - dynamic behavior makes native brittle
  - memory savings are not material
  - p99/throughput regression is unacceptable
  - observability/security posture is insufficient

Refactor then retry:
  - dependency or reflection issues are fixable
  - memory savings would likely unlock 256 MiB deployment
  - service team accepts refactor cost
```

---

## 21. Open questions

- Which service is the first pilot?
- What exact Firecracker kernel/rootfs/init/network stack should be the reference environment?
- What architecture targets are required: `linux/amd64`, `linux/arm64`, or both?
- Which GraalVM distribution is approved: Oracle GraalVM, GraalVM Community, Mandrel, or vendor-supported build?
- Are we standardizing on Spring Boot AOT, Quarkus, Micronaut, or supporting all?
- Which observability path replaces Java-agent-based instrumentation?
- What memory headroom threshold should SRE require for production?
- Do we need Firecracker snapshot/restore in v1, or only after native viability?
- Do any services require runtime-loaded plugins or user-supplied code?
- What is the CVE rebuild SLA for native binaries?
- How will we ensure no secrets are embedded in binaries or snapshot files?

---

## 22. Deliverables

| Deliverable | Owner | Status |
|---|---|---|
| Candidate service inventory | TBD | Not started |
| Native Image build template | Platform/runtime | Not started |
| Tuned HotSpot baseline template | Platform/runtime | Not started |
| Firecracker benchmark harness | Platform/SRE | Not started |
| Memory dashboard/report template | SRE | Not started |
| Dependency compatibility checklist | Runtime/app teams | Drafted in this PRD |
| Security checklist | Security/runtime | Drafted in this PRD |
| Pilot service report | Pilot app owner | Not started |
| ADR | Architecture/runtime | Pending measurement results |

---

## 23. Draft ADR seed

# ADR: Use GraalVM Native Image for eligible Java workloads in 256 MiB Firecracker microVMs

**Status:** Proposed  
**Date:** TBD  
**Authors:** TBD  
**Supersedes:** None  
**Related PRD:** `graalvm-prd.md`

## Context

We run Java workloads in Firecracker microVMs with a target memory size of 256 MiB. HotSpot JVM deployments can be difficult to fit reliably within this memory budget due to JVM runtime overhead, class metadata, code cache/JIT, direct buffers, thread stacks, application heap, guest OS memory, and workload spikes.

GraalVM Native Image ahead-of-time compiles Java applications into platform-specific native executables. Native Image generally offers smaller memory footprint and faster startup than JVM deployments, but introduces constraints around closed-world compilation, dynamic Java features, build complexity, platform-specific binaries, observability, debugging, and security/update workflows.

## Decision drivers

- Fit within 256 MiB Firecracker microVMs with headroom
- Reduce process RSS and cold-start latency
- Preserve Java developer productivity
- Preserve production observability and supportability
- Avoid brittle runtime behavior caused by missing reachability metadata
- Support secure rebuild and CVE response
- Keep rollout reversible

## Considered options

### Option A: Continue HotSpot only

Pros:

- Best compatibility with existing Java ecosystem
- Mature debugging/observability tooling
- Java agents and dynamic class loading work normally
- Faster developer build/test loop

Cons:

- May not fit 256 MiB reliably
- Higher startup time and warmup
- Lower microVM density if memory-bound

### Option B: Adopt GraalVM Native Image for all Java services

Pros:

- Maximum standardization around low-memory native artifacts
- Best startup/RSS posture where compatible
- Smaller runtime images

Cons:

- High compatibility risk for dynamic or legacy services
- Increased build complexity
- Potential throughput regressions
- Observability and debugging changes
- Risk of forcing poor-fit services into Native Image

### Option C: Hybrid policy by service eligibility

Pros:

- Native Image used where it creates measurable value
- HotSpot retained for dynamic, agent-heavy, or CPU-heavy services
- Lower migration risk
- Allows service-by-service data-driven adoption

Cons:

- Two runtime paths to support
- Requires eligibility rules and ongoing governance
- CI/CD templates must support both artifacts

## Proposed decision

Adopt **Option C: Hybrid policy by service eligibility**.

Native Image becomes the preferred runtime for Java services that meet all hard gates in the PRD, especially small stateless services, queue consumers, HTTP handlers, and short-lived workers. HotSpot remains supported for services where Native Image is incompatible, does not save meaningful memory, regresses performance beyond SLO tolerance, or lacks sufficient observability.

## Consequences

Positive:

- Better chance of fitting Java services into 256 MiB Firecracker VMs
- Faster cold starts for eligible services
- Potentially higher host density
- Clear eligibility and measurement process

Negative:

- More complex build matrix
- Native-specific debugging and metadata maintenance
- Service teams need native tests and compatibility checks
- Security patching requires rebuilding native binaries

## Acceptance criteria for final ADR approval

- At least one representative pilot service passes Native Image hard gates.
- Native Image saves material RSS compared with tuned HotSpot.
- Pilot runs under 256 MiB Firecracker with required headroom.
- SLOs are met under representative load.
- Observability and rollback are accepted by SRE.
- Security review accepts build-time initialization, SBOM, scanning, and rebuild workflow.
- CI/CD supports repeatable native builds.

## Follow-up actions

- Publish Native Image build template.
- Publish tuned HotSpot baseline template.
- Publish Firecracker memory benchmark harness.
- Document service eligibility policy.
- Add native build/test jobs for candidate services.
- Define CVE rebuild policy for native artifacts.
- Define snapshot/restore safety rules if snapshots are used.

---

## 24. References

[S1] Firecracker Specification, overhead and boot-time targets.  
https://github.com/firecracker-microvm/firecracker/blob/main/SPECIFICATION.md

[S2] Firecracker Snapshot Support, guest memory/state snapshots, MAP_PRIVATE mapping, page sharing, and snapshot file security considerations.  
https://github.com/firecracker-microvm/firecracker/blob/main/docs/snapshotting/snapshot-support.md

[S3] GraalVM Native Image documentation, closed-world assumption and reachability metadata.  
https://www.graalvm.org/jdk25/reference-manual/native-image/  
https://www.graalvm.org/jdk24/reference-manual/native-image/metadata/

[S4] GraalVM Native Image memory management and footprint optimization, Serial GC, heap defaults, `-Xmx`, and non-heap memory notes.  
https://www.graalvm.org/latest/reference-manual/native-image/optimizations-and-performance/MemoryManagement/  
https://www.graalvm.org/latest/reference-manual/native-image/guides/optimize-memory-footprint/

[S5] Spring Boot Native Image documentation, AOT processing, key differences from JVM deployments, and native test guidance.  
https://docs.spring.io/spring-boot/reference/packaging/native-image/index.html  
https://docs.spring.io/spring-boot/docs/3.2.3/reference/html/native-image.html

[S6] GraalVM Native Image build output documentation, build resource usage in CI/containers.  
https://www.graalvm.org/latest/reference-manual/native-image/overview/BuildOutput/

[S7] GraalVM Native Image security considerations, build-time static initialization and image heap state.  
https://www.graalvm.org/latest/security-guide/native-image/

[S8] GraalVM Native Image JFR documentation.  
https://www.graalvm.org/jdk21/reference-manual/native-image/debugging-and-diagnostics/JFR/

[S9] Quarkus native startup RSS troubleshooting example.  
https://quarkus.io/blog/native-startup-rss-troubleshooting/

[S10] Quarkus performance measurement guide, RSS vs heap.  
https://quarkus.io/guides/performance-measure
