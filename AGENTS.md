# AGENTS.md — vertx-s3-client

## Scope and non-goals (owner decision, 2026-11-20; applies to every remaining step)
**Goal:** a simple, clean, lean, efficient Vert.x S3 client for basic bucket and object operations,
plus a presigner. **Not** a clone of the AWS SDK.

**In scope:**
- Buckets: create, head, delete, list (ListBuckets, without pagination).
- Objects: `putObject` (Buffer); `getObject` (Buffer, size-capped, small objects only);
  `getObjectStream`; `headObject`; `deleteObject`.
- CopyObject in a single request (owner decision, 2026-12-04, reversing its drop of
  2026-11-21): within a bucket and between buckets of the same account and region, objects up
  to 5 GiB, no UploadPartCopy; in `1.0.0-RC.2`. See "Release sequence after 1.0.0-RC.1"
  in [`docs/REVAMP_PLAN.md`](docs/REVAMP_PLAN.md).
- Range metadata on object reads (owner decision, 2026-12-04): a range on every read path where
  it makes sense, and the response's status, `Content-Range` and `Accept-Ranges` before the
  body; in `1.0.0-RC.3`.
- `S3ClientException.isRequestSent()` (owner decision, 2026-12-04): tells a failure where nothing
  was sent from one whose outcome is unknown; in `1.0.0-RC.3`.
- `putObject` from a stream or file. Multipart is used internally, only when required, through
  the same operations as the public multipart API below.
- Multipart uploads of large files uploaded directly by browser and mobile clients (owner
  decision, 2026-11-22): `createMultipartUpload`, `completeMultipartUpload`,
  `abortMultipartUpload`, `listParts`, `listMultipartUploads`, and
  `S3Presigner.presignUploadPart`. Files of hundreds of MB to GB need resumable, parallel part
  uploads, which a single presigned PUT can't provide (S3 also caps a single PUT at 5 GiB).
  `listMultipartUploads` lets a cleanup job find uploads that were created but never recorded,
  without depending on lifecycle-rule support, which varies between S3-compatible servers.
- ListObjectsV2.
- `S3Presigner`: GET and PUT. Optional `S3PresignPutOptions` (signed `Content-Type`,
  `Content-MD5`, `Content-Length`) and `S3PresignGetOptions` (`Content-Type`,
  `Content-Disposition`, `Cache-Control` response overrides) (owner decision D5, 2026-11-22; the
  signed `Content-Length`, also on parts, owner decision D6, 2026-11-23). Deferred, non-breaking
  to add in 1.x: `x-amz-checksum-*`, `If-None-Match`, signed user metadata,
  `Cache-Control`/`Content-Disposition` on PUT, GET `Content-Encoding`/`Content-Language`/`Expires`
  overrides, presigned DELETE/HEAD.
- Dropped for 1.0 (owner decision, 2026-11-21): DeleteObjects. It can be added in 1.x without
  breaking anything, if the owner asks. CopyObject, dropped the same day, returns in
  `1.0.0-RC.2` (owner decision, 2026-12-04).
- Deferred to `1.1.0` (owner decision, 2026-12-04): conditional reads (`If-Match`,
  `If-None-Match`, `If-Modified-Since`, `If-Unmodified-Since`, `If-Range`).

**Non-goals** (never add unless the owner explicitly asks): a public server-side `uploadPart`,
ACLs, bucket policies, lifecycle, versioning, tagging, SSE/encryption options, object lock,
presigned POST, ListBuckets pagination, per-operation timeout settings, a retry framework.

**Rules:**
- Prefer fewer options with good defaults over configurability.
- Every new public method or option must justify itself against this scope. If in doubt, ask the
  owner first.
- Heavy testing is fine; a large public API is not.

## Core principles (owner decision, 2026-12-04; R1 made precise, owner decision, 2026-12-05)
Every change is checked against these. A violation is a bug, however old, fixed at its root cause.
- **R1. Every future completes:** on success, failure, timeout, `close()`, undeploy of the owning
  verticle, `Vertx.close()`, cancel and connection loss; never left pending, never completed
  twice. Every wait the library itself starts is bounded by the library; waits on the network are
  bounded by the connection idle timeout, which the docs require in production; any exception is
  a recorded known issue.
- **R2. Every failure tells the truth:** not stored, stored or unknown, never confused;
  distinguishable without parsing a message; the docs say how to resolve unknown. Today only an
  `S3ClientException`'s message tells "nothing was sent" from "unknown":
  `S3ClientException.isRequestSent()` closes that remaining gap in `1.0.0-RC.3`.
- **R3. Every message follows its delivery guarantee:** not applicable (the library delivers no
  messages).
- **R4. Every resource is released:** connections, streams, file handles, buffers, timers and
  server-side state (multipart uploads), on success, every failure path, cancel, `close()`,
  undeploy and `Vertx.close()`.
- **No workarounds** (owner decision, 2026-12-04): fix the library's own causes. A change that only
  avoids a dependency's bug is not made; the bug becomes a known issue instead, with a reproducer
  kept outside the repository, its upstream status, the mitigation the docs recommend and the
  condition for removing it (see the known issues under "S3 conventions" and in the plan). Never
  ask users to compensate for a library flaw (e.g. by calling `close()` in `stop()`); until the
  root fix lands, the docs promise nothing untrue.

## Purpose
Asynchronous, idiomatic Vert.x 5 client for Amazon S3 and S3-compatible storage
(e.g. DigitalOcean Spaces; MinIO-compatible servers for local dev and tests).

**Renamed:** formerly `object-storage-client` (`io.github.emadalblueshi.objectstorage.client`);
the repository is `vertx-s3-client` since `1.0.0-RC.1`. The old API was replaced, not migrated:
backward compatibility with it is NOT a goal.

**Roadmap:** [`docs/REVAMP_PLAN.md`](docs/REVAMP_PLAN.md) is the source of truth for the
revamp roadmap, phases and recorded decisions. Follow it; when it and this file disagree, ask.

**Releases:** a version is published only once it passes the gates in the "1.0.0 release gates"
section of [`docs/REVAMP_PLAN.md`](docs/REVAMP_PLAN.md). Release candidates are versioned
`1.0.0-RC.N` and tagged `v1.0.0-RC.N` (owner decision, 2026-12-02): `1.0.0-RC.1` (Vert.x 5.2.3)
was released on 2026-12-03. `1.0.0-RC.2` adds CopyObject on Vert.x 5.2.3, `1.0.0-RC.3` follows
with the Vert.x 5.2.4 bump, the range metadata and `S3ClientException.isRequestSent()`, then
`1.0.0` (owner decisions, 2026-12-04).
Only the owner relaxes or drops a gate. After `1.0.0-RC.1`, any public API change means a new RC.

## Tech stack
- Maven, single module.
- **Java:** main and test code both compile with `--release 11` (the Vert.x 5 baseline;
  `maven.compiler.release` 11, no `testRelease`). The full suite runs on JDK 21.
- **Vert.x 5.2.x, pinned to an exact version** in the pom (currently 5.2.3). Transport is
  `io.vertx.core.http.HttpClient`. No WebClient.
- **`vertx-core` is the only runtime dependency.** XML uses JDK StAX (`java.xml`); no Jackson
  XML, no other libraries. Its own logging module, `vertx-core-logging`, comes with it: the module
  reads `io.vertx.core.logging` for the one warning the client logs (see "Security").
- `vertx-codegen` (provided scope): `@DataObject` + generated JSON converters for options classes,
  and `@VertxGen` on every API interface, so the processor rejects codegen-illegal signatures at
  compile time (no `Instant`, `Duration`, `URI`, `Clock` or own functional interfaces in method
  signatures). Use codegen's `@Nullable`, `@Fluent` and `@CacheReturn` as Vert.x's own clients do.
  A Java-only convenience overload with such a type is allowed only next to a codegen-legal
  method that does the same, annotated `@GenIgnore(GenIgnore.PERMITTED_TYPE)` as in Vert.x core
  (e.g. the presigner's `Duration` overloads).
- `vertx-docgen` (provided scope): generates the Asciidoc manual from `src/main/asciidoc/*.adoc`
  and the `examples` package. Both processors run via `annotationProcessorPaths`. The manual's
  `${maven.groupId}`, `${maven.artifactId}` and `${maven.version}` are filled in by docgen from
  `-Amaven.*` processor options in the pom, as in the official Vert.x manuals. Docgen reads these
  options without declaring them, so javac's "The following options were not recognized by any
  processor" warning is expected (owner decision, 2026-11-21); don't remove the options to silence it.
- Docgen starts a snippet at its method's first statement, so a comment on the first line of an
  `examples.Examples` method is silently dropped from the manual. Never start a snippet with a
  comment: put it after the first statement, or in the manual's prose. `ExamplesInManualTest`
  checks that every comment in `Examples.java` reaches the generated manual.
- Tests: JUnit Jupiter **5.14.4** (`junit-bom` imported BEFORE `vertx-dependencies`; don't
  take the JUnit 6 that the Vert.x BOM manages, because it needs Java 17), `vertx-junit5`,
  Testcontainers **2.0.5** (works with Docker 29).
- Test backend: **Silo** (`docker.io/pgsty/silo`), a maintained MinIO fork with the same S3 API,
  `MINIO_*` env vars and `/minio/health` routes. Upstream MinIO community edition no longer
  publishes images.
- Opt-in second test backend: **Ceph RGW** (`quay.io/ceph/ceph`, pinned to `v20.2.5`), the S3
  gateway DigitalOcean Spaces is built on. The test-only bootstrap
  `src/test/resources/ceph/rados-rgw.sh` starts a single-node RADOS cluster (memstore) and one
  radosgw serving HTTP and HTTPS (owner decision, 2026-11-22).

## Coordinates & layout
- Maven: `io.github.emadalblueshi:vertx-s3-client`
- Module: `io.github.emadalblueshi.vertx.s3`
- `examples` — docgen snippets referenced from `src/main/asciidoc`. Compiled, but excluded
  from the jar, sources and javadoc.

## Package layout (idiomatic Vert.x; enforced by `PackagePolicyTest`)
- `io.github.emadalblueshi.vertx.s3` — **public API only**: interfaces, `@DataObject`
  options/models, the `S3Exception` hierarchy, and factories (e.g. `S3Client.create`, which
  delegates to impl).
- `io.github.emadalblueshi.vertx.s3.impl` — **all implementation**: client impl, signer,
  transport, XML, context helper. Sub-packages under `impl` only if clearly needed.
- `module-info` exports only the API package (unqualified, nothing opened). `impl` is never exported.
- Impl is hidden on the class path too: every impl class that can be package-private is. No
  public API signature (return, parameter, throws, supertype, type bound, generics) mentions an
  impl type. Impl classes that must be public go on the explicit allowlist in
  `PackagePolicyTest`, each with a reason. Currently there are two: `impl.S3ClientImpl` and
  `impl.S3PresignerImpl`, which `S3Client.create` and `S3Presigner.create` instantiate.
- Public type names are `S3`-prefixed and must not clash with JDK, Vert.x or common library
  names. No generic names like `Credentials`, `Options` or `Bucket`. Deliberate exception:
  `S3Client`, `S3Presigner` and `S3Exception` keep the same names as AWS SDK v2 types (owner
  decision). The user docs tell code importing both libraries to use fully qualified names.
- Generated JSON converters are the one exception in the API package. Vert.x codegen generates
  an `XConverter` next to each data object `X`: a public class with only package-private
  methods, even with `publicConverter = false`, as in Vert.x core. `PackagePolicyTest` allows
  exactly that shape.
- Options classes compose Vert.x options, never extend them. `S3ClientOptions` holds
  `HttpClientOptions` and `PoolOptions` (transport only); the endpoint URI is the single source of
  scheme, host and port. The presigner reuses `S3ClientOptions` (owner decision D1, 2026-11-21):
  its one presigner-only field is the optional `publicEndpoint` (where presigned URLs point;
  defaults to `endpoint`, validated like it). Don't add a separate presigner options type.

## Build tooling policy
- The revamp is about the API. Change build tooling **only where a recorded decision requires
  it**: removing web-client and Jackson, the Testcontainers/JUnit versions, `--release 11`, the
  processor wiring for codegen and docgen, the filtered `src/main/resources-filtered`
  directory that supplies the `User-Agent` version, the test-only module reads below (owner
  decision, 2026-12-02), and the clean-up after `1.0.0-RC.1` (owner decision, 2026-12-03):
  `central-publishing-maven-plugin` 0.12.0, and in CI `actions/checkout@v7` and
  `actions/setup-java@v6`, releases from `v*` tags only, checked against the pom's version, job
  names without "OSSRH", and the "Release dry run" workflow (see "CI").
- Tests read a thread's allocated bytes through `com.sun.management`, and the module reads
  neither management module: the test compile adds `--add-modules jdk.management` and
  `--add-reads io.github.emadalblueshi.vertx.s3=java.management,jdk.management`, and surefire's
  `argLine` adds the same reads after `${argLine}` (the `argLine` property, empty unless given
  with `-DargLine`). Surefire's `@{argLine}` would read the pom's empty property and drop the
  `-DargLine` flags.
- Leave the rest of the existing build, site and doc setup as it is: docgen, the asciidoctor
  site, javadoc, the source and test jars, Central publishing and the gpg profile.

## Commands
- Compile: `mvn -q -DskipTests compile`
- Full suite (JDK 21, needs Docker): `mvn verify`
- JDK 11 check: `mvn verify` on JDK 11. The `java11` profile auto-activates and only excludes
  the `virtual-threads` tag; it changes nothing else.
- Single test: `mvn test -Dtest=ClassName#method`
- External backend profile (opt-in, run locally by the owner; no CI job): set `S3_ENDPOINT`,
  `S3_REGION`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, then
  `mvn test -Dtest='S3Client*ExternalTest' -Dsurefire.failIfNoSpecifiedTests=false`. Without all
  four, the external tests are reported as skipped. Optional, test-only `S3_PATH_STYLE=false` runs
  them with virtual-hosted-style addressing (default: path-style).
- Ceph RGW backend (opt-in; also a weekly CI job, see "CI"): `S3_TEST_CEPH=true mvn test -Dtest='S3Client*CephTest,S3Client*CephTlsTest'
  -Dsurefire.failIfNoSpecifiedTests=false`. Without the variable, the Ceph tests are reported as
  skipped. One container (about 150 MiB, ready in about 15 s once the image is present) serves
  both the HTTP and the HTTPS suites.
- Soak (release gate 5; on demand only, never in CI): `S3_SOAK_DURATION=8h mvn test
  -Dtest=S3ClientSoakTest -Dsurefire.failIfNoSpecifiedTests=false
  -DargLine="-Xmx512m -XX:SoftRefLRUPolicyMSPerMB=0"`, with any duration such as `8h`, `15m` (the
  short validation run) or `1h30m`. `-XX:SoftRefLRUPolicyMSPerMB=0` is required (the soak fails at
  once without it): the test JVM must clear soft references at every GC, or the JDK's softly
  referenced TLS session cache counts as live heap (see "Testing rules"). `-Xmx512m` caps the heap,
  and by default direct memory, as a container would, so the soak also runs under realistic memory
  pressure (owner decision, 2026-11-26). Without `S3_SOAK_DURATION`, or with `CI=true`, the soak is
  reported as skipped. Linux only (it reads `/proc`). Its own Silo container takes about 5 minutes
  to start. The report goes to `target/soak` (`report.md`, `checkpoints.csv`, `samples.csv`): copy
  it before `mvn clean`.
- Soak with a Java Flight Recording, so a failed run can be diagnosed without running it again
  blind: use `-DargLine="-Xmx512m -XX:SoftRefLRUPolicyMSPerMB=0 -XX:StartFlightRecording=filename=target/soak.jfr,settings=default,memory-leaks=gc-roots,jdk.GCPhaseParallel#enabled=false,maxage=10h,maxsize=2g,dumponexit=true -Xlog:jfr+startup=off -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=target"`
  (JDK 17+). `-DargLine` reaches the forked test JVM, followed by the module reads the pom adds
  (see "Build tooling policy"); `MAVEN_OPTS` only reaches Maven's own JVM, not the tests.
  `-Xlog:jfr+startup=off` keeps the JVM's start-up message for the recording off the test JVM's
  standard output, which surefire reads its events from: without it, surefire warns "Corrupted
  channel by directly writing to native stream" and writes a `.dumpstream` file (harmless).
  `memory-leaks=gc-roots` records stack traces and paths to GC roots for sampled objects still
  alive at exit; `jdk.GCPhaseParallel` is off because it alone would fill most of the recording.
  With the 512 MiB heap the recording still grows about 3 MB per minute of load (mostly GC
  events), so `maxage=10h` and `maxsize=2g` keep about the last 10 hours: `1.0.0-RC.1`'s 8-hour
  run recorded 1.5 GiB and kept all of it. The recording is written when the test JVM exits;
  `jcmd <pid> JFR.dump name=1 filename=target/soak-now.jfr` copies it while the soak runs. Read it
  with JDK Mission Control, or `jfr summary target/soak.jfr` and
  `jfr print --events jdk.OldObjectSample target/soak.jfr`. A slow leak of small objects under this
  much allocation is rarely sampled: compare two `jcmd <pid> GC.class_histogram` snapshots taken
  some minutes apart instead (the test JVM is the `java @…/surefireargs…` process).
- Site/docs: `mvn -DskipTests package site` (docgen output: `target/asciidoc/java`)

## Java 11 rules (`src/main` and `src/test`)
- No records, sealed types, switch expressions, text blocks, or pattern matching for `instanceof`.
- No post-11 JDK APIs (`HexFormat`, `Stream.toList()`, `String.formatted`, `Thread.ofVirtual`, …).
  `--release 11` enforces the API part.
- Virtual-thread support comes only through Vert.x (`ThreadingModel.VIRTUAL_THREAD` on the
  caller's side). The library never references virtual-thread JDK APIs.

## Vert.x rules (NON-NEGOTIABLE)
1. **Future-only public API** (Vert.x 5 style). No callback overloads, no
   `CompletableFuture`, no blocking methods in the public API. The only exception is
   presigning: it is pure computation with no I/O, so it is synchronous and returns the URL
   as a `String` directly (see "Presigned URLs").
2. **Context capture:** every public async method captures the caller's context at call
   time and completes its Future ON THAT CONTEXT, whether the caller is an event loop, a
   worker, or a virtual-thread verticle. Never use an unbound `Promise.promise()` for a
   result that crosses an async boundary.
3. **Context-bound Futures only:** every Future returned by the public API comes from a
   promise bound to the caller's context, captured at call time: `ContextInternal.promise()`
   on the captured context, or a composition (`compose`/`map`/`transform`/`eventually`/
   `recover`) of a Future that is itself bound to that context. Immediate results and
   validation failures use the captured context's `succeededFuture(...)`/`failedFuture(...)`.
   Never return a Future built on a context-less `Promise.promise()`, `Future.succeededFuture`
   or `Future.failedFuture`. Combinators `Future.all`/`any`/`join` are context-less too
   (verified in 5.2.3): complete a captured-context promise from them instead. That way,
   which context a listener runs on never depends on response timing, i.e. on whether the
   Future completed before or after the caller attached its listener.
4. **Streams:** `ReadStream`/`WriteStream` handlers (`handler`, `endHandler`,
   `exceptionHandler`, `drainHandler`) run on the owning context, with real backpressure
   (`pause`/`resume`/`fetch`, `pipeTo`). Pause any user-supplied stream BEFORE the first
   async step. Never emit while paused.
5. **Never block the event loop:** no blocking file I/O (use `FileSystem`/`AsyncFile`),
   no `*Blocking` calls, no heavy inline CPU (see the payload-signing policy).
6. **No own threads, executors, or static `Vertx`.** The client is bound to the `Vertx`
   passed in. `close()` returns `Future<Void>`. A client created inside a verticle is
   closed when that context closes (a registered resource, as for Vert.x's own clients).
7. **Prefer Vert.x primitives:** `HttpClient`, `Buffer`, `Future` composition
   (`compose`, `transform`, `eventually`, `recover`), Vert.x timers when timing is needed,
   JsonObject-backed `@DataObject` options classes with a copy constructor plus `toJson`/`fromJson`.
8. Public async methods never throw; validation failures return a failed Future.

## Vert.x internal API policy
- `io.vertx.core.internal` (`ContextInternal`, `PromiseInternal`, `VertxInternal`,
  `CloseableResource`, `Closeable`, `CloseFuture`, `ContextBuilder`, and `logging.LoggerFactory`) is
  allowed **only inside `impl` packages**, never in the public API's signatures.
- Use it for context-bound promises (`ContextInternal.promise()`), resource registration
  (`VertxInternal.registerResource`, exactly as Vert.x's own `HttpClient` registers itself), the
  `HttpClient`'s own scope (a context built by `VertxInternal.contextBuilder()` with its own
  `CloseFuture`, current through `ContextInternal.dispatch` while the `HttpClient` is created; owner
  decision, 2026-12-04, see "Closing the client" under "S3 conventions") and the one warning the
  library logs (`LoggerFactory`, owner decision 2026-11-25; see "Security"), **only inside
  `impl.ContextSupport`**, the single class that may import `io.vertx.core.internal`.
  The rule-3 guard lists every internal type it uses (`PackagePolicyTest.ALLOWED_INTERNAL_TYPES`):
  another one fails the guard, and a listed type that is no longer used must be removed.
  Everything else goes through `ContextSupport.Caller` (`bind`, `succeeded`, `failed`,
  `executeBlocking`, `promise`, `onContext`, `runOnContext`), `ContextSupport.Registration`,
  `ContextSupport.createOwned` (with `ContextSupport.Owned`) and `ContextSupport.warn`. An
  explicit `close()` goes through the registration, which unregisters, so a closed client isn't
  referenced by its context until undeploy. Any other internal API needs explicit approval.
- **On every Vert.x version bump, re-verify every internal API usage** before merging: compile,
  then run the context test suite on all three threading models, `ContextSupportTest`, and the
  five undeploy and `Vertx.close()` tests in `StreamingUploadStubTest`, which fail if the
  `HttpClient` no longer lands in its own scope: `undeployAbortsTheUploadInProgressOnAnEventLoop`,
  `undeployAbortsTheUploadInProgressOnAWorker`, `undeployAbortsTheUploadInProgressOnAVirtualThread`,
  `closingVertxAbortsTheUploadOfAClientCreatedInAVerticle` and
  `closingVertxAbortsTheUploadOfAClientCreatedOutsideAVerticle`.

## No deprecated APIs
- No deprecated Vert.x or JDK APIs in `src/main` (including `forRemoval` ones). When an API is
  deprecated, move to its documented replacement in a small, separate commit.
- Enforced mechanically by `NoDeprecatedApiTest`: it compiles `src/main` (plus the generated
  converters) again with the JDK's `javac`, in a child process, with `-Xlint:deprecation` and
  `-proc:none`, and fails on every `[deprecation]` or `[removal]` warning. Other warnings aren't
  its concern, and tests aren't checked. No build configuration is involved.
- Why not `-Werror` on the build's own compile: it always fails on the third-party docgen
  processor's own warning ("Supported source version 'RELEASE_8' … less than -source '11'"),
  which no lint switch silences. A second `maven-compiler-plugin` execution works, but the
  `compile` goal always re-points the project artifact at its own output directory (a Maven
  warning on every build). The check runs `javac` as a child process because the tests run inside
  the library's module, which doesn't read `java.compiler`.

## Payload-signing policy
- **Not configurable**: there is no public setting. The endpoint scheme decides
  (`impl.PayloadMode`, decision 4 revised as Option A):
  - HTTPS: `UNSIGNED-PAYLOAD` for every request, buffered or streamed. Nothing is hashed.
  - Plain HTTP: payloads are always signed with SHA-256. Buffers above a fixed internal
    threshold (256 KiB) are hashed via `executeBlocking`, never inline on the event loop.
    Upload parts are hashed incrementally as their chunks arrive.
- Don't reintroduce a payload-signing option unless the owner asks (e.g. for a backend that
  demands signed payloads over HTTPS, or a TLS-terminating proxy).
- Never send AWS-only trailing checksums (`aws-chunked`, `x-amz-checksum-*` trailers) by
  default.

## S3 conventions
- Path-style and virtual-hosted-style are both supported. The endpoint is a URI, the region is required
  (no magic defaults). A separate public endpoint is allowed for presigned URLs.
- SigV4: sorted, RFC 3986-encoded canonical query; S3 single-encoded path; Host includes
  a non-default port; request options are immutable per call and never mutated by the client.
- **One shared SigV4 signer** (in `impl`) serves both requests and presigning. It is **ported**
  from the original `S3SignatureV4`/`HashUtil` (git history, the commit "Merge pull request #41
  from EmadAlblueshi/maven-central") and fixed, NOT rewritten from scratch. The derived signing key
  is cached per (date, region, service, credentials), and the cache holds only the current entry,
  so rotated-out secrets aren't kept in memory.
- `Mac`/`MessageDigest` are not thread-safe: use per-thread instances or `clone()` a prototype per
  use, and never share one instance.
- Multipart: the public operations serve uploads whose parts clients send through presigned part
  URLs; there is no public server-side `uploadPart`. `completeMultipartUpload` checks the list
  before any I/O (1 to 10,000 parts, numbers 1 to 10,000, no duplicates, an ETag each) and sends
  the parts in ascending order, whatever order it gets; a CompleteMultipartUpload `<Error>` inside
  a `200` response (leading whitespace ignored) is an `S3ServiceException` with status 200.
  `listParts` and `listMultipartUploads` return every page in one call, with guards against
  markers that don't advance and a page limit (10,000 parts; 100,000 uploads). Abort's
  `404 NoSuchUpload` is passed through. `putObject` from a stream or file (Phase 4) reuses these
  operations internally (`impl.MultipartRequests`): abort on every failure path; close every
  opened `AsyncFile`; an empty or small body uses a single PutObject.
- Streamed uploads (`putObject(ReadStream)`, `impl.StreamingUpload`; owner decisions,
  2026-11-22): the source is paused synchronously, before any async step or argument check, and
  stays paused (unread) if the upload doesn't start. Its events are handled on the caller's
  context (handed over in order when the source runs elsewhere). Fixed 8 MiB parts
  (`S3ClientImpl.STREAM_PART_SIZE`); a full part is shipped only when the next byte or the end
  arrives, so a stream within one part is one PutObject and the last part is never empty.
  - A part is kept as the source's own buffers (`impl.PartChunks`), never copied into a part-sized
    buffer (owner decision, 2026-12-02: grown by appending, it allocated 2 bytes per byte streamed,
    mostly humongous arrays). Runs of chunks under 4 KiB are appended into buffers of at most
    64 KiB, so a source of tiny chunks leaves a few buffers per part, not one per chunk. The part
    is sent like a `putFile` range, through `Transport.executeStreamed` with its exact
    `Content-Length`, and each buffer is dropped once written.
  - One part uploads while the next fills; the source is paused while a full part waits, so an
    upload holds at most two parts (16 MiB) and the chunks that arrive as it pauses, about 8 MiB
    while the server keeps up.
  - The source must not change a buffer after emitting it, as with any `WriteStream`; the
    `putObject(ReadStream)` javadoc says so.
  - Over plain HTTP each part is hashed incrementally as its chunks arrive, copied through one
    reused array.

  A stream over 10,000 parts (78 GiB) fails with an `S3ClientException`. Every failure
  (source, part, completion, limit) lets an in-flight request settle, aborts the multipart upload
  and fails with the original cause; a failed abort is attached as suppressed. Closing the client
  resets a part in flight instead of waiting for it; a completion (or single PutObject) already in
  flight may finish (see "Closing the client" below).
- File uploads (`putFile`, `impl.FileUpload`; owner decision, 2026-11-22): the file's size is read
  (`FileSystem.props`) and the file opened (then closed) on the caller's context before any
  request, so a missing file, a directory or a file over 5 TiB fails without contacting the
  server. Nothing is buffered: each part is a byte range streamed from its own `AsyncFile` handle
  into its request with an exact `Content-Length` (`Transport.executeStreamed`), two parts in
  flight; the part size is `MultipartRequests.partSizeFor` (the smallest multiple of 8 MiB that
  fits 10,000 parts: 8 MiB up to 78 GiB, 528 MiB at 5 TiB). The transport pipes the range itself,
  not with Vert.x's `send(ReadStream)`, whose pipe ends the request when the body fails: a read
  failure or a range that reads short (the file shrank) resets the request. HTTPS sends
  `UNSIGNED-PAYLOAD`; plain HTTP reads each range twice, hashing it first. A file changed in
  place without a length change isn't detected. On failure or client close, the requests in
  flight are reset, and once they settle the upload is aborted; a completion already in flight
  may finish (see "Closing the client" below). Every handle is closed. File problems are
  `S3ClientException`s; S3 failures pass through.
- Closing the client (`close()`) fails every upload in progress at once, waits at most
  `S3ClientImpl.CLOSE_GRACE_MILLIS` (10 s) for their aborts and for completions already in
  flight, then closes the transport, which fails whatever still waits (a connection in the known
  issue below excepted). The grace is a Vert.x `Timer` (`Vertx.timer`), which, unlike `setTimer`,
  isn't cancelled when the context that created it closes. An abort that didn't finish is
  attached as suppressed; its multipart upload stays on the server, where `listMultipartUploads`
  finds it. Undeploy and `Vertx.close()` close the client the same way, because the client owns
  its `HttpClient`'s lifecycle (owner decision, 2026-12-04): `Transport` creates it through
  `ContextSupport.createOwned`, while a context is current whose close future only the transport
  closes, so Vert.x registers the `HttpClient` there, not with the creating verticle or the
  `Vertx`, and the transport closes it after the aborts. Otherwise Vert.x closes the `HttpClient`
  at the same time as the client, and the aborts fail. Users are never asked to call `close()` in
  `stop()` instead.
- No default idle timeout (owner decision, 2026-12-04, kept on 2026-12-05 when R1 was made
  precise): the client keeps Vert.x's default, none. The docs require one in production, in the
  same words in the README, the manual and the javadoc: "Set an idle timeout in production: it's
  what bounds a request whose server or network goes silent." They ask for one longer than the
  longest silence of a request: a copy may send nothing until it is done, and nothing is read
  while an object stream is paused. A longer one notices a dead connection later, and lets closing
  wait longer in the known issue below.
- **Known issue: a reset request can keep its connection** (Vert.x 5.2.3; owner decision,
  2026-12-04). Resetting an HTTP/1.1 request closes its connection, and Vert.x first writes out
  whatever is queued for it, without limit, while `HttpClient.close()` and `shutdown(timeout)`
  leave a connection that is already closing alone. So when an upload fails, or the client
  closes, while a request's bytes are still queued, because the server or the network stopped
  taking them, the connection stays open until an idle timeout (`HttpClientOptions.setIdleTimeout`)
  or the server closes it, and `close()`, an undeploy or `Vertx.close()` waits for it. A Vert.x
  bug, Vert.x issue #6614 (https://github.com/eclipse-vertx/vert.x/issues/6614); still present on
  `5.2.4-SNAPSHOT` and `master` (checked 2026-12-04).
  The library doesn't work around it (owner decision, 2026-12-04: no workarounds): the docs
  require an idle timeout in production, and the tests of this case set one. Remove this entry
  and the docs' notes once a Vert.x release fixes it (see "Known issues" in the plan).
- **Known issue: a paused object stream's read-ahead leaks when its connection closes** (Vert.x
  5.2.3; owner decision, 2026-12-05). Vert.x queues what it reads for a paused response, and 5.2.3
  drops that queue unreleased when the connection closes (`VertxConnection.handleClosed`). So when
  an idle timeout, the server or the network closes the connection of a paused `S3ObjectStream`, the
  pooled buffers already read for it leak. `cancel()` leaks nothing: it resumes the response, so
  Vert.x drains the queue. The cause of Vert.x issue #6589
  (https://github.com/eclipse-vertx/vert.x/issues/6589), fixed for 5.2.4 by PR #6597
  (https://github.com/eclipse-vertx/vert.x/pull/6597), in code that clients and servers share. No
  workaround: the docs state it where they require an idle timeout, and no test closes the
  connection of a paused object stream while body data is queued for it until the bump to 5.2.4,
  which adds one and removes this entry and the docs' notes (see "Known issues" in the plan).
- Large objects are never buffered in memory. `getObject` (Buffer) is for small objects only and
  is size-capped: it fails with an `S3ClientException` pointing to `getObjectStream` instead of
  buffering a body over the cap. `getObjectStream` streams the body with backpressure.
- Every buffered response body is size-limited (`impl.Transport`): `maxBufferedObjectSize` for
  `getObject`, a fixed internal 4 MiB for XML results, and error bodies truncated at 4 MiB. Once a
  body crosses its limit (or its `Content-Length` announces it), the outcome is decided: the result
  (limit error or truncated body) is recorded first, later data, end and failure events are
  ignored, and the request is cancelled best-effort, which closes the connection if the response is
  still in flight. A failure of that cancel (e.g. the response already ended) is ignored. The same
  rule applies to `S3ObjectStream.cancel()`, whose Future never fails. An intentional cancel or
  reset never reaches the log: Vert.x logs the reset of a response (or request) with no handler
  set as an error, so one is set before cancelling (a no-op exception handler where nothing else
  is attached yet); real failures still fail the Future. `TransportStubTest` checks it by
  capturing the Vert.x log (`VertxLogCapture`).
  A HEAD response's `Content-Length` describes the object and never counts as a body.
- The transport assembles the whole exchange in one task on the caller's context
  (`Caller.onContext`) before the request is sent: signing, sending, and every continuation that
  consumes the response. So the response head reaches them inline in the task that delivers it,
  and body handlers are attached before any body event. Never attach a response-consuming
  continuation from another thread (e.g. a non-Vert.x caller's): it may run in a later task, after
  Vert.x has dropped the body and ended the response ("Response already ended"). Response events and
  object-stream handlers run on the caller's context (rule 4).
- `S3ObjectStream` is handed out paused, with its own handlers attached to the response at once
  (Vert.x drops chunks that arrive with no handler set). It delivers at most one terminal event
  (end, failure or cancellation). `cancel()` closes the connection if the response is still
  arriving, and fails the stream with an `S3ClientException`, so pipes don't hang. Object streams
  must be consumed or cancelled; docs and examples always show the cancel on paths that don't
  consume. That includes a failed `pipeTo` and, for an `HttpServerResponse`, the response's close
  handler: `send(stream)` doesn't notice a disconnected HTTP client until a write fails (Vert.x's
  pipe doesn't watch the destination), and on a write failure Vert.x resumes the stream and drains
  the object. `ReadStream`'s `pipeTo`, `collect` and `pipe` build their Futures on context-less
  promises, so a pipe's would complete wherever its destination completes `end()`:
  `ObjectStreamImpl` overrides all three (the pipe's `to` through a wrapper) and binds their
  Futures to the context that calls them, as `cancel()`'s is. A terminal failure that finds no
  exception handler is kept and delivered once, on the stream's context and never from inside the
  setter, to the next exception handler set (owner decision, 2026-12-05): Vert.x reports a closed
  connection even while the stream is paused, possibly before its consumer attaches, and a
  cancellation is delivered after `cancel()` returns, so a `collect`, `pipeTo` or `pipe` started
  afterwards fails instead of waiting forever.
- CopyObject (owner decisions, 2026-12-04): one request, no UploadPartCopy, within a bucket or
  between buckets of the same account and region. `x-amz-copy-source` is `/bucket/key`, the key
  encoded as in a request path, and signed. Checked before any request, with an
  `S3ClientException`: the destination's bucket and key as for any object, the source's key, and
  the source's bucket by the general rules only (it is named in a header, never in the host); a
  copy onto itself without `REPLACE`; a content type or user metadata with `COPY`, which servers
  silently ignore. The 5 GiB limit is documented, not checked. A `200` whose body is an `<Error>`
  document is an `S3ServiceException` with status 200, as for CompleteMultipartUpload; an
  unreadable result is an `S3ClientException`. `NoSuchBucket` may name either bucket (servers
  differ). A copy may send nothing until it is done, so an idle timeout shorter than the copy makes
  its outcome unknown; the docs say how to find out, and that copying again is safe.
- ListObjectsV2 always sends `encoding-type=url`. Keys and prefixes are decoded (form-style:
  `+` is a space) only when the response says `<EncodingType>url</EncodingType>`. There is no
  paging helper: the caller pages with the continuation token.
- Object keys are validated before any I/O (`impl.ObjectRequests`): 1 to 1024 bytes of valid
  UTF-8. So are ranges (a single `bytes=` range), content types and user metadata (token names,
  case-insensitive; printable US-ASCII values).
- Bucket names are validated before any I/O (`impl.BucketNames`): the general S3 rules, plus no
  dotted names with virtual-hosted-style access over HTTPS. An invalid name is a failed Future
  with an `S3ClientException`.
- Every request carries `User-Agent: vertx-s3-client/<version>` (unsigned). The version is
  filtered into `impl/version.properties` at build time and never hard-coded.
- Errors map to the library's `S3Exception` hierarchy: `S3ServiceException` for error responses
  (HTTP status, S3 code, request ids, details; bodiless and non-XML responses included) and
  `S3ClientException` for everything else (connection, TLS, unreadable response, invalid argument,
  closed client). Redirects are never followed. `S3Exception` extends `VertxException`;
  `S3ServiceException` carries no stack trace (as Vert.x's server-reported errors) but keeps
  suppressed exceptions (it overrides `fillInStackTrace()` rather than using Vert.x's
  `noStackTrace` flag, which also drops them), while `S3ClientException` keeps both.

## Presigned URLs
- A synchronous `@VertxGen` API returning the URL as a `String`, with no `Future`. It's usable
  standalone via `S3Presigner.create(S3ClientOptions)` without a `Vertx` instance, and from the
  client as `S3Client.presigner()`: a `@CacheReturn` accessor sharing the client's signer, usable
  after `close()` (owner decision D2, 2026-11-21). It holds no resources and is thread-safe.
- Signatures (owner decision, 2026-11-21, audit A4 as revised): the expiry is an amount and a
  `TimeUnit`, in Vert.x's order (as `Future.timeout(long, TimeUnit)`), plus Java-only `Duration`
  overloads marked `@GenIgnore(GenIgnore.PERMITTED_TYPE)`:
  `presignGet`/`presignPut(String bucket, String key, long expiry, TimeUnit unit)` and
  `presignGet`/`presignPut(String bucket, String key, Duration expiry)`. Both forms validate the
  expiry: positive, a whole number of seconds, at most 7 days (604800 s). No `URI`, `Instant`,
  `Clock` or `Duration` in any other public signature.
- Query-string auth with `UNSIGNED-PAYLOAD`, through the shared signer, with the static
  credentials of its options (there is no credentials provider).
- The presigner endpoint is configurable separately from the client endpoint (public host vs
  internal Kubernetes address). Host is signed with the port when it's non-default.
- GET and PUT. Without options only `host` is signed, so the uploader may send any
  `Content-Type`. `X-Amz-Security-Token` support, and RFC 3986 key encoding with `/` preserved.
- Options (owner decision D5, 2026-11-22, partly reversing D3): two data objects, so a GET option
  can't be passed to a PUT. `S3PresignPutOptions` (`contentType`, `contentMd5`, `contentLength`)
  become signed headers the uploader must send exactly; `S3PresignGetOptions` (`contentType`,
  `contentDisposition`, `cacheControl`) become signed `response-*` query parameters that override
  the download's response headers. Setter names have no `response` prefix. The options overloads
  (`TimeUnit` and Java-only `Duration` forms, `@Nullable` options) return an `S3PresignedRequest`
  data object (`url`, `method`, `headers` to send); the `String` methods stay for the simple
  case. `S3PresignedRequest.toString()` never includes the URL. Values are non-empty printable
  US-ASCII; `contentMd5` is canonical padded base64 of 16 bytes; non-ASCII file names go through
  `S3PresignGetOptions.attachment`/`inline` (RFC 6266/8187). Invalid values throw
  `IllegalArgumentException`. Don't add other presign options unless the owner asks (the deferred
  list is in the scope section).
- Signed `Content-Length` (owner decision D6, 2026-11-23): `@Nullable Long getContentLength()` /
  `setContentLength(@Nullable Long)` on `S3PresignPutOptions` and `S3PresignUploadPartOptions`,
  `null` meaning not signed (codegen rejects a primitive `long` setter next to a nullable getter).
  It pins the exact size: 0 to 5 GiB for a `PUT` (S3's single-PUT limit) and for a part; the
  5 MiB minimum of non-last parts can't be checked by the presigner (the server answers
  `EntityTooSmall` on completion). `S3PresignedRequest.headers` keeps a fixed order whatever the
  setter order: `Content-Type`, `Content-MD5`, `Content-Length` (parts: `Content-MD5`,
  `Content-Length`). The uploader must send a real `Content-Length`, never a chunked body.
- Multipart parts (owner decision, 2026-11-22, step 3.6): `presignUploadPart(bucket, key,
  uploadId, partNumber, expiry, unit)` plus the Java-only `Duration` overload, and overloads with
  `S3PresignUploadPartOptions` (`contentMd5`, `contentLength`: a part has no content type of its own)
  returning `S3PresignedRequest`. The part number and upload id are signed query parameters;
  part numbers 1 to 10,000 and a non-empty upload id, else `IllegalArgumentException`.
- Time comes from the system UTC clock. A `java.time.Clock` is only an impl test hook (a
  package-private constructor), never part of the public API.
- Presigned POST (browser form policy) is out of scope.

## XML
- JDK StAX only, always via `XMLInputFactory.newDefaultFactory()`: never the StAX provider on
  the application's class path (e.g. Woodstox), so the hardening behaves the same everywhere.
  One factory per parse (the JDK factory isn't thread-safe to share).
- Parsers disable DTDs and external entities (`SUPPORT_DTD=false`,
  `IS_SUPPORTING_EXTERNAL_ENTITIES=false`, empty `ACCESS_EXTERNAL_DTD`/`ACCESS_EXTERNAL_SCHEMA`)
  and reject any DTD or entity-reference event outright. Depth and element-count limits apply.
  All parsing goes through `impl.S3Xml`.
- Request bodies are written only with `impl.XmlWriter`, which escapes all text and attribute
  values (keys, ETags, tags) and rejects characters XML 1.0 can't represent. Never build XML by
  string concatenation.

## Security
- Never log credentials, `Authorization`, `x-amz-security-token`, or presigned URLs.
- **Logging** (owner decisions, 2026-11-25, log-redaction audit): the library logs nothing except
  one warning when a client is created with `HttpClientOptions.logActivity` on
  (`S3ClientImpl.WIRE_LOG_WARNING`, logger `io.github.emadalblueshi.vertx.s3.S3Client`, through
  `ContextSupport.warn`). `logActivity` makes Netty log the raw traffic, credentials included,
  below the library, where nothing can be redacted: the docs say never to enable it in production.
  Don't add other logging without the owner's approval.
- **Exceptions are safe to log:** none contains the secret key, the session token, a request's
  `Authorization` value or signature, or a presigned query string. `ErrorMapper` leaves AWS's
  signature-debugging fields (`AWSAccessKeyId`, `StringToSign`, `StringToSignBytes`,
  `SignatureProvided`, `CanonicalRequest`, `CanonicalRequestBytes`, any case) out of the details,
  and `impl.Redaction` replaces those values with `[REDACTED]` wherever an error response echoes
  them: the message (a non-XML excerpt is redacted before it is cut), code, resource, request ids
  and details (a detail named after a secret is dropped). The transport builds the redaction per
  response, from the credentials and the request's `Authorization` header. Option validation never
  quotes an endpoint's user info, query or fragment. Vert.x, Netty and JDK exceptions attached as
  causes are kept as they are: they describe transport failures.
- Options `toJson()`/`toString()` never expose secrets: the secret key and session token are
  omitted or masked. `S3ClientOptions.toJson()` also strips what Vert.x writes in clear inside the
  nested `HttpClientOptions` JSON: the `password`/`aliasPassword` entries (key and trust stores,
  proxy auth) and inline key material (owner decision, 2026-12-03), i.e. key and trust store bytes
  (`value`) and PEM private keys (`keyValues`).
- No default credentials; fail fast when they are missing.
- **Credentials are static** (owner decision, 2026-11-21, audit A3):
  `S3ClientOptions.setCredentials(S3Credentials)` is the only way to configure them, and it is
  fully JSON (`new S3ClientOptions(config.getJsonObject("s3"))`). The client copies them at
  creation; to change keys, create a new client. No credentials provider, `Supplier` overload or
  other rotation mechanism unless the owner asks (then as an overload).

## Testing rules
- **No flaky tests.** Every test must be deterministic regardless of machine or runner speed:
  control the ordering of events explicitly (e.g. a stub that withholds a response until the
  client acts, or a fake that delivers events in a scripted order), never rely on timing. A flaky
  test is treated as a bug in the code or the test and fixed at its root cause; it is never
  retried, re-run to green, or disabled. Timeouts are only a safety net that turns a hang into a
  failure, never part of what a test checks.
- vertx-junit5. Integration tests run against Silo, and opt-in against Ceph RGW, via
  Testcontainers. Both images are pinned to an exact release tag (never `latest`); don't change a
  tag without asking. Prefer the JVM-wide `S3TestBackend.sharedSilo()`/`sharedSiloTls()` and
  `sharedCeph()`/`sharedCephTls()` (one Ceph container for both; never stop them; use unique bucket
  names) over starting a container per test class.
- **Silo is the default container backend; Ceph RGW is the opt-in second** (`S3_TEST_CEPH=true`).
  Integration tests are backend-agnostic: `S3TestBackend` supplies the endpoint, region,
  credentials and TLS. Besides Silo and Ceph (HTTP and HTTPS each) there is one opt-in, generic
  `ExternalBackend`, configured only by the `S3_*` environment variables (no provider names in
  variables, classes or tests). Backend credentials are never committed.
- Suites run against several backends without duplication: an abstract `*TestBase` holds the
  tests; one subclass per backend (`*SiloTest`, `*SiloTlsTest`, `*CephTest`, `*CephTlsTest`,
  `*ExternalTest`) supplies it. Backend differences are explicit expectations in the subclasses,
  never skipped assertions. Ceph and External subclasses are `@EnabledIf` on a local
  `configured()` method, so they are skipped, never failed, when their variables are missing.
- **Tests must be safe on a real account:** buckets get unique `vertx-s3-it-` names
  (`TestResources.uniqueBucketName()`); every bucket and key is registered with `TestResources`
  before it is created, and cleanup deletes everything even when tests fail. Keep bucket
  creation to a minimum (providers rate-limit it): object tests share one suite bucket, and the
  copy suites a source and a destination bucket, so an External run creates seven buckets (owner
  decision, 2026-12-04); other checks that need extra buckets stay in the Silo subclasses.
- Every public async operation has a context test: from an **event-loop verticle**, a
  **worker verticle**, and a **virtual-thread verticle**, assert that
  `Vertx.currentContext()` inside every callback / Future completion is the same instance as
  the context captured before the call. Cover failures as well as successes.
- The harness complements the context-bound-Futures rule (Vert.x rule 3) but can't replace it.
  Its completion check can't detect timing-dependent violations: if a Future is already complete
  when the harness attaches its listener, the listener runs synchronously on the caller's thread
  and the check passes, even if the implementation used a context-less promise. Its binding check
  (`assertBoundToCallerContext`) can, for the one Future it is given: once that is complete, a
  listener attached from a plain thread must run on the context it completed on, which a
  context-less promise never does. The context tests of `collect`, `pipeTo` and `pipe` use it: a
  composition around their Futures would complete on the context of the Future it starts from.
  Review and the rule-3 guard tests in `PackagePolicyTest` enforce rule 3. One scans main sources
  for context-less Future factories and confines `io.vertx.core.internal` to `impl.ContextSupport`;
  the other checks that impl classes override every default method returning a `Future` or a
  `Pipe` that their API interfaces inherit from Vert.x, which no source scan sees.
- A failure that happens before an object stream's consumer attaches (a closed connection, a
  cancellation) is scripted on a fake response (`impl.ScriptedObjectStream`) in the context
  suites, so it comes first on every caller kind. Over a real connection, where the order depends
  on timing, the context suites also have a stub close the connection right after the head, and
  assert only what holds in every order: `collect`, `pipeTo` and `pipe().to` fail with an
  `S3ClientException`, on the caller's context. A test that asserts only what holds in every order
  is deterministic.
- Virtual-thread tests are tagged `@Tag("virtual-threads")`. They are excluded only in the JDK 11 job.
- Test code compiles with `--release 11`, same as main. Virtual-thread verticles are deployed
  through the Vert.x API only (`ThreadingModel.VIRTUAL_THREAD`), never through JDK
  virtual-thread APIs.
- Payload signing is covered against Silo: HTTPS (unsigned, buffered and streamed) and plain
  HTTP (signed: inline, and above the `executeBlocking` threshold). HTTPS uses a committed,
  test-only self-signed certificate with a long expiry under `src/test/resources` (named so it
  is obviously test-only).
- The `S3ClientObject*` suites (every backend) round-trip `putObject(ReadStream)` and `putFile`
  with 5 MiB parts through the package-private hooks: 0 and 1 byte, one part, one part and a byte,
  exact and inexact multiples; a stream that fails mid-upload leaves no open upload and no object.
- Streaming tests cover backpressure (slow consumer), empty stream, exact part-size multiples,
  failures, and abort.
- Streamed-upload memory (`StreamingUploadMemoryTest`, owner decision, 2026-12-02) is tested
  against a plain-HTTP stub on its own `Vertx` that checks every body against its signed hash:
  - The uploading event loop allocates less than one byte per byte streamed: 24 MiB in 64 KiB
    chunks, 8 MiB parts. A part buffer grown by appending allocated 3, and one copy per part
    would allocate over 1; paranoid leak detection alone leaves about 0.4.
  - A source of 100-byte chunks leaves at most a few buffers per part while a part waits.
- Test data is generated at runtime: random bytes of exact sizes (e.g. 0, 1 byte, 5 MiB,
  n × 5 MiB, 5 MiB + 1). Never commit large binary fixtures.
- `PackagePolicyTest` enforces the package layout on the compiled classes: everything is in
  the API, `impl` or `examples` package; API types are public and `S3`-prefixed; no API
  signature mentions an impl type; impl classes are package-private unless allowlisted; the
  module exports only the API package; API names don't clash with JDK or Vert.x public types;
  every public API interface is `@VertxGen`.
- The signer has unit tests against the AWS SigV4 test suite, vendored from botocore under
  `src/test/resources/aws4-testsuite` (Apache-2.0, with its LICENSE and NOTICE; don't edit the
  vectors). S3-specific rules are unit-tested and verified against Silo, which checks signatures
  server-side.
- Presigning has unit tests against the AWS SigV4 published presign examples, using a fixed
  `Clock` through the impl test hook. The `S3ClientPresign*` suites (Silo, Silo-TLS, Ceph,
  Ceph-TLS, External) download and upload through presigned URLs with a plain Vert.x `HttpClient`,
  sending each URL exactly as returned (`setAbsoluteURI`), including the presign options: signed
  headers sent exactly, wrong or missing, a body that doesn't match its `Content-MD5`, a body of
  another size than its signed `Content-Length` (alone, and with `Content-Type` and `Content-MD5`
  signed too), a chunked body, and GET response overrides. How a backend reports a missing signed
  header and a chunked body to a URL signing `Content-Length` are explicit expectations in the
  subclasses (Silo: 400 `AccessDenied` and 411 `MissingContentLength`; Ceph: 403
  `SignatureDoesNotMatch` for both). Expired URLs are signed in the past through the `Clock`
  hook; tests never wait for a URL to expire.
- The `S3ClientMultipart*` suites (Silo, Silo-TLS, Ceph, Ceph-TLS, External) upload parts through
  presigned part URLs with a plain `HttpClient`: round trip, parallel parts reported out of order,
  resume via `listParts`, `listParts` paging, abort, a wrong ETag, part-order rules,
  `EntityTooSmall`, a per-part `Content-MD5`, per-part signed `Content-Length` (a wrong length
  rejected, the last part the remainder), and an orphaned upload found by `listMultipartUploads` and aborted. How
  a backend matches a ListMultipartUploads prefix and answers a second abort are explicit
  expectations in the subclasses (Silo: whole keys only; `204`), as are the error code of
  ListParts for an aborted upload (Ceph: `NoSuchKey`) and whether the server pages
  ListMultipartUploads (Ceph does, so the paging test runs against a real server there; Silo
  returns everything in one page). The suite aborts every upload left open in its bucket before
  cleanup.
- The `S3ClientCopy*` suites (Silo, Silo-TLS, Ceph, Ceph-TLS, External) copy within a bucket and
  between buckets, with `COPY` and `REPLACE`, odd keys included, and check every copy by digest,
  its ETag against `headObject`'s and its `Last-Modified` to the second; a failed copy is checked
  to have stored nothing. A multipart source's ETag and the bucket that `NoSuchKey` and a missing
  source bucket's `NoSuchBucket` name are explicit expectations: Silo's by default, overridden for
  Ceph, and kept for External, unverified until gate 7 runs the external profile against real
  Spaces (owner decision, 2026-12-04).
- Log redaction (owner decision, 2026-11-25): `LogRedactionStubTest` (no Docker) holds the
  control: with `logActivity` on, the capture of everything logged at every level
  (`VertxLogCapture.everything()`) sees Netty's hex dump with the `Authorization` value and the
  token, so "nothing logged" can't pass vacuously. It also covers the warning, AWS's real
  `SignatureDoesNotMatch` (built from the actual request) and `ExpiredToken` documents, echoes in
  every field, a proxy page cut mid-header, HEAD, the CompleteMultipartUpload 200 error and
  transport failures. The `S3ClientLogRedaction*` suites (every backend) capture everything logged
  while the client runs the main operations and presigning and meets S3 failures; `Leaks` checks
  that neither the log nor any exception contains a secret, a 16-character fragment of one or a
  presigned URL's signature. Failure messages mask what they found.
- **Netty leak detection** (release gate 4, 2026-11-25): every test run tracks every buffer
  (surefire sets `io.netty.leakDetection.level=paranoid`). Every test class that runs Vert.x
  registers `@ExtendWith(NettyLeakCheck.class)` before `VertxExtension` (`PackagePolicyTest`
  checks it). After the class, once its Vert.x instances are closed, and at the end of the run,
  `NettyLeaks.collect()` forces two garbage collections (each confirmed by a sentinel reference)
  and makes Netty drain its queue; any leak report fails the class or the run, with Netty's access
  records. `NettyLeakCheckTest` is the control: a buffer leaked on purpose is reported. Netty's
  leak reports are captured, not printed. A stub server that stops reading is a paused TCP server:
  Vert.x's HTTP server drops a paused request's pooled body buffers unreleased when the connection
  closes. Such tests fix both socket buffers (client send 64 KiB, server receive 4 KiB) and write
  chunks of 1 MiB, more than the sockets and the paused server can hold, so bytes stay queued from
  the first chunk on whatever the timing (Vert.x's write queue reports full after 16 messages, not
  after a number of bytes). A request reset with bytes queued keeps its connection until an idle
  timeout closes it (the known issue under "S3 conventions"), so these tests set a 1 s idle
  timeout, wait for nothing it can preempt, and check only what holds whether it fires before or
  after the test's own steps. A closed connection is counted through a metrics SPI, which hears of
  it once Netty reports the channel inactive, possibly after `close()` has completed: wait for the
  count.
- **Soak** (release gate 5, `soak.S3ClientSoakTest`; owner decisions, 2026-11-26): on demand only,
  never in CI. Eight workers, one verticle each, share one client against a dedicated Silo over
  HTTPS, with paranoid leak detection. Silo's data is on a tmpfs, and deleted objects' data is
  purged every 5 s (`S3TestBackend.siloTlsInMemory`; Silo arms its first purge before it reads that
  setting, so `start()` waits about 5 minutes for it). The `Vertx` is built with a counting metrics
  SPI (`SoakMetrics`), so connections, requests waiting for one and requests in flight are exact
  (Vert.x 5.2 reports no lease durations through the SPI; a request in flight holds its connection).
  A sample is taken under load every 30 s. At each checkpoint the workers finish their operations,
  then `NettyLeaks.collect()` runs (two confirmed GCs) and everything is measured idle. Hard
  violations stop the run at once: a leak report, an unexpected outcome, a request waiting for a
  connection or in flight when idle, a `CLOSE_WAIT` socket, more sockets than the pools hold, an
  open multipart upload or leftover object, the heap past twice its growth limit. The trends
  (`SoakLimits`) are judged at the end against the median of the first three checkpoints after
  warm-up. The documented command caps the heap at 512 MiB. The test JVM clears soft references at
  every GC (`-XX:SoftRefLRUPolicyMSPerMB=0`, checked at start): the JDK's TLS 1.3 client caches each
  full-handshake session softly, and that session keeps every session later resumed from it
  reachable (`SSLSessionImpl.childSessions`), so with a large heap the live heap grows with every
  new connection for hours, although the GC would reclaim it all under pressure. Thresholds change
  only with the owner's approval. If main code changes after the owner's 8-hour run, it runs again.
  The workload copies into a second bucket (owner decision, 2026-12-04), and checkpoints count the
  leftover objects in both buckets.
- XML tests cover escaping and rejection of DTD/external-entity payloads.
- No `*Blocking` calls on event-loop threads in tests. Tests are independent (no ordering, no
  shared static client state across test classes).

## CI
- JDK 21 job: `mvn verify`, the full suite including virtual-thread tests.
- JDK 11 job: `mvn verify` with virtual-thread tests excluded. It proves the main artifact
  builds and the rest of the suite passes on 11.
- Both jobs must pass without `-Dapi.version` or other Docker workarounds.
- Ceph RGW job (`.github/workflows/ceph.yml`): the `S3Client*CephTest`/`*CephTlsTest` suites on JDK
  21 with `S3_TEST_CEPH=true`, on demand and weekly, never on every push (owner decision,
  2026-11-22). GitHub runs its schedule on the default branch only.
- Deploy job (pushes to `master`, after the tests): deploys a `-SNAPSHOT` version to the Central
  Portal's snapshot repository and skips any other version.
- Release job (`v*` tags only, after the tests): fails unless the tag is `v` followed by the pom's
  version, then runs `mvn deploy -Prelease` on JDK 11, which signs, uploads to the Central Portal
  and waits for validation. Publishing is manual, in the Central Portal (`autoPublish` is off).
- Release dry run (`.github/workflows/release-dry-run.yml`; owner decision, 2026-12-03): dispatched
  by hand, it runs the release job's steps with the real secrets, signing included, but with
  `-DskipUpload=true`, so nothing reaches the Central Portal, then verifies every staged signature.
  Dispatch it on `master` before tagging a release (step 4 of the plan's release checklist). It
  has no tag check.

## Branch & commit conventions
- Work on feature branches off `master`. Never commit to `master` directly.
- Small, focused commits, imperative subject (≤72 chars), body explains why.
- Mark breaking API changes with `BREAKING:` in the commit body.
- No `Co-Authored-By` or other trailers in commit messages.
- The repository is public. Repo files and commit messages are library-focused only: nothing
  about the owner's personal projects, applications, deployments or business. Owner decisions are
  recorded as "owner decision (date)" with library-focused reasons.
- Docs, javadoc and comments never quote a commit hash (owner decision, 2026-12-03): name a
  commit by its subject, and a release by its tag.
- Releases are tagged `v<version>` on `master`, e.g. `v1.0.0-RC.1` (owner decision, 2026-12-02).
  Pushing a `v*` tag makes CI publish the version the pom holds at the tagged commit, so that
  commit sets the release version; the release job fails if the tag isn't `v` followed by that
  version (see the plan's release checklist). Only the owner tags.

## Do / Don't for AI agents
**Do**
- Read this file and the relevant code before editing. Keep changes scoped to the task.
- Add or adjust tests (including context tests) with every behavior change. Run `mvn verify`.
- Prefer deleting dead code over preserving it. There are no compatibility obligations to
  `object-storage-client`; a public API change means a new RC (see "Releases").
- Ask before adding any dependency, using an `io.vertx.core.internal` API not listed above,
  changing public API shape, or adding a public method or option the scope section doesn't
  cover.

**Don't**
- Don't add anything listed under non-goals, or AWS SDK-style configurability "for
  completeness".
- Don't introduce callbacks, `CompletableFuture`, blocking calls, threads, executors,
  or static state.
- Don't use WebClient, Jackson, or Vert.x `impl` packages outside `io.vertx.core.internal`.
- Don't use Java 12+ language features or APIs in `src/main` or `src/test`.
- Don't make an impl class public, or reference an impl type from an API signature, to "make
  it work". Fix the design, or add an allowlist entry with a reason, after asking.
- Don't remove, replace or restructure build, site or doc tooling (docgen, asciidoctor, javadoc,
  publishing) unless a recorded decision requires it or you are explicitly asked.
- Don't commit, push, tag, or release unless explicitly asked.
- Don't commit secrets, real endpoints, or large binary fixtures. Generate test data at runtime.
- Don't put anything in the repository working tree but the approved diff (owner decision,
  2026-11-26). Scratch files, downloaded or fetched sources, logs, reports and experiment copies
  stay in a scratch directory outside the repository; check `git status` before reporting a step.
  Never copy third-party source into the repository, especially copyleft code (e.g. the AGPL
  sources of a test backend read while investigating it).
- Don't edit generated sources (`*Converter.java`).
