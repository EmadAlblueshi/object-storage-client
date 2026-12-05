# vertx-s3-client revamp — Analysis, Plan, and AGENTS.md proposal

## Scope and non-goals (owner decision, 2026-11-20; applies to every remaining step)
**Goal:** a simple, clean, lean, efficient Vert.x S3 client for basic bucket and object operations,
plus a presigner. **Not** a clone of the AWS SDK.

**In scope:**
- Buckets: create, head, delete, list (ListBuckets, without pagination).
- Objects: `putObject` (Buffer); `getObject` (Buffer, size-capped, small objects only);
  `getObjectStream`; `headObject`; `deleteObject`.
- CopyObject in a single request (owner decision, 2026-12-04, reversing its drop of
  2026-11-21): within a bucket and between buckets of the same account and region, objects up
  to 5 GiB, no UploadPartCopy; in `1.0.0-RC.2`. See "Release sequence after 1.0.0-RC.1".
- Range metadata on object reads (owner decision, 2026-12-04): a range on every read path where
  it makes sense, and the response's status, `Content-Range` and `Accept-Ranges` before the
  body; in `1.0.0-RC.3`.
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
- The analysis report (§1–10), the original decision questions and the original AGENTS.md
  proposal below are a historical record. Where they list missing features or options, this
  section decides.

## 1.0.0 release gates (owner decision, 2026-11-21)
**1.0.0 means correct under load and over time**, not just feature-complete. No version is
published before these gates pass, and the first published version is `1.0.0-RC.1` (no
`0.5.0`). A gate is only relaxed or dropped by the owner.

**Release candidates** (owner decision, 2026-12-02): versioned `1.0.0-RC.N`, tagged `v1.0.0-RC.N`.
- `1.0.0-RC.1` was released on 2026-12-03, on Vert.x 5.2.3, without waiting for 5.2.4. Its code
  is that of the commit "Send streamed upload parts as the source's own chunks"; the release commit
  adds only the version. The 8-hour soak ran on the release commit itself, which was tagged once
  the soak passed (see "Phase 6 — release checklist").
- `1.0.0-RC.2` adds CopyObject, on Vert.x 5.2.3, with its own soak (owner decision, 2026-12-04).
- `1.0.0-RC.3` follows with the Vert.x 5.2.4 bump, the range metadata and
  `S3ClientException.isRequestSent()`, with its own soak (owner decisions, 2026-12-04; see
  "Release sequence after 1.0.0-RC.1").
- Maven orders the versions as intended: `1.0.0-RC.1` < `1.0.0-RC.2` < `1.0.0-RC.10` <
  `1.0.0-SNAPSHOT` < `1.0.0` (checked with Maven 3.10.2's `ComparableVersion`).

**Gates for each release candidate** (published to Maven Central):
1. **Scope complete.** Everything under "In scope" is implemented: the presigner (Phase 3),
   streaming uploads (Phase 4) and lean hardening (Phase 5). Step 9's DeleteObjects was
   explicitly dropped by the owner (2026-11-21) and can be added in 1.x without breaking
   anything; its CopyObject returns in `1.0.0-RC.2` (owner decision, 2026-12-04).
2. **Vert.x idiom audit done and applied.** The library looks, feels and behaves like an
   official Vert.x client. The API shape is final after this gate. The report and the owner's
   decisions on it: [`VERTX_IDIOM_AUDIT.md`](VERTX_IDIOM_AUDIT.md).
3. **Docs complete:**
   - README;
   - the docgen manual;
   - a migration note from `object-storage-client` 0.4.x;
   - a "Running in Kubernetes" README section: memory limits and why large objects must be
     streamed, pool sizing, closing the client on graceful shutdown, and the presigner's public
     vs internal endpoint.
4. **Netty leak detection at `paranoid` in the test runs, with zero leak reports.**
5. **Soak test:** a long-running (e.g. 8 h) mixed workload against Silo:
   - buffered and streamed uploads and downloads;
   - cancels;
   - listings;
   - errors;
   - presigned URLs.

   It asserts flat memory and no leaked connections. It runs on demand, never in regular CI.
   Each release candidate's code gets its own 8-hour run (owner decision, 2026-12-02):
   `1.0.0-RC.1`'s on Vert.x 5.2.3 with the streamed-upload part-buffer fix, `1.0.0-RC.2`'s with
   CopyObject, still on 5.2.3, and `1.0.0-RC.3`'s after the Vert.x 5.2.4 bump (owner decision,
   2026-12-04).
6. **Ceph RGW suites pass:** the shared suites against the opt-in Ceph RGW backend, the gateway
   DigitalOcean Spaces is built on (the `Ceph RGW` workflow, or
   `S3_TEST_CEPH=true mvn test -Dtest='S3Client*CephTest,S3Client*CephTlsTest' -Dsurefire.failIfNoSpecifiedTests=false`)
   (owner decision, 2026-11-22).

`1.0.0-RC.1` met gates 1 to 6 and was released on 2026-12-03 (see "Phase 6 — release checklist").
Gate 6 rested on a local run of its code: the workflow hadn't run yet.

**Gates for `1.0.0`:**

7. **External profile green against real Spaces** in both addressing styles (see the Phase 6
   release checklist for the commands).
8. **Real-world use for 1–2 weeks with no API change.** The library runs in a staging
   deployment on Kubernetes, including presigned browser and mobile uploads. Any API change
   means a new RC and restarts the clock. To evaluate during Kubernetes staging (owner decision,
   2026-12-02), not measured yet: glibc's `MALLOC_ARENA_MAX` and the JVM's
   `-XX:TrimNativeHeapInterval`, two ways to curb the native memory glibc keeps after the JVM
   frees it (see the pre-bump baseline in "Gate 5 — soak").

**Order of the work for `1.0.0-RC.1`** (owner decision, 2026-11-25; all done). One step each: diff
first, verified with `mvn verify`, committed by the owner, decisions recorded here.
1. Step 4d, the signed `Content-Length` (D6): done.
2. The Phase 5 log-redaction audit (see "Phase 5 — log-redaction audit"): done.
3. Gate 4: Netty leak detection at `paranoid` in every test run, zero leak reports (see "Gate 4 —
   Netty leak detection"): done.
4. Gate 3, docs: the "Running in Kubernetes" README section (memory limits and why large objects
   must be streamed, about 16 MiB per concurrent `putObject(ReadStream)` and only a few chunks for
   `putFile`, pool sizing, closing the client on graceful shutdown, the presigner's public vs
   internal endpoint, the origin endpoint rather than a CDN for uploads), the migration note from
   `object-storage-client` 0.4.x, and removing the "under development" warnings (see "Gate 3 —
   docs"): done.
5. Gate 6: the Ceph RGW suites green: green locally, last on 2026-12-02 with the part-buffer fix
   (see "Gate 6 — Ceph RGW suites"); the workflow hadn't run when `1.0.0-RC.1` was tagged.
6. Gate 5, last: the 8-hour soak against Silo, on demand only, never in regular CI (buffered and
   streamed uploads and downloads, cancels, listings, errors and presigned URLs, including ones
   that sign `Content-Length`; flat memory, no leaked connections). If any code changes after the
   soak, it runs again. The soak, its 15-minute validation and three fault-injection runs are done
   (see "Gate 5 — soak"). The owner's first 8-hour run passed and is the pre-bump baseline. The
   streamed-upload part-buffer fix, an internal bug fix allowed under the feature freeze, landed
   in the commit "Send streamed upload parts as the source's own chunks" (see "Streamed-upload part
   buffer"). `1.0.0-RC.1`'s gate run is the owner's 8-hour soak of the commit "Release
   1.0.0-RC.1", which adds only the version to that code, on Vert.x 5.2.3 (owner decision,
   2026-12-02). It passed on 2026-12-03 (see "Gate 5 — soak").
7. Release `1.0.0-RC.1` once that soak passes, tagging the soaked commit, by the steps in "Phase 6 —
   release checklist": released on 2026-12-03.

`1.0.0-RC.2` adds CopyObject on Vert.x 5.2.3, and `1.0.0-RC.3` follows with the Vert.x 5.2.4
bump, the range metadata and `S3ClientException.isRequestSent()`, each with its own soak (owner
decisions, 2026-12-04). `1.0.0` then waits for gates 7 and 8.

**After 1.0.0:** an API compatibility check (japicmp or revapi) in CI.

**1.1.0 candidates:**
- Conditional reads: `If-Match`, `If-None-Match`, `If-Modified-Since` and `If-Unmodified-Since`
  on `getObject`, `getObjectStream` and `headObject`, and `If-Range` on ranged reads (owner
  decision, 2026-12-04; see "Release sequence after 1.0.0-RC.1").
- `FileUpload` hashing a range over plain HTTP copies every chunk (`chunk.getBytes()`); the
  reused array `StreamingUpload` hashes through would avoid it. HTTP only: production uses
  HTTPS, which hashes nothing (owner decision, 2026-12-02).

**Audit numbering:** the idiom audit's decisions ([`VERTX_IDIOM_AUDIT.md`](VERTX_IDIOM_AUDIT.md))
are A1–A6. They were R1–R6 until 2026-12-03, renamed everywhere they are referenced so they can't
clash with the core principles R1–R4 when those land in the repository (owner decisions,
2026-12-02 and 2026-12-03).

**Not needed for 1.0:** a Spaces CI job, more backends, retries, extra options.

## Context
*History (2026-11-20): the sections from "Context" to "Step 2", and from "Decision questions" to
the end, are the first analysis, its questions and the first `AGENTS.md` draft, kept for the record.
The rest of the plan supersedes them, and `AGENTS.md` at the repository root is current.*

Total revamp of `object-storage-client` (renaming to `vertx-s3-client`), for Vert.x 5.2.x applications using S3-compatible storage (e.g. DigitalOcean Spaces, MinIO). Hard requirement: idiomatic Vert.x with strict context correctness. This step was **analysis only**. The only action after approval is writing `AGENTS.md` at the repo root. Nothing is committed.

Branch check: `git branch` shows `* revamping`, so you are on the right branch.

---

## Build & test state (run on a scratchpad copy; the repo's `target/` was not touched)
Environment: JDK 25.0.5.1, Maven 3.10.1, Docker Engine 29.9.3 (API 1.56, min 1.40).

- `mvn -q -DskipTests compile` → **OK** (exit 0, no warnings).
- `mvn test` → **FAIL**: `S3ClientTest.beforeAll:53 » IllegalState Could not find a valid Docker environment`. XmlBodyTest: 4/4 pass.
  - Root cause (verified): Testcontainers 1.21.3 / docker-java default to API 1.32. Docker 29 rejects anything below its minimum (1.40 here). Re-running with `-Dapi.version=1.44` → **BUILD SUCCESS, 23 tests, 0 failures, 1 skipped** (`testDeleteObjectBucket` is `@Disabled`).
  - CI will fail the same way on any runner with Docker ≥ 29. Fix: upgrade Testcontainers to a Docker-29-compatible release (2.x) instead of relying on the property.

---

## Step 2 — Analysis report

### 1. Architecture overview
- **Packages:** `io.github.emadalblueshi.objectstorage.client` (an abstract `ObjectStorageClient` with only `void close()`, plus `ObjectStorageRequestOptions`), `…client.s3` (public API, about 25 types), `…client.s3.impl` (6 classes), `examples` (docgen snippets). Main code is about 2.3k LOC.
- **Entry point:** `S3Client.create(vertx, S3ClientOptions)` → `S3ClientImpl` (S3Client.java:19-21). It wraps one `WebClient` built from `S3ClientOptions.getWebClientOptions()` (S3ClientImpl.java:51).
- **Request building:** every method takes `(XxxOptions, String path[, body])`. The `path` is a raw `"/bucket/key"` that the caller builds; it is never encoded and there is no bucket/key model. The options objects are mutable `MultiMap` bags of headers and query params (`ObjectStorageRequestOptions`).
- **Signing:** `S3ClientImpl.request()` (S3ClientImpl.java:273-298) calls the static `S3SignatureV4.sign(...)`. That call **mutates the caller's options `MultiMap`** (adds host, x-amz-date, x-amz-content-sha256, authorization). Those headers are then copied into a `WebClient` `HttpRequest`. The payload is always hashed in full: `sha256(body.getBytes())`.
- **Sending:** `sendBuffer` / `send` / `sendJsonObject` on WebClient. Every response body is buffered in memory.
- **Response mapping:** `toS3Response(Class)` (S3ClientImpl.java:309-347). A status >300 and <600 means the error XML is parsed with Jackson into `S3ResponseException`. Otherwise Jackson XML maps the body into the model, or returns it as a `Buffer` or `null`. The result is an `S3ResponseImpl`, which **extends `io.vertx.ext.web.client.impl.HttpResponseImpl`**, an internal web-client class (S3ResponseImpl.java:10,16).
- **Multipart:** `putObjectAsStream` / `putObjectFileAsStream` use `S3BufferQueueReadStream` to re-chunk any `ReadStream<Buffer>` into fixed 5 MiB parts and upload them one at a time.

### 2. Vert.x usage
- Vert.x **5.0.4** (pom.xml:33). Target: 5.2.x (5.2.3 is in the local repo).
- **Style:** Future-only API, with no callback overloads and no `CompletableFuture`. The exception is `close()`, which is `void` and synchronous (ObjectStorageClient.java:10, S3ClientImpl.java:227-229).
- **Transport:** WebClient. It adds little value here (no codecs used), and it gets in the way of streaming downloads and streaming request bodies. Recommendation: use `HttpClient` / `HttpClientAgent` directly. Request bodies then go through `HttpClientRequest.send(ReadStream)` or a manual `pipeTo`, and responses arrive as `HttpClientResponse` (a ReadStream).
- **Streaming:** upload only, via a custom re-chunking ReadStream with hand-rolled backpressure (buggy, see §3/§5). There is **no download streaming**: `getObject` buffers the whole object.
- **Codegen:**
  - `@VertxGen` on `S3Client`, `S3Response`, `ObjectStorageClient` and the enums. It is pointless: no language or Rx generators are configured, and `S3Response<T> extends HttpResponse<T>` is borderline codegen-legal.
  - `@DataObject` + `@JsonGen` on every options and model class. This works through `maven-processor-plugin`, with `vertx-docgen-processor` 0.9.8 (stale) added on top.
- **Changes for 5.2.x:**
  - Bump the BOM.
  - Drop the dependency on `web.client.impl.HttpResponseImpl`.
  - `close()` → `Future<Void>`.
  - Add a context close hook.
  - Align Jackson versions or drop Jackson (see §6).
  - Remove `@VertxGen`. **Keep docgen** (see the build tooling policy correction below).
  - Keep `@DataObject`/`@JsonGen` only for options. Run the codegen and docgen processors through `annotationProcessorPaths` instead of maven-processor-plugin.

### 3. Context audit (top-priority finding)
**Verdict:** single-shot calls are correct *by accident*. Vert.x 5's WebClient/HttpClient captures `vertx.getOrCreateContext()` when the request is made and completes its future there, and `compose` keeps that context. The library itself captures and enforces nothing. Multipart, stream handling and blocking work violate the rules:

| # | Location | Problem |
|---|---|---|
| C1 | S3ClientImpl.java:160, 190, 311 | `Promise.promise()` is not bound to a context. Listeners run on whichever thread completes it. For multipart (160, 190) that is the thread that delivered the last part or complete callback, which may not be the caller's context. 311 is saved only because it is wrapped in `compose`. |
| C2 | S3ClientImpl.java:156-183 | `putObjectAsStream` never captures the caller's context. Every stream callback (`handler`/`endHandler`/`exceptionHandler`) runs on **the user stream's owning context**. If that differs from the caller's context (for example an `HttpServerRequest` from another verticle), the whole multipart chain, including `ArrayList s3Parts` and the final future, runs on a foreign context. Nothing checks this or adapts to it. |
| C3 | S3ClientImpl.java:165 (with 158) | The user's `ReadStream` is paused **after** the async `initiateMultipart` round-trip. Until then the stream flows with no handler, so data can be **dropped** (for example from an `HttpServerRequest` body). This is a correctness and data-loss bug as well as a backpressure bug. |
| C4 | S3BufferQueueReadStream.java:94-132 | `handleChunks()` emits several chunks in a `while` loop inside one upstream callback and ignores `pause()`. That breaks the ReadStream contract, and part uploads then run concurrently with the shared `partNumber.get()` (S3ClientImpl.java:171, 204): wrong part↔ETag mapping. |
| C5 | S3BufferQueueReadStream.java:65-67, 37-54, 134 | `endHandler` is only fired from `resume()`/`fetch()`, never from the upstream end. An **empty stream hangs forever**. A size that is an exact multiple of 5 MiB hangs whenever end is delivered after the last resume. `handleEnd` can fire more than once. |
| C6 | S3SignatureV4.java:39 and S3ClientImpl.java:288 | Full-body SHA-256 runs **on the event loop**: the whole `putObject` body, and every 5 MiB part. `body.getBytes()` also copies the whole buffer. `HashUtil.hex` uses `String.format` per byte (HashUtil.java:19). `MessageDigest`/`Mac.getInstance` is looked up on every call (HashUtil.java:26, 37). |
| C7 | S3ClientImpl.java:314, 327 | Jackson XML (de)serialization inline on the caller thread. That is fine for small payloads, but large ListObjects / ACL bodies would be heavy CPU on the event loop. |
| C8 | S3ClientImpl.java:109, 282 | Synchronous throws from public async methods. `putBucket` wraps `JsonProcessingException` in `RuntimeException`, and NPEs come from null options or args. Async methods must return a failed Future instead. |
| C9 | S3ClientImpl.java:227-229 | `close()` is `void`, has no close hook, and doesn't track in-flight operations. Undeploying a verticle mid-multipart leaves orphaned uploads. |
| C10 | S3ClientImpl.java:280-282, 67 | Shared mutable state: the caller's options `MultiMap` is mutated during signing (and `copyObject` mutates it too). Reusing one options instance concurrently from two contexts is a data race, and reusing it sequentially breaks the signature (see §5). |
| C11 | Tests | Tests call `readFileBlocking` / `openBlocking` on the event loop (S3ClientTest.java:138, 176, 390, 412) and share a `static S3Client` across tests. No test checks contexts. |

No own threads, executors, `CompletableFuture`, or static `Vertx` instances exist. That part is good.

**Internal vs public API: recommend narrow, justified use of `io.vertx.core.internal`.**
- Use `ContextInternal ctx = (ContextInternal) vertx.getOrCreateContext()` at call time, then `ctx.promise()` (a `PromiseInternal` bound to ctx, so completion is dispatched to ctx from any thread).
- Use `ctx.addCloseHook(Closeable)` / `removeCloseHook` for verticle-scoped cleanup. There is no public equivalent. Vert.x's own pg/mail/redis clients do exactly this.
- Confine it to one package-private helper in `impl`, and let the context-assertion test suite catch any internal-API drift on Vert.x upgrades.
- The public-only alternative is possible: capture the `Context`, then `ctx.runOnContext` when not `Vertx.currentContext()==ctx`. It is boilerplate-heavy and still cannot provide close hooks.

### 4. S3 API coverage
- **Present:**
  - Objects: PutObject (Buffer), GetObject (buffered), DeleteObject, HeadObject (`ObjectInfo`), CopyObject, GetObjectAcl (`ObjectAcl`).
  - Buckets: CreateBucket (with and without configuration), DeleteBucket, Get/Put/DeleteBucketPolicy, GetBucketPolicyStatus.
  - Multipart: hidden inside the stream upload; initiate, upload part and complete are private.
- **Missing (important for you):**
  - **ListObjectsV2** (the list query options exist in `S3BucketOptions`, but no operation uses them).
  - **DeleteObjects (batch)**.
  - **HeadBucket**.
  - **Public multipart API** with **AbortMultipartUpload**, ListParts and ListMultipartUploads.
  - **UploadPartCopy** (server-side copy > 5 GB).
  - **Streaming GetObject** (ReadStream / pipeTo WriteStream / to file).
  - **Ranged GET** that works (see §5).
  - **Presigned URLs** (GET/PUT).
  - Get/PutObjectTagging.
  - ListBuckets.
  - Conditional PUT (`If-None-Match: *`).
  - Retries.
- **Dead option surface:** `append`, `position`, `retention`, `legalHold`, `versioning`, `objectLock`, `notification`, `location`, `keyMarker`/`maxUploads`/`uploadIdMarker`, `S3Bucket`/`S3Location` (AWS directory buckets) and `S3SignatureVersion` (only `V4`) have no operation behind them.

### 5. Correctness & security risks
- **Canonical query is not sorted** (S3SignatureV4.java:34-36). Requests with more than one query param only work if the caller adds them in sorted order. The comment at S3ClientImpl.java:243 shows the workaround. The canonical query is encoded by Netty's `QueryStringEncoder`, while the wire query is encoded independently by WebClient; any encoding mismatch means `SignatureDoesNotMatch`.
- **Query params use a case-insensitive MultiMap and `set` instead of `add`** (ObjectStorageRequestOptions.java:21, 47). S3 query keys are case-sensitive.
- **Canonical URI is not encoded** (S3SignatureV4.java:55) and the path is sent raw. Keys with spaces, `+`, `%`, unicode, `?` or `#` break or are misrouted. The rule should be: S3 single-encoding, keep `/`, RFC 3986 unreserved set.
- **Canonical headers:**
  - Keys come from `entries()` and are not de-duplicated, so multi-value headers are listed twice.
  - Only the first value is used: `headers.get(key)` (S3SignatureV4.java:46-58).
  - Whitespace is not collapsed.
  - Every header is signed, including anything the user adds.
- **Reusing an options object breaks signing.** The `authorization` header from the previous request stays in the options `MultiMap`, gets signed into the next canonical request with its *old* value, and the server rejects the request. `copyObject` permanently adds `x-amz-copy-source` to the caller's options.
- **Host is signed without the port** (S3SignatureV4.java:42, with the host taken from `getDefaultHost()` at S3ClientImpl.java:283) and forced into the Host header. It works against MinIO on a mapped port only because both sides agree. Evidence: MinIO returns `Location: http://localhost/demo-bucket/...` with the port missing (S3ClientTest.java:380). This **will break presigned URLs**: a browser sends `host:port`.
- **Endpoint model:**
  - Path-style only, implicitly; there is no virtual-hosted style.
  - There is no endpoint URL. Scheme, host and port come from `WebClientOptions`.
  - Region defaults to the magic value `"default"` (S3ClientOptions.java:16).
  - The README uses non-existent `setHost`/`setPort` (README.adoc:25-26).
  - For Spaces you need endpoint `https://<slug>.digitaloceanspaces.com` plus an explicit region. Path-style and virtual-host style both work there.
  - For presign you also need a separate **public endpoint** (in-cluster `minio:9000` vs `localhost:9000` in the browser).
- **Payload hashing:** always full-body and in memory. There are no `UNSIGNED-PAYLOAD` or `STREAMING-AWS4-HMAC-SHA256-PAYLOAD` options, and no `Content-MD5` / checksum support. Recommendation:
  - Make the strategy configurable.
  - For multipart parts, hash **incrementally as chunks arrive**: `MessageDigest.update` per ~64 KB chunk costs microseconds, so nothing blocks and no `executeBlocking` is needed.
  - For a large caller-supplied `Buffer`, use `executeBlocking` above a threshold, or `UNSIGNED-PAYLOAD` over TLS.
  - Do **not** send the new AWS default trailing checksums (`x-amz-checksum-*` / `aws-chunked`). Several S3-compatibles reject them.
- **Credentials:**
  - Default credentials are `"accesskey"`/`"secretkey"` (S3AuthOptions.java:16-17); the client should fail fast instead.
  - The `@JsonGen` converter serializes `secretKey` in `toJson`.
  - No session token (`x-amz-security-token`).
  - No rotation or provider abstraction (k8s Secret rotation).
  - No redaction rule. `setLogActivity(true)` in tests dumps `Authorization`.
- **Error mapping:**
  - `>300` treats 300 as success and every 3xx as an XML error.
  - Bodiless errors (HEAD 404, 304, 412) make Jackson throw `MismatchedInputException` instead of an S3 error, and the status code is lost.
  - Non-XML errors (proxy/LB HTML 502/503) are mis-mapped the same way.
  - `S3ResponseException` carries no status, hostId or cause.
- **Multipart:**
  - No `AbortMultipartUpload` on any failure path, so **orphaned parts are billed on Spaces**.
  - The `AsyncFile` is **never closed on success** (S3ClientImpl.java:214-216): an FD leak.
  - The file is opened *after* initiate (S3ClientImpl.java:192), so a missing file leaves an orphaned upload.
  - Part size is fixed at 5 MiB, which caps objects at about 48.8 GiB (10k parts).
  - `promise.fail` (not `tryFail`) can throw `IllegalStateException` (S3ClientImpl.java:174, 207).
  - An empty stream would start an invalid zero-part multipart; it should fall back to PutObject.
- **Option bugs:**
  - `range()` emits `"0-100"` without the `bytes=` prefix (S3ObjectOptions.java:73-75).
  - `ifUnmodifiedSince` sets `if-modified-since` (S3ObjectOptions.java:83-85).
  - `putHeaders(MultiMap headers)` / `addQueryParam(MultiMap)` shadow the field, so they are self-adds and the options are never updated (ObjectStorageRequestOptions.java:41-44, 56-59).
  - `S3Acl.PUBLIC("public")` is not a valid canned ACL (S3Acl.java:11).
  - `putBucketPolicy` signs `policy.toBuffer()` but sends `sendJsonObject(policy)` (S3ClientImpl.java:135-139). This is fragile: the signature only holds if both encodings produce identical bytes.
- **No retries, timeouts or clock-skew handling.**

### 6. Code quality
- **API:**
  - Inconsistent naming: `ObjectInfo`, `ObjectAcl` (capitalized), `putObjectAsStream`, `putBucket`.
  - Options go in the first parameter.
  - Bucket and key are hidden in a raw path string.
  - The response type leaks WebClient's `HttpResponse` (cookies, followedRedirects, `bodyAsJsonArray`).
  - `contentLength()` returns `String`.
  - `@CacheReturn` is on `requestId` for no reason.
- **Options:**
  - Mutable header bags with a casting-heavy covariant-override pattern (`(S3ObjectOptions) super.putHeader(...)`) repeated in three classes.
  - The `S3ClientOptions` copy constructor is shallow (S3ClientOptions.java:33-38).
  - `S3AuthOptions` has no copy of its own JSON support and no `toJson`.
  - `ObjectStorageRequestOptions` claims `@DataObject` but its JSON converter cannot round-trip `MultiMap`.
- **Error model:** a single `S3ResponseException`, plus raw Jackson exceptions leaking out.
- **Null handling:** nothing is validated; `Objects.requireNonNull` appears only in the constructor.
- **Logging:** none. That is acceptable, but there is no debug path either.
- **Dependencies:**
  - Jackson **version skew**: `jackson-dataformat-xml` 2.16.1 sits next to databind/core 2.18.2 from the Vert.x BOM.
  - XML pulls in woodstox + stax2 + jsr310 + databind.
  - Recommendation: replace them with **JDK StAX** (`java.xml`, zero deps, DTD/external entities disabled) plus a small hand-written XML writer. S3's XML is trivial.
- **Dead code:**
  - The `ObjectStorageClient` abstraction (a "SWIFT someday" layer, see index.adoc).
  - `CephRadosGatwayContainer` (unused, image tag `latest`).
  - `ObjectStorageClientOptionsTest` (empty).
  - Test resources `endpoints`, `user.json`, `group.json`, `service-account-credentials.json`, `set-policy-multi.json` and most likely `bucket.json` (MinIO admin leftovers, unreferenced).
  - The dead options listed in §4.
- **Duplication:** `putObjectAsStream` and `putObjectFileAsStream` are near copies. `S3ResponseImpl` overrides 15 methods only to call `super`.

### 7. Tests
- `S3ClientTest`:
  - One ordered, stateful integration suite against MinIO (`RELEASE.2025-03-12…`) via a custom `GenericContainer`.
  - A static client and order-dependent tests (`@Order`).
  - Mostly asserts headers and status codes.
- `XmlBodyTest`: 4 Jackson mapping unit tests.
- **Gaps:**
  - No SigV4 unit tests (no AWS test vectors).
  - No context assertions at all.
  - No worker or virtual-thread verticles.
  - No backpressure, empty-stream, exact-5-MiB, failure or abort tests.
  - No special-character keys.
  - No error mapping for HEAD/304.
  - No tests of concurrent operations.
  - No Spaces smoke test.
  - Integration tests run under surefire even though failsafe is configured, and there are no `*IT` classes.
  - The large-image test file (12.7 MB, three parts) is committed to the repo.

### 8. Build & CI
- **pom:**
  - `release 11` (pom.xml:300) while javadoc uses `<source>8</source>` (pom.xml:271).
  - `doclint none`.
  - maven-processor-plugin + docgen + asciidoctor site.
  - A **test-jar is attached and published** to Central (it ships test containers).
  - Unused build-helper plugin.
  - No enforcer.
  - No formatter (spotless) despite `.editorconfig`.
  - central-publishing-maven-plugin 0.7.0 with a gpg profile.
  - Plugin versions are mid-2024.
- **CI:**
  - `actions/setup-java@v3` (outdated).
  - No Maven cache.
  - JDK matrix 11/21.
  - Job names still say **OSSRH** (sunset; the Central Portal is actually used).
  - Releases trigger on **any** tag (`'*'`).
  - Snapshot deploy needs Central Portal snapshots enabled for the namespace.
  - Tests will fail on Docker 29 runners (see the Testcontainers issue above).
  - No `concurrency` group and no `permissions:` block.

### 9. Docs
- README:
  - The example uses `WebClientOptions.setHost/setPort`, which don't exist; `Examples.java` correctly uses `setDefaultHost`.
  - Uses `readFileBlocking` and `openBlocking` in the example.
  - Callback-style `onComplete` boilerplate.
  - Doesn't mention that paths must include the bucket and be pre-encoded.
  - Says nothing about Vert.x version, Java version or Maven coordinates.
- `index.adoc` promises SWIFT/Ceph/Garage generality that the code doesn't have.
- The CI badge points at the old repo name.

### 10. Rename inventory
| Where | Current value |
|---|---|
| pom.xml:7 | `<artifactId>object-storage-client` |
| pom.xml:11-13 | name `Object Storage Client`, description, `url …/object-storage-client` |
| pom.xml:268 | javadoc `io/github/emadalblueshi/**` (stays if groupId kept) |
| pom.xml:380-382 | scm connection/developerConnection/url `…/object-storage-client(.git)` |
| package-info.java:1 | `@ModuleGen(name = "object-storage-client", groupPackage = "io.github.emadalblueshi")` |
| META-INF/MANIFEST.MF:1 | `Automatic-Module-Name: io.github.emadalblueshi.objectstorage.client` (no module-info.java exists) |
| All 37 main + 5 test Java files | package `io.github.emadalblueshi.objectstorage.client[.s3[.impl]]`, `…objectstorage.container` |
| Class names | `ObjectStorageClient`, `ObjectStorageRequestOptions`(+ generated `…Converter`), `ObjectStorageClientOptionsTest` |
| Directory trees | `src/{main,test}/java/io/github/emadalblueshi/objectstorage/**` |
| README.adoc:1, 4 | title, CI badge + link `EmadAlblueshi/object-storage-client` |
| src/main/asciidoc/index.adoc:1-3 | title / "object storage client" prose |
| asciidoctor outputDir | `${project.artifactId}` (follows automatically) |
| ci.yml | no literal name (owner checks only) — unaffected |
| GitHub | repository name `EmadAlblueshi/object-storage-client` |

**Proposed coordinates:**
- **groupId: keep `io.github.emadalblueshi`.** The namespace is already verified on Central. Changing it means re-verifying, and gains nothing.
- **artifactId:** `vertx-s3-client`.
- **Root package:** `io.github.emadalblueshi.vertx.s3`, with `…vertx.s3.impl` for internals.
  - Alternative: `io.github.emadalblueshi.s3`, which is shorter but loses the Vert.x signal.
  - Never `io.vertx.*`.
- **JPMS:** a real `module-info.java` named `io.github.emadalblueshi.vertx.s3`, exporting only the API package. Alternatively keep just `Automatic-Module-Name`.
- **Trade-off on the name:** a third-party `vertx-` prefix is common practice in the ecosystem. Just don't brand it as an official Eclipse Vert.x module.
- **Old artifact:** don't publish a relocation POM. The package changes too, so a relocation would only produce compile errors.

---

## Step 3 — Revamp plan

**Rewrite vs refactor (opinion):**
- Signer → **port + fix**: port the existing logic from git history, fix the audited bugs, and add test vectors. See the recorded decision "SigV4 signer" below. This supersedes the earlier "rewrite".
- Client core → **rewrite** on HttpClient.
- Upload streaming → **rewrite**.
- Options and model → **rewrite**: immutable-ish request types, no header-bag inheritance.
- XML → **rewrite** on StAX.
- Errors → **rewrite**.
- Tests → **rewrite**, but keep the MinIO container idea.
- Build → **refactor**.
- CI → **refactor**.
- Docs → **rewrite**.

In effect this is a greenfield rewrite in the new package. Delete the old package rather than porting it.

**On renaming first:** I agree, with one change. Don't mechanically rename the old code; it is all being replaced, so a rename would be wasted churn. Make Phase 1's first commit the new coordinates plus the new empty package skeleton, and delete the old tree in the same PR. There is no published dependent to protect, so renaming before the first new release costs nothing. Rename the GitHub repo in Phase 1 too (GitHub redirects old URLs).

| Phase | Goals | Concrete changes | Risks |
|---|---|---|---|
| **0. Groundwork** (this step) | Rules in place | AGENTS.md | — |
| **1. Rename + skeleton** ⚠️BREAKING | New identity, green build | pom coordinates; delete `objectstorage` tree; new package + `module-info` + docgen-ready `package-info`; Vert.x 5.2.3 pinned; `--release 11`; JUnit 5.14.4 BOM; Testcontainers 2.0.5; codegen **and docgen** processors via `annotationProcessorPaths`; remove web-client and Jackson; `java11` surefire profile; CI: the two JDK jobs only; test TLS certificate + MinIO container; **context-test harness first** (event-loop / worker / virtual-thread verticle fixtures + `assertSameContext` helper). Everything else in build/site/docs stays as is. | Old code can't compile once web-client/Jackson are removed (see Phase 1 steps) |
| **2. Signer + core ops** ⚠️BREAKING | Correct SigV4, idiomatic core | `S3ClientOptions` (endpoint URI, region required, pathStyle, credentials provider, payload strategy) with copy ctor + toJson/fromJson; SigV4 signer **ported** from git history and fixed (sorted/encoded query, RFC3986 path, canonical headers, no options mutation, host:port, session token), unit-tested with AWS SigV4 test-suite vectors; HttpClient transport; context-bound promises; `S3Exception` hierarchy (status, code, requestId, hostId; bodiless + non-XML handling); StAX XML; ops: list/create/head/delete bucket, put(Buffer)/get(Buffer, capped)/getObjectStream/head/delete object, ListObjectsV2, optionally CopyObject and DeleteObjects (dropped for 1.0, owner decision 2026-11-21) | Encoding edge cases; Spaces quirks |
| **3. Presigned URLs** (own phase, right after the core client) | GET/PUT presign | Synchronous `S3Presigner` (standalone via `S3Presigner.create(options)` without `Vertx`, also exposed from the client) returning the URL as a `String`; shared SigV4 signer (query auth, `UNSIGNED-PAYLOAD`, cached signing key); separate presigner endpoint; expiry as `long` + `TimeUnit` (plus Java-only `Duration` overloads), positive, whole seconds, ≤ 604800 s; optional extra signed headers; `response-*` overrides; `X-Amz-Security-Token`; `Clock` only as an impl test hook; all signatures codegen-legal (see "Phase 3 — presigner API"); unit tests on AWS published examples; integration via plain HTTP client against Silo (including a non-default port). Presigned POST is out of scope. | Host/port mismatch, clock skew |
| **4. Streaming uploads** | Backpressure-correct uploads | `putObject` from a `ReadStream<Buffer>` and from a file (AsyncFile): pause-before-async, payload hashing per the payload-signing policy, single PUT for small/empty bodies, multipart **internally and only when required** (part size internal, no public option), reusing the public multipart operations of step 3.6 (`impl.MultipartRequests`, the same create, complete and abort) plus an internal `uploadPart`, **AbortMultipartUpload on every failure**, file close on all paths. (`getObjectStream` moved to Phase 2 step 6.) | Hidden backpressure bugs → test empty, exact-multiple, 1-byte-over, slow-consumer, foreign-context stream |
| **5. Hardening** (lean) | Production-ready | ~~Closing the client aborts in-flight internal multipart uploads~~ (done in Phase 4, owner decision 2026-11-22); log-redaction audit. The external backend profile stays local (the owner runs it); a CI job only if the owner asks. No retry framework and no per-operation timeout settings (non-goals). | Internal API drift on Vert.x bumps |
| **6. Docs + release** | First release `vertx-s3-client` | README rewrite (Spaces + MinIO config, context guarantees), docgen manual (`src/main/asciidoc` + `examples`) rewritten for the new API, javadoc, the GitHub releases as release notes, Central release `1.0.0-RC.1`, then `1.0.0`, as decided by the "1.0.0 release gates" section; see the Phase 6 release checklist below | — |

---

## Recorded decisions (2026-11-20) — supersede the questions below
1. Coordinates: `io.github.emadalblueshi:vertx-s3-client`, package/module `io.github.emadalblueshi.vertx.s3`.
2. Java: main **and test** code compile with `--release 11` (no `testRelease`). The JDK 21 CI job runs the full suite including `@Tag("virtual-threads")`. A `java11` profile auto-activates on JDK 11 and only excludes that tag.
3. `ContextInternal`/`PromiseInternal`/close hooks are allowed only in `impl` packages. Vert.x is pinned, and internal usage is re-verified on every upgrade.
4. **Payload signing (revised 2026-11-20, Option A; originally configurable via `S3PayloadSigning`):** not configurable, the endpoint scheme decides. HTTPS: `UNSIGNED-PAYLOAD` for every request. HTTP: always signed with SHA-256; buffers above a fixed internal 256 KiB threshold are hashed via `executeBlocking`, and upload parts incrementally. Both halves are tested against Silo.
5. Single Maven module.
6. JDK StAX replaces Jackson XML. The parser is hardened and writes are escaped.
7. `HttpClient` directly. `vertx-core` is the only runtime dependency.
8. Keep `@DataObject` plus generated JSON converters for options.

### Recorded decisions (2026-11-20, continued)
9. **SigV4 signer: port, don't rewrite.** Port the existing signing logic from git history (`src/main/java/io/github/emadalblueshi/objectstorage/client/s3/impl/S3SignatureV4.java` and `HashUtil.java` at the commit "Merge pull request #41 from EmadAlblueshi/maven-central") into the new `impl` package. Then:
   - Fix the four audited bugs: canonical query sorting; key (path) encoding; no mutation of request options/headers; Host signed with the port when it's non-default.
   - Add tests against the AWS SigV4 test vectors.
   - Build presigning on top of the same signer.
   - Also fixed in the port (audit §5/C6, accepted):
     - canonical headers (de-duplicate names, join multi-values, collapse whitespace);
     - a fast hex encoder instead of per-byte `String.format`;
     - no per-call `MessageDigest`/`Mac` provider lookup. `Mac` and `MessageDigest` are **not thread-safe**: use per-thread instances (e.g. a `ThreadLocal` of prototypes) or `clone()` a prototype per use, and never share one instance.
10. **Presigned URLs: an own phase, Phase 3, right after the core client.** Streaming moves to Phase 4.
    - Synchronous API returning the URL as a `String` (pure computation, no `Future`; `URI` dropped by audit A4). Usable standalone via `S3Presigner.create(options)` without a `Vertx` instance, and also exposed from the client.
    - One shared SigV4 signer for requests and presigning (query-string auth, `UNSIGNED-PAYLOAD`). The derived signing key is cached per (date, region, service), keyed by credentials too so rotation is safe. The cache holds **only the current entry**, so rotated-out secrets aren't kept in memory.
    - The presigner endpoint is configurable separately from the client endpoint (public host vs internal Kubernetes address). Host is signed with the port when it's non-default.
    - GET and PUT. Expiry is validated (see "Phase 3 — presigner API"). Optional extra signed headers (e.g. `Content-Type`); by default only `host` is signed. `response-*` overrides, `X-Amz-Security-Token` support, and RFC 3986 key encoding with `/` preserved. *(Extra signed headers and `response-*` overrides deferred to 1.x by D3, 2026-11-21.)*
    - A `java.time.Clock` only as an impl test hook (audit A4). Unit tests against the AWS SigV4 published examples. Integration tests download and upload via presigned URLs against Silo with a plain HTTP client.
    - Presigned POST (browser form policy) is out of scope for now.
    - ~~*Consequence:* presigning needs credentials synchronously, so the credentials abstraction must expose the current credentials without a `Future`.~~ **Superseded (2026-11-21, audit A3):** credentials are static (`S3ClientOptions.setCredentials`, fully JSON) and there is no credentials provider. The presigner signs with the static credentials of its options.

### Phase 3 — presigner API (owner decision, 2026-11-21, audit A4 as revised)
Recorded before Phase 3 starts, so the presigner is codegen-legal and idiomatic from the first
commit. `S3Presigner` is `@VertxGen` (`PackagePolicyTest` requires it of every API interface):

```java
@VertxGen
public interface S3Presigner {

  // S3ClientOptions (D1); the client accessor is S3Client.presigner() (D2)
  static S3Presigner create(S3ClientOptions options);

  String presignGet(String bucket, String key, long expiry, TimeUnit unit);
  String presignPut(String bucket, String key, long expiry, TimeUnit unit);

  @GenIgnore(GenIgnore.PERMITTED_TYPE)
  String presignGet(String bucket, String key, Duration expiry);
  @GenIgnore(GenIgnore.PERMITTED_TYPE)
  String presignPut(String bucket, String key, Duration expiry);
}
```
- **Return:** the URL as a `String` (no `URI`: codegen rejects it).
- **Expiry:** an amount and a `TimeUnit`, amount first as in Vert.x's own API
  (`Future.timeout(long delay, TimeUnit unit)`, `Vertx.timer(long delay, TimeUnit unit)`).
  Java callers can also pass a `Duration` through the `@GenIgnore(GenIgnore.PERMITTED_TYPE)`
  overloads, which other languages don't see (as `MultiMap`'s Java-only methods in Vert.x core).
- **Validation, both forms:** the expiry must be positive, a whole number of seconds
  (`X-Amz-Expires` is in seconds; nothing is rounded silently), and at most 7 days (604800 s).
  Presigning is synchronous, so invalid arguments (expiry, bucket, key) throw
  `IllegalArgumentException`, and a `null` argument throws `NullPointerException`.
- **Time:** the system UTC clock. A `Clock` is only an impl test hook (a package-private
  constructor), for the AWS published presign examples.
- **Verified by compiling** (2026-11-21, a probe interface in the API package with the real
  codegen processor): these signatures are legal, `TimeUnit` is accepted in either parameter
  order, and a `Duration` parameter without `@GenIgnore(GenIgnore.PERMITTED_TYPE)` is rejected
  ("type java.time.Duration is not legal for use for a parameter").
- Extra signed headers and `response-*` overrides need more parameters. They come as a
  codegen-legal data object overload, deferred to 1.x (D3 below). Every other public signature
  stays codegen-legal as well (no `URI`, `Instant`, `Clock`, `Duration`).

### Phase 3 — design decisions and steps (owner decisions, 2026-11-21)
- **D1, options:** the presigner reuses `S3ClientOptions` (endpoint, region, path-style, static
  credentials). One new optional field, `publicEndpoint`, is the endpoint presigned URLs point to
  (e.g. the client talks to an in-cluster address, the URLs point to the public Spaces host); it
  defaults to `endpoint` and is validated like it. The presigner ignores the transport settings.
- **D2, factory and accessor:** `S3Presigner.create(S3ClientOptions)` needs no `Vertx`, validates
  like `S3Client.create` and throws `IllegalArgumentException`. `S3Client.presigner()` is a
  `@CacheReturn` accessor, built once from the client's options, sharing the client's signer, and
  still usable after `close()`. `impl.S3PresignerImpl` joins the public-impl allowlist, for the
  same reason as `S3ClientImpl`.
- **D3, deferred to 1.x** (partly reversed by D5 in step 3.5, 2026-11-22): extra signed headers (e.g. `Content-Type`) and `response-*` overrides
  (e.g. `response-content-disposition`). If added, they come as a codegen-legal
  `S3PresignOptions` data object and overloads of the `TimeUnit` methods, which breaks nothing.
  Until then, a presigned PUT accepts any `Content-Type` the uploader sends (unsigned headers are
  allowed), and S3 stores it.
- **D4:** session tokens are covered by unit tests only; no STS setup against Silo.
- **Steps** (each diff first, verified, committed by the owner):
  1. Signer: query-string `presign` in `S3SignatureV4`, sharing the canonical request, string to
     sign and signing-key cache with `sign`. Unit tests against the AWS published presign example
     and the S3 rules it doesn't exercise. No public API.
  2. Public API: `publicEndpoint`, `S3Presigner` (`@VertxGen`) with `S3PresignerImpl`,
     `S3Client.presigner()`, expiry, bucket and key validation, unit tests.
  3. Integration suite (Silo, Silo-TLS, External) with a plain HTTP client: PUT then GET round
     trip, expired URL (signed in the past through the `Clock` hook, no waiting), tampered URLs,
     special-character and Arabic keys, `publicEndpoint`, HTTPS, non-default port.
  4. Manual "Presigned URLs" section and examples; `AGENTS.md` and plan updates.

### Phase 3 — status
Complete (2026-11-22): signer presigning, the public API (`S3Presigner`, `S3Client.presigner()`,
`publicEndpoint`), the integration suites against Silo, Silo-TLS and External, and the manual's
"Presigned URLs" section. The External presign suite awaits the owner's local run (release gate 7).
Reopened for step 3.5 (D5); step 3.5 complete (2026-11-22). Step 3.6 (multipart uploads)
complete (2026-11-22).

### Phase 3 — step 3.5: presign options (owner decision D5, 2026-11-22)
D3 is partly reversed: a trimmed set of options with clear value and broad S3-compatible
support.
- **Two data objects**, so invalid combinations don't compile. Setter names are the familiar
  header names, without a `response` prefix:
  - `S3PresignPutOptions`: `contentType`, `contentMd5` (D6 adds `contentLength`, 2026-11-23).
    Signed headers the uploader must send exactly (a wrong or missing value is rejected; S3 also
    checks the body against `Content-MD5`).
  - `S3PresignGetOptions`: `contentType`, `contentDisposition`, `cacheControl`. Signed
    `response-*` query parameters that override the download's response headers.
    `contentDisposition` is the raw header value (printable US-ASCII); the static helpers
    `attachment(filename)` and `inline(filename)` encode any file name (RFC 6266/8187, with an
    ASCII fallback).
- **Overloads** for the `TimeUnit` and Java-only `Duration` forms, with `@Nullable` options
  (`null` means none, consistent with `putObject`), return an `S3PresignedRequest` data object:
  `url`, `method`, and the `headers` to send. Its `toJson()` can be returned to an app as is; its
  `toString()` never includes the URL. The `String` methods stay for the simple case. Verified by
  compiling a probe with the real codegen processor: overloads with a data-object return next to
  the `String` methods, `@Nullable` options, a `Map<String, String>` property and static helpers
  are all legal.
- **Validation** at presign time (`IllegalArgumentException`): values are non-empty printable
  US-ASCII; `contentMd5` is the canonical padded base64 of exactly 16 bytes.
- **Deferred** (non-breaking to add in 1.x): `x-amz-checksum-*`, `If-None-Match`, signed user
  metadata, `Cache-Control`/`Content-Disposition` on PUT, GET `Content-Encoding`/
  `Content-Language`/`Expires`, presigned DELETE/HEAD, multipart presigning (moved into scope by
  step 3.6).
- **Steps** (each diff first, verified, committed by the owner):
  1. (3.5b) API, implementation and unit tests, with this decision recorded in the scope
     section, `AGENTS.md` and the plan.
  Steps 2 and 3 land as one commit (owner decision, 2026-11-22).
  2. (3.5c) Integration tests in the presign suite (Silo, Silo-TLS, External): a wrong or missing
     signed `Content-Type` and `Content-MD5` are rejected, a body that doesn't match its
     `Content-MD5` is rejected, and GET overrides appear in the response headers, including a
     non-ASCII file name. The external suite asserts the same, so gate 7 checks Spaces.
  3. (3.5d) Manual and README: options, `S3PresignedRequest`, and the rules (a PUT can't enforce
     a maximum size, so verify with `headObject`, while `Content-MD5` pins the exact bytes; unique
     backend-chosen keys instead of overwrite protection; `no-store` and the storage endpoint, not
     a CDN-proxied domain, for private documents; send bytes with the exact `Content-Type`, e.g.
     Dart's `http` adds `; charset=...` to string bodies; CORS must allow the signed headers).

### Presign options — step 4d: signed Content-Length (owner decision D6, 2026-11-23)
Extends D5 and step 3.6. Details (why, signing order, validation, backend probe): "Presigned
Content-Length (owner decision, 2026-11-23, step 4d)" below.
- `S3PresignPutOptions` and `S3PresignUploadPartOptions` get `@Nullable Long getContentLength()` /
  `setContentLength(@Nullable Long)`; `null` means not signed. The boxed form, because codegen
  rejects a primitive `long` setter next to a nullable getter.
- A signed `Content-Length` pins the exact size the backend approved: 0 to 5 GiB for a `PUT` and
  for a part. The uploader sends a real `Content-Length` header, never a chunked body. The server
  enforces the 5 MiB minimum of non-last parts on completion (`EntityTooSmall`).
- It supersedes D5's rule that a presigned `PUT` can't enforce a maximum size; verifying the
  object with `headObject` after the upload stays.
- One step (4d), one commit: API, implementation, the presign and multipart suites on every
  backend, docs.

### Correction (2026-11-20): build tooling policy
- **Keep docgen. Do not remove it.** The revamp is about the API. Build tooling changes only where a recorded decision requires it: removing web-client and Jackson, the Testcontainers/JUnit versions, `--release 11`, and the processor wiring for codegen and docgen.
- The rest of the existing build, site and doc setup stays as it is: docgen, the asciidoctor site, javadoc, the source and test jars, Central publishing and the gpg profile. This **replaces** the earlier suggestions to drop processor-plugin output, docgen, asciidoctor or the test-jar, to add enforcer/spotless, and to rework CI beyond the two JDK jobs (setup-java v4, caching, permissions, tag pattern, job names). Those suggestions are withdrawn unless you request them. After `1.0.0-RC.1` the owner requested some of the CI ones, and more (owner decision, 2026-12-03): `actions/checkout@v7` and `actions/setup-java@v6` in every workflow, releases from `v*` tags only, with a check that the tag matches the pom's version, job names without "OSSRH", and a manually dispatched "Release dry run" workflow. The other CI suggestions (caching, a `permissions` block in `ci.yml`) stay withdrawn.

### Phase 1 — steps (each one is reviewed, verified with `mvn verify`, and committed by the owner)
Steps 1 and 2 land as **one change**. Once web-client and Jackson are removed the old package can't compile, and on Vert.x 5.2.3 the old multipart tests hang anyway (see the test plan below).

1. Build: new coordinates, Vert.x 5.2.3, junit-bom 5.14.4 before `vertx-dependencies`, Testcontainers 2.0.5, `--release 11`, codegen + docgen via `annotationProcessorPaths`, remove web-client and Jackson, `java11` surefire profile.
2. Package skeleton `io.github.emadalblueshi.vertx.s3` (+ `module-info`, + docgen-ready `package-info`). The old package is deleted in the same change.
3. CI: two jobs (JDK 21 full suite, JDK 11 without the `virtual-threads` tag).
4. Test certificate + MinIO Testcontainers setup.
5. Context-test harness (event-loop, worker, virtual-thread verticles) before any client code.

### Test backend and test plan (recorded 2026-11-20)
- **Backend: Silo** (`docker.io/pgsty/silo:RELEASE.2026-09-03T13-18-01Z`), a maintained MinIO fork with the same S3 API, `MINIO_*` env vars and `/minio/health` routes. Upstream MinIO community edition is in maintenance mode and no longer publishes images. The tag is always an exact release (never `latest`) and only changes with the owner's approval.
- **Old multipart path:** it hangs on Vert.x 5.2.3 (`testPutObjectAsStream` and `testPutObjectFileAsStream` time out, then `testGetObjectUpload` fails with NoSuchKey) but passes on 5.0.4. The old tests are removed with the old package. The new streaming tests (Phase 4) must cover the same scenarios: stream upload, file upload, an exact multiple of 5 MiB, an empty stream, and pause/backpressure. Test data is generated at runtime (random bytes of exact sizes: 0, 1 byte, 5 MiB, n × 5 MiB, 5 MiB + 1). No committed binary fixtures.
- **Step 4:** carry the Silo container over into the new test package, updating the tag to `RELEASE.2026-11-12T00-00-00Z` (approved by the owner). Make the integration tests backend-agnostic, with one abstraction for container, endpoint and credentials, so more backends can be added later.
- **Region enforcement (step 4, verified 2026-11-20):** Silo is configured with `MINIO_SITE_REGION=test-west-1`, which makes the server enforce the region. Verified manually with `curl --aws-sigv4` against `RELEASE.2026-11-12T00-00-00Z`:
  - A bucket-level request (ListObjects) signed for `us-east-1` is rejected with 400 `AuthorizationHeaderMalformed` ("the region is wrong; expecting 'test-west-1'").
  - ListBuckets and GetBucketLocation accept any region, by S3 design.
  - `MINIO_REGION` is a legacy alias that behaves the same.
  - `MINIO_REGION_NAME` does **not** set the region; it is accepted silently.
- **Deferred to Phase 2 (needs the signer):** an automated smoke test proving that a request signed for a different region is rejected. Use a bucket-level operation (e.g. ListObjects or HeadBucket on a bucket created with the correct region), not ListBuckets or GetBucketLocation. Assert 400 `AuthorizationHeaderMalformed`, plus success for the same request signed for `test-west-1`.
- **Silo is the only container backend** (owner decision, 2026-11-20). Besides it, step 7 adds one opt-in, generic external backend profile driven by environment variables. Credentials are never committed. *(Ceph RGW became an opt-in second container backend on 2026-11-22; see "Ceph RGW test backend".)*

### Phase 1 — additional concrete items
- **Testcontainers 2.0.5** (the latest stable release; the owner already upgraded it in "Upgrade Testcontainers to fix Docker 29 compatibility"). The existing suite passes against Docker 29 with plain `mvn test`. Java 8 bytecode, so it works on the JDK 11 job.
- **JUnit:** import `junit-bom` **5.14.4** in `dependencyManagement` *before* `vertx-dependencies`. The Vert.x 5.2.3 BOM manages JUnit Jupiter 6.0.0, which is Java 17 bytecode and would break the JDK 11 job. vertx-junit5 5.2.3 (Java 11 bytecode) is built against JUnit 5.14.0.
- **Pin Vert.x** to an exact version (5.2.3). The only runtime dependency is `vertx-core`. Remove `vertx-web-client` and Jackson (databind, dataformat-xml, jsr310). **Keep docgen**: `vertx-docgen-processor`/`-api` at the BOM-managed 0.9.9.
- **Compiler:** `maven.compiler.release=11` for main and test. Codegen and docgen processors run via `annotationProcessorPaths`, replacing maven-processor-plugin. The processors are listed explicitly, because the docgen processor jar has no `META-INF/services` entry.
- **Surefire:** a `java11` profile (`<activation><jdk>11</jdk></activation>`) sets `excludedGroups=virtual-threads`, and nothing else.
- **CI:** two jobs. JDK 21 runs `mvn -B verify` (full suite). JDK 11 runs `mvn -B verify` (the profile excludes the VT tag). No `-Dapi.version` anywhere. The Deploy/Release jobs and other CI settings stay as they are.
- **TLS test fixture:** a committed self-signed certificate and key under `src/test/resources`, named as test-only (e.g. `test-only-minio-selfsigned.{crt,key}`), with a long expiry (~100 years) and SANs `localhost` and `127.0.0.1`. It's mounted into the Silo container for the HTTPS half of the payload-signing matrix.
- The context-test harness (event-loop, worker and virtual-thread verticle fixtures plus an `assertSameContext` helper) is built first, with the VT fixture tagged `virtual-threads`.

### Phase 1 — status
Complete (2026-11-20): rename + skeleton, CI, Silo test backend with TLS, context-test harness.

### Phase 2 — steps (recorded 2026-11-20; each step is reviewed, verified with `mvn verify`, and committed by the owner)
Order rationale: options come before the transport, which consumes them (endpoint, addressing style, TLS, timeouts, payload policy), so no throw-away internal config types are needed. XML is split out of the transport because it is pure code with unit tests only. Every public method gets context-harness coverage for all four caller kinds. Each operation group (steps 4–9) adds docgen `Examples` snippets and an `index.adoc` section.

| # | Step | Contents | Tests |
|---|---|---|---|
| 1 | SigV4 signer (`impl`, package-private) | Port `S3SignatureV4`/`HashUtil` from git history with all audited fixes (decision 9); injectable `Clock`; the payload hash is an input. | Vendored AWS SigV4 suite (botocore copy, Apache-2.0, with LICENSE and NOTICE); S3 unit tests; Silo: the deferred wrong-region test, special-character keys, unsorted multi-parameter query. Plus `PackagePolicyTest` for the package layout rules. |
| 2 | Options and credentials (public, `@DataObject` + codegen) | `S3ClientOptions` (endpoint URI, required region, path-style vs virtual-hosted, credentials, payload-signing policy + `executeBlocking` threshold, timeouts, `HttpClientOptions` passthrough); `S3Credentials` (access key, secret, session token); a synchronous credentials-provider interface; copy constructors, `toJson`/`fromJson`. | Defaults, copy semantics, JSON round trip, secret redaction, validation. |
| 3 | XML (`impl`) | Hardened StAX reader (DTDs and external entities off), escaping writer, the S3 `Error` document parser. Operation model parsers land with their operations. | Escaping, XXE and entity-expansion rejection, error variants (AWS, MinIO, Spaces), unknown elements ignored. |
| 4 | Transport, errors, client lifecycle | `S3Client.create`/`close()` on `HttpClientAgent`; the single impl context helper (the only `ContextInternal` user): context-bound promises and the close hook; request building; payload-signing policy; `Content-Length` always set; `S3Exception` hierarchy (bodiless and non-XML errors, 301 region redirects); ListBuckets as the first operation; the **rule-3 guard test** in `PackagePolicyTest`. | Error mapping against a local Vert.x `HttpServer` stub; ListBuckets against Silo; harness for `close()` and ListBuckets. |
| 5 | Bucket ops | createBucket (with `LocationConstraint`), headBucket, deleteBucket. Bucket-name validation, including dotted names with virtual-hosted style over TLS. `User-Agent: vertx-s3-client/<version>` on every request (version from build metadata). | NoSuchBucket, BucketAlreadyOwnedByYou, BucketNotEmpty; name validation; User-Agent; harness. |
| 6 | Object ops | putObject(Buffer) (`Content-Length` always set; content type, user metadata), getObject → Buffer (small objects only, size-capped), **getObjectStream** (issue #36; Range supported), headObject, deleteObject. See "Step 6 requirements" below. The commit says "Closes #36". | Payload signing over HTTP (signed, inline and via `executeBlocking`) and HTTPS (unsigned); the cap (with and without `Content-Length`); getObjectStream backpressure, ranges, errors before the body; special-character keys; runtime-generated data; harness, including `assertReadStreamOnCallerContext`. |
| 7 | External backend profile (opt-in) | A generic `ExternalBackend` behind `S3TestBackend`, enabled only when `S3_ENDPOINT`, `S3_REGION`, `S3_ACCESS_KEY` and `S3_SECRET_KEY` are all set (otherwise skipped, never failed). No provider names, nothing secret in the repo, no CI job: the owner runs it locally. The bucket and object suites become abstract bases with Silo, Silo-TLS and External subclasses. Every created resource has a unique `vertx-s3-it-` name and is deleted in cleanup even on failure. One bucket create/head/delete test; all object tests share one bucket. | Against the external backend: CreateBucket `LocationConstraint`; `UNSIGNED-PAYLOAD` on bodiless and buffered requests (https endpoint); error mapping (`NoSuchKey`, `NoSuchBucket`, HEAD 404, auth errors); put/get/head/delete round trips; `getObjectStream` with backpressure, Range and cancel; special-character keys including empty/`.`/`..` segments and a leading `/`; the getObject cap. |
| 8 | ListObjectsV2 (issue #32) | Prefix, delimiter, common prefixes, start-after, continuation tokens (the caller pages; no paging helper). `encoding-type=url` with key decoding. | Multi-page listings; special-character keys; harness. |
| 9 | ~~CopyObject + DeleteObjects~~ **Dropped for 1.0** (owner decision, 2026-11-21; can be added in 1.x without breaking anything). CopyObject returns in `1.0.0-RC.2` (owner decision, 2026-12-04) | Copy-source encoding; CopyObject's 200-with-`<Error>`-body case; DeleteObjects with the required `Content-MD5`, quiet mode, per-key errors. | Same pattern; per-key failure reporting. |

### Phase 2 — answers recorded (2026-11-20)
1. `toJson` leaves the secret out; `fromJson` still accepts it (JSON is therefore not a full round trip for credentials).
2. `S3Client.create()` throws `IllegalArgumentException` on invalid options (a synchronous factory; configuration errors fail fast).
3. A rule-3 guard test in `PackagePolicyTest` (scan `src/main` for context-less `Promise.promise()`, `Future.succeededFuture`/`failedFuture` and `Future.all`/`any`/`join`), with an explicit allowlist for the single impl helper that uses `ContextInternal`. It lands in step 4 with that helper. AGENTS.md: "review and the guard test enforce rule 3".
4. Docgen `Examples` snippets and an `index.adoc` section with each operation group (steps 4–9).
5. Name clash with AWS SDK v2 (`S3Client`, `S3Presigner`, `S3Exception`): keep our names. The user docs (Phase 6 README and the docgen manual) note that a file importing both libraries uses fully qualified names.
6. The AWS S3 documentation examples are skipped: the page isn't fetchable by automated clients, and Silo's server-side signature verification is the S3-specific oracle.

### Phase 2 — step 2 decisions and deviations (recorded 2026-11-20)
- **Composition, not inheritance:** `S3ClientOptions` holds `HttpClientOptions` and `PoolOptions` (transport only); the endpoint URI is the single source of scheme, host and port. Vert.x 5.2.3's newer `HttpClientConfig` was not used: it is `@Unstable` and has no JSON support.
- **`pathStyleAccess` defaults to `true`.** This differs from the AWS SDK default (virtual-hosted-style) and is documented as such on `S3ClientOptions`.
- **Deviation from the step 2 plan row: no S3-level timeout options.** Connect and idle timeouts come from the composed `HttpClientOptions`. Per-operation timeout settings are a non-goal (see the scope section).
- **Validation moves to step 4.** `S3Client.create()` validates everything and throws `IllegalArgumentException`: endpoint URI (http/https, host, optional port, no path/query/user info), required region, exactly one credential source, no default host/port/`ssl` set in `httpClientOptions`, and `UNSIGNED` payload signing over `http://`. Step 2 has only setter-level checks.
- **AGENTS.md change scheduled for step 4:** the payload-signing policy line becomes "`UNSIGNED-PAYLOAD` over plain HTTP is rejected by `create()`" (it currently says "failed Future").
- **Secrets:** `toJson()` omits and `toString()` masks the secret key and session token. `S3ClientOptions.toJson()` also strips the `password`/`aliasPassword` entries that Vert.x writes in clear in `HttpClientOptions` JSON (key and trust stores, proxy auth), and inline key material (owner decision, 2026-12-03): key and trust store bytes (`value`) and PEM private keys (`keyValues`).
- **Generated converters:** codegen emits `public class XConverter` with package-private methods even with `publicConverter = false`, as in Vert.x core. `PackagePolicyTest` allows exactly that shape. The javadoc config stays unchanged, so the javadoc jar includes their (empty) pages.

### Phase 2 — findings
- **Backend difference: key segments.** Silo (like MinIO) rejects keys with empty, `.` or `..` segments (`a//b`, `a/./b`, `a/../b`) with `XMinioInvalidObjectName` / `XMinioInvalidResourceName`. They are valid on AWS. That the signer doesn't normalise paths is therefore unit-tested only (`S3SignatureV4Test`), not checked against Silo. Re-check with an external backend (step 7: `dotSegmentKeys` in the external object suite).
- **A client can't be used after its `Vertx` is closed** (step 4). The close hook closes it, but Vert.x can no longer deliver Future callbacks on a closed instance (`RejectedExecutionException: event executor terminated`), and that applies to every Vert.x client. Documented on `S3Client`; tested via the package-private `S3ClientImpl.isClosed()`.
- **Virtual-hosted-style addressing is unit-tested only** (step 4). It needs a DNS endpoint (`bucket.host`), and `create()` rejects IP/localhost endpoints for it. Verify end to end with the step 7 external profile and `S3_PATH_STYLE=false`.
- **`encoding-type=url` encodes keys form-style.** A space comes back as `+` (verified against Silo). In step 8, ListObjectsV2 key decoding must treat `+` as a space.

### Phase 2 — step 4 answers (recorded 2026-11-20)
1. **ListBuckets has no pagination.** Superseded by the scope section: pagination is a non-goal.
2. **Buffered-response cap.** Superseded: the `getObject` size cap moves to step 6 (see "Step 6 requirements").
3. **Bucket-name validation in step 5**, including dotted names with virtual-hosted style over TLS: `a.b.host` doesn't match a `*.host` wildcard certificate.
4. **`User-Agent: vertx-s3-client/<version>` in step 5**, with the version read from build metadata, not hard-coded.

### Phase 2 — step 5 findings and decisions (2026-11-20)
- **CreateBucket location constraint:** the client's region is sent as `LocationConstraint`, except for `us-east-1`, where AWS rejects it. No public option. Silo, which enforces `test-west-1`, accepts it. **Verify against Spaces in step 7.**
- **HeadBucket failures have no S3 error code:** HEAD responses have no body. A missing bucket is an `S3ServiceException` with status 404 and a `null` error code; no code is synthesized. Documented, with an "exists" example in the manual.
- **Bucket-name validation** follows the general S3 rules. AWS-only reserved prefixes and suffixes are left to the server. Legacy names with uppercase letters or underscores (pre-2018 us-east-1 buckets) are rejected. Dotted names are rejected only with virtual-hosted-style access over HTTPS, with a message pointing to `pathStyleAccess = true`; there is no silent fallback to path-style.
- **User-Agent version source:** a Maven-filtered `impl/version.properties` (one filtered resource directory in the pom). The jar manifest was rejected because fat-jar shading replaces or merges it, which would report the application's version. The module descriptor was rejected because it's absent on the class path. The header isn't signed, as in the AWS SDKs, because proxies may rewrite it.

### Phase 2 — step 6 requirements (recorded 2026-11-20)
- **`getObjectStream` (issue #36).** Large objects (e.g. 1 GB) are never buffered in memory.
  - The Future completes when the response headers arrive. An error response fails it with an `S3ServiceException` before any body is streamed.
  - On success it gives a `ReadStream<Buffer>` plus metadata: content length, ETag, content type, last modified, user metadata.
  - The response is paused before the Future completes, so no data is lost before the caller attaches its handlers.
  - Range is supported.
  - Stream handlers run on the caller's context (rule 4). The HTTP request must therefore be issued on the captured context: `HttpClient.request()` called from a non-Vert.x thread would otherwise use a context of its own.
  - Tests: `assertReadStreamOnCallerContext` for all caller kinds, including backpressure, plus ranges, an empty object and an error before the body.
  - The step 6 commit says "Closes #36".
- **Buffered `getObject` cap.**
  - A configurable maximum size with a small default (a few MiB; the value is proposed in step 6).
  - If `Content-Length` exceeds it, fail before reading the body with an `S3ClientException` that points to `getObjectStream`.
  - Without `Content-Length`, abort the response as soon as the limit is crossed, with the same exception.
  - `getObject` is documented as "small objects only".
- **Other buffered bodies (owner answer).** XML results and error bodies have a fixed internal limit, with no option, sized for the largest legitimate response (a full ListObjectsV2 page), e.g. 4 MiB. Error bodies keep only a truncated excerpt.
- **Abandoned streams (owner answer).** An abandoned `getObjectStream` stream must not leak a pooled connection. The returned stream type gets one small cancel method that resets the request and releases the connection. The docs say the stream must be consumed or cancelled. The exact shape is proposed in the step 6 diff.

### Phase 2 — step 7: external backend profile (2026-11-20)
- **PENDING, now gate 7 (owner has no Spaces account yet, 2026-11-20):** Run the external profile against real Spaces before `1.0.0` (the release candidates don't need it), in both addressing styles:
  ```
  export S3_ENDPOINT=https://<region>.digitaloceanspaces.com
  export S3_REGION=<region>
  export S3_ACCESS_KEY=<key>
  read -rs S3_SECRET_KEY && export S3_SECRET_KEY
  mvn test -Dtest='S3Client*ExternalTest' -Dsurefire.failIfNoSpecifiedTests=false
  S3_PATH_STYLE=false mvn test -Dtest='S3Client*ExternalTest' -Dsurefire.failIfNoSpecifiedTests=false
  unset S3_ENDPOINT S3_REGION S3_ACCESS_KEY S3_SECRET_KEY
  ```
  Unverified until then: LocationConstraint, UNSIGNED-PAYLOAD on Spaces, virtual-hosted addressing, dot-segment and leading-slash key behavior.
- **External backend target:** the external profile will run against DigitalOcean Spaces, which is built on Ceph RGW. That covers Ceph-specific behaviour, so no Ceph or SeaweedFS container is planned. *(Superseded on 2026-11-22: Ceph RGW became an opt-in container backend; see "Ceph RGW test backend".)*
- **Running it:** set `S3_ENDPOINT`, `S3_REGION`, `S3_ACCESS_KEY` and `S3_SECRET_KEY`, then `mvn test -Dtest='S3Client*ExternalTest' -Dsurefire.failIfNoSpecifiedTests=false`. Optional, test-only `S3_PATH_STYLE=false` runs the same suites with virtual-hosted-style addressing (owner decision; the default stays path-style). No Docker is needed: the external suites don't start containers. A full `mvn verify` with the variables set runs them too.
- **What the external suites expect:** AWS semantics. Keys with empty, `.` or `..` segments round-trip, and `/x` and `x` are distinct objects. A backend that behaves otherwise fails exactly those tests, naming the server's error. That is how differences are reported.
- **New finding: Silo strips a leading `/` from keys** (verified): `/x` and `x` are the same object. On AWS they are distinct. The Silo subclasses expect this (`stripsLeadingSlash`).
- **Plumbing verified against a stand-in:** the external suites were run against a separately started Silo container (pinned tag) through the four variables. Everything passed except the 8 AWS-semantics key tests, which reported Silo's behaviour. No `vertx-s3-it-` bucket was left, although tests failed. A partial configuration reports all 19 external tests as skipped. The secret appeared in no log or report.
- **Virtual-hosted-style addressing** is covered by running the profile with `S3_PATH_STYLE=false`. It can't be checked against the local stand-in, because `create()` rejects IP and localhost endpoints for virtual-hosted style; only the configuration parsing is unit-tested (`ExternalBackendTest`).

### Phase 2 — step 6 decisions and findings (2026-11-20)
- **Public API added:**
  - `putObject(bucket, key, Buffer[, S3PutObjectOptions])` returns the ETag (`Future<String>`).
  - `getObject(bucket, key)` returns `Future<Buffer>`, capped.
  - `getObjectStream(bucket, key[, range])` returns `Future<S3ObjectStream>`.
  - `headObject` returns `Future<S3ObjectMetadata>`.
  - `deleteObject` returns `Future<Void>`.
  - New types: `S3ObjectStream` (a `ReadStream<Buffer>` with `metadata()` and `cancel()`), `S3ObjectMetadata` and `S3PutObjectOptions` (content type and user metadata only).
  - New option: `S3ClientOptions.maxBufferedObjectSize`, default 4 MiB.
- **Range** is a single HTTP `bytes=` value (`bytes=0-99`, `bytes=100-`, `bytes=-100`), validated before I/O. No range type.
- **ETags** are returned exactly as sent, including their quotes. `getEtag()` is the generated name.
- **Non-ASCII metadata values are rejected, not RFC 2047-encoded** (owner decision). The javadoc and manual tell callers to URL-encode such values themselves, or to keep them in the key or their own database.
- **No `Content-Range` exposure** on ranged streams for now (owner decision); `headObject` gives the total size.
- **`cancel()`** uses Vert.x 5's `HttpClientRequest.cancel()` (it closes an HTTP/1.1 connection that is in flight), then resumes the response to drain anything already received. The stream's exception handler receives `S3ClientException("The object stream was cancelled")` unless the stream had already ended, so `pipeTo` fails instead of hanging.
- **`collect()` resumes the paused stream**, as `pipeTo` does. Vert.x's default `collect` doesn't resume, so it would hang on a paused stream.
- **Finding:** Vert.x 5.2.3 `HttpClientResponseImpl` drops body chunks while no handler is set, and throws when a handler is set after the end. `ObjectStreamImpl` therefore attaches its own handlers at construction, on the paused response.
- **Finding:** a HEAD response's `Content-Length` (e.g. 10 GiB) must not count against buffering limits. It is pinned by a stub test.
- **Not observable (equivalent mutant):** issuing the request through `Caller.onContext`. `send()` already runs on the caller's context because it is composed on a Future bound to it. `onContext` is kept as an explicit guard.

### Payload signing simplification (owner decision 2026-11-20, Option A)
Done in a separate **BREAKING** commit between steps 5 and 6, which revised decision 4:
- No public setting. `S3PayloadSigning` and `maxInlinePayloadHashSize` are removed.
- HTTPS: `UNSIGNED-PAYLOAD` for every request.
- HTTP: the payload is always signed with SHA-256. Buffers above a fixed internal threshold (256 KiB) are hashed via `executeBlocking`; upload parts are hashed as their chunks arrive.
- The same commit updates AGENTS.md's payload-signing section and decision 4.

### GitHub issues (checked 2026-11-20)
- #31 "Supports list buckets": implemented in step 4 ("Add S3Client lifecycle, transport, error mapping and ListBuckets"). Closed by the step 8 commit message ("Closes #31").
- #32 "Supports list objects": implemented by step 8 (`listObjects`, ListObjectsV2). Closed by the step 8 commit message ("Closes #32").
- #36 "Supports get object as stream": implemented by step 6 ("Add object operations: put, get (capped), getObjectStream, head, delete"), whose commit closed it.

### Phase 2 — step 8: ListObjectsV2 (2026-11-20)
- **API:** one method, `listObjects(bucket, S3ListObjectsOptions)`, which returns one page as `S3ListObjectsResult`. `null` options means none.
  - **Options** (`S3ListObjectsOptions`): `prefix`, `delimiter`, `maxKeys` (1–1000, `null` for the server default), `continuationToken` and `startAfter`. Unset or empty values are not sent.
  - **Result:** `objects` (`S3ListedObject`: key, size, ETag as sent, last modified), `commonPrefixes`, `truncated` and `nextContinuationToken`.
  - No owner, storage class or paging helper: the caller pages with the continuation token.
  - `S3ListedObject` is named so it doesn't clash with AWS SDK v1's `S3ObjectSummary`.
- **Encoding:** every request sends `encoding-type=url`. Keys and prefixes are decoded only when the response says `<EncodingType>url</EncodingType>`: form-style (`+` is a space, `%XX` is UTF-8), via `URLDecoder`. A server that ignores the parameter therefore can't have keys mangled.
- **Finding:** without `encoding-type=url`, Silo returns keys raw, and the special-character tests (Arabic, space, `+`, `%`, `?`, `#`, `&`, quotes) still pass. The encoding is what protects keys containing characters XML 1.0 can't carry (e.g. control characters). Sending it is pinned by the query tests.
- **Truncated without a token fails** (owner decision): `truncated=true` with no `NextContinuationToken` fails with `S3ClientException("ListObjectsV2 response is truncated but has no continuation token")`. Returned as is, a standard `while (truncated)` paging loop would restart from page 1 forever. A stub test pins it.
- **Response limit:** the fixed 4 MiB XML limit (`Transport.execute`). An undecodable key fails with `S3ClientException("Invalid ListObjectsV2 response: …")`.
- **Tests:**
  - Shared suite (Silo HTTP/HTTPS and external):
    - paging across 3 pages (7 keys, `maxKeys` 3);
    - `startAfter`;
    - prefix and delimiter "folders";
    - special-character keys and a special-character folder prefix (including Arabic);
    - listed objects agree with `headObject`;
    - `NoSuchBucket`.
  - The bucket suite's single lifecycle bucket also checks that a new bucket lists empty, so no extra bucket is created.
  - Context harness: success and failure for all four caller kinds.
  - Stub: the exact sorted, encoded query.
  - The external suites were also run against a pinned-tag Silo stand-in: all listing tests passed.

### Deprecation fix (2026-11-20, after step 8)
- **`ContextInternal.addCloseHook(Closeable)` is `@Deprecated` in Vert.x 5.2.3** ("instead use `registerResource(CloseableResource)`"). `ContextSupport.registerResource` now does what `HttpClientBuilderInternal` does for Vert.x's own `HttpClient`: `VertxInternal.registerResource(CloseableResource.of(resource))`. The owner is the current context's close future inside a verticle, otherwise the `Vertx` instance's, the same resolution as before.
- **Explicit `close()` unregisters.** It goes through the returned `ResourceHook`, whose `shutdown()` removes it from the owner and is memoized, so a closed client is no longer referenced by its context until undeploy. A new test checks the owner's `CloseFuture` directly (`remove` reports whether the registration was still there). The existing close-hook tests pass unchanged, and they wouldn't catch a missing unregistration (verified by mutation).
- **`create()` on a closed owner** (the context of an already undeployed verticle) now throws `IllegalStateException`, because `registerResource` returns `null` and nothing could close the client. Vert.x's own `HttpClient` is silently left unregistered in that case. On a closed `Vertx`, creation already fails earlier, in Vert.x's HTTP client constructor (`RejectedExecutionException`).
- **No deprecated APIs in `src/main`, enforced by `NoDeprecatedApiTest`** (no pom change). The test compiles `src/main` plus the generated converters with the JDK's `javac` in a child process (`--release 11 -proc:none -Xlint:deprecation`). It fails on every `[deprecation]`/`[removal]` warning, naming file and line. Verified: it fails on the old `addCloseHook` call and passes after the fix, on JDK 25 and 21; JDK 11 is covered by CI.
- **Alternatives evaluated:**
  - `-Werror` on the main compile: impossible. The docgen processor always warns "Supported source version 'RELEASE_8' … less than -source '11'", and no `-Xlint` switch silences it. With `-Werror`, javac even stops after annotation processing, before reporting the deprecation.
  - A second `maven-compiler-plugin` execution (no processors, its own output and generated-sources directories, `-Xlint:deprecation -Xlint:-module`, `failOnWarning`): works. But the `compile` goal unconditionally re-points the project artifact at its output directory, which logs "Overwriting artifact's file" on every build. Sharing the default generated-sources directory also cleared default-compile's converters.
  - The in-process compiler API (`javax.tools`) in a test: the tests run inside the library's module, which doesn't read `java.compiler`; surefire would need extra flags.

### Vert.x idiom audit (2026-11-21)
- The report, the owner's decisions and the order of the changes are in
  [`VERTX_IDIOM_AUDIT.md`](VERTX_IDIOM_AUDIT.md). It is gate 2.
- Applied as separate commits, each reviewed diff first: A1 + A2 (codegen annotations,
  exceptions), A3 + A6 (static JSON credentials only, `userMetadata`), A5 (manual), A4 (Phase 3
  presigner signatures).
- Step 9 (CopyObject, DeleteObjects) is dropped for 1.0 (owner decision, 2026-11-21). CopyObject
  returns in `1.0.0-RC.2` (owner decision, 2026-12-04).
- **A3 + A6 applied:** `S3CredentialsProvider` and the `credentialsProvider` option are gone;
  `metadata` is `userMetadata` in `S3ObjectMetadata` and `S3PutObjectOptions` (still
  `Map<String, String>`), and `S3PutObjectOptions.putUserMetadata(name, value)` adds or replaces
  one entry, matching names case-insensitively. Codegen doesn't treat it as a JSON adder: the
  generated converter reads and writes only the `userMetadata` map, so no `@GenIgnore` is needed.
- **A5 applied:** the manual has a Maven/Gradle dependency block, with coordinates and version
  filled in by docgen from `-Amaven.groupId/artifactId/version` (as in the official manuals; javac
  warns that no processor claims these options, because docgen reads them without declaring them;
  the warning is expected, owner decision 2026-11-21).
  The AWS SDK section is a NOTE. The file example opens the file first. The HTTP example sets
  `Content-Length`, uses `send`, and cancels on the response's close handler and on a failed
  `send`. Correction to the audit: `send` alone doesn't notice a disconnect (see the report). A
  stub test proves the pattern. The Mutiny cancellation behaviour is a NOTE. The WARNING banner
  stayed until `1.0.0-RC.1` (removed with gate 3).
- **A4 recorded** in "Phase 3 — presigner API": `String` URLs, `long` + `TimeUnit` expiry plus
  Java-only `Duration` overloads (owner revision of "`long` seconds"), `Clock` only as an impl
  test hook, codegen-legal signatures verified by compiling. This completes the audit's changes
  (gate 2).

### Phase 3 — step 3.5 findings (2026-11-22)
- **Missing signed header:** Silo (like MinIO) answers 400 `AccessDenied` ("There were headers
  present in the request which were not signed"); AWS is expected to answer 403
  `SignatureDoesNotMatch`. The presign suite makes it an explicit expectation per backend; the
  External subclass keeps the AWS default, so gate 7 checks it against Spaces.
- **Confirmed on Silo (HTTP and HTTPS):** a wrong signed header value (including an added
  `; charset=utf-8`) is 403 `SignatureDoesNotMatch`; the signed `Content-MD5` with other bytes is
  400 `BadDigest`; GET overrides, including an RFC 8187 `filename*`, come back exactly.

### Phase 3 — step 3.6: presigned multipart uploads (owner decision, 2026-11-22)
Scope change: the public multipart API and multipart presigning move into scope, for large files
(hundreds of MB to GB) uploaded directly by browser and mobile clients with resumable, parallel
part uploads. Design decisions (owner, 2026-11-22):
- `S3Client`: `createMultipartUpload(bucket, key, @Nullable S3PutObjectOptions)` returns the
  upload id (the object's content type and user metadata are set here, validated like
  `putObject`); `completeMultipartUpload(bucket, key, uploadId, List<S3CompletedPart>)` returns
  the ETag; `abortMultipartUpload(bucket, key, uploadId)`; `listParts(bucket, key, uploadId)`
  returns every part in one call (pages of 1,000, at most 10); `listMultipartUploads(bucket,
  @Nullable prefix)` returns every open upload (key, upload id, initiated) in one call (pages of
  1,000, at most 100), with the same guards as ListObjectsV2 (a truncated page must advance its
  markers). Data objects: `S3CompletedPart`, `S3UploadedPart`, `S3MultipartUpload`.
- `completeMultipartUpload` sorts the parts by number; duplicates, numbers outside 1 to 10,000,
  more than 10,000 parts and missing ETags fail before any I/O. S3's part-size rules (5 MiB to
  5 GiB, except the last) are documented, not enforced: the server checks them on completion.
  The `200` response with an `<Error>` body becomes an `S3ServiceException` with status 200.
- Abort passes S3's `404 NoSuchUpload` through; the docs tell cleanup jobs to treat it as done.
- `S3Presigner.presignUploadPart(bucket, key, uploadId, partNumber, expiry, unit)` plus the
  Java-only `Duration` overload, and overloads with `S3PresignUploadPartOptions`
  (`contentMd5`; D6 adds `contentLength`, 2026-11-23) returning `S3PresignedRequest`, as in
  step 3.5.
- Phase 4's internal multipart reuses these operations.
- **Steps** (each diff first, verified, committed by the owner):
  1. (3.6a) This decision in the scope section, `AGENTS.md` and the plan; the five client
     operations; unit, stub and context tests.
  2. (3.6b) `presignUploadPart`, its options, unit tests.
  3. (3.6c) The multipart integration suite (Silo, Silo-TLS, External) and the manual and README:
     presigned part round trip, parallel parts, resume via `listParts`, abort, a wrong ETag, part
     order, `EntityTooSmall`, per-part `Content-MD5`, and an orphaned upload found by
     `listMultipartUploads` and aborted.

### Phase 4 — streaming uploads (owner decisions, 2026-11-22)
- **API:** `putObject(bucket, key, ReadStream<Buffer>[, S3PutObjectOptions])` and
  `putFile(bucket, key, filename[, S3PutObjectOptions])`, returning the ETag; no new options.
  Codegen accepted both forms (probe, 2026-11-22).
- **Pipeline (`impl.StreamingUpload`):** the source is paused before any async step; a stream
  that ends within the first part is one PutObject; otherwise a multipart upload through the
  step 3.6 operations plus an internal `uploadPart`. Fixed 8 MiB parts for streams, one uploading
  while the next fills (at most about 16 MiB buffered per upload); a full part is shipped only
  when the next byte arrives, so no empty last part. Streams over 10,000 parts (78 GiB) fail with
  an `S3ClientException`. Over plain HTTP, parts are hashed incrementally as they arrive.
- **Files (`impl.FileUpload`, owner decision 2026-11-22, replacing a first draft that buffered
  two parts, up to about 1 GiB for the largest files):** a file's part is a byte range of known
  length, so it is streamed from its own `AsyncFile` handle into the request with an exact
  `Content-Length`; memory stays at a few chunks per part whatever the file size. Two parts are in
  flight. The part size is the smallest multiple of 8 MiB that fits 10,000 parts (8 MiB up to
  78 GiB, 528 MiB at S3's 5 TiB limit). The transport pipes the range itself: Vert.x's
  `HttpClientRequest.send(ReadStream)` pipes with `endOnFailure`, which would end the request
  short of its `Content-Length` on a read failure. A read failure or a short range (the file
  shrank) resets the request; a file changed in place without a length change isn't detected.
  HTTPS sends `UNSIGNED-PAYLOAD`; plain HTTP (development) reads each range twice to hash it
  first. On failure or client close the requests in flight are reset, then the upload is aborted
  once they settle; every handle is closed.
- **Failures** abort the multipart upload and fail with the original cause (a failed abort
  attached as suppressed). **Closing the client aborts streamed uploads in progress**, moved here
  from Phase 5. `S3ServiceException` now keeps suppressed exceptions (still no stack trace), so a
  failed abort isn't lost when the server reported the original failure.
- **Steps** (each diff first, verified, committed by the owner): (4a) the pipeline,
  `putObject(ReadStream)`, abort on close, stub, fake-stream and context tests; (4b) `putFile`
  (open first, close always, part size from the file size); (4c) integration in the shared
  suites (every backend) and the docs, including the memory note (about 16 MiB per concurrent
  `putObject(ReadStream)` upload; `putFile` only a few chunks). All three are done; the
  integration tests use 5 MiB parts (S3's minimum) through the package-private hooks, so they stay
  small on a real account (about 50 MiB per run).

### Presigned Content-Length (owner decision, 2026-11-23, step 4d)
- **Why:** without it, a presigned `PUT` accepted any size up to 5 GiB and the backend could only
  check the size after the upload. Signing `Content-Length` pins the exact size the backend
  approved, for single uploads and for each part.
- **API:** `@Nullable Long getContentLength()` / `setContentLength(@Nullable Long)` on
  `S3PresignPutOptions` and `S3PresignUploadPartOptions`; `null` means not signed. A primitive
  `long` setter was asked for, but codegen rejects it next to a nullable getter ("getter type
  java.lang.Long does not match the setter type long"); the boxed form matches
  `S3ListObjectsOptions.maxKeys`, and its JSON omits the field when unset. Java callers pass a
  `long` (an `int` literal needs an `L`).
- **Signing:** a signed `Content-Length` header (decimal), with the other signed headers.
  `S3PresignedRequest.headers` keeps a fixed order: `Content-Type`, `Content-MD5`,
  `Content-Length` (parts: `Content-MD5`, `Content-Length`), so earlier results are unchanged.
- **Validation** (`IllegalArgumentException`, at presign time): not negative; at most 5 GiB for a
  `PUT` (S3's single-PUT limit) and for a part. The 5 MiB minimum of non-last parts can't be
  checked by the presigner; the server enforces it on completion (`EntityTooSmall`).
- **Backends (probe, 2026-11-23):** with `Content-Length: 5` signed, Silo and Ceph RGW (HTTP and
  HTTPS) accept exactly 5 bytes and answer 403 `SignatureDoesNotMatch` for 4 or 6 bytes, and for a
  wrong `Content-Type` signed alongside. A chunked body (no `Content-Length`) gets 411
  `MissingContentLength` from Silo and 403 `SignatureDoesNotMatch` from Ceph: an explicit
  expectation in the subclasses. The docs tell uploaders to send a real `Content-Length`.

### Phase 5 — log-redaction audit (owner decisions, 2026-11-25)
- **Finding:** the library itself logs nothing (no logger in `src/main`). What can expose secrets is
  what others log: exceptions (Vert.x logs unhandled failures, applications log exceptions) and
  Netty's wire log (`HttpClientOptions.logActivity`), below the library.
- **Exceptions** never contain the secret key, the session token, a request's `Authorization` value
  or signature, or a presigned query string:
  - `ErrorMapper` leaves the fields AWS adds to signature errors out of the details
    (`AWSAccessKeyId`, `StringToSign`, `StringToSignBytes`, `SignatureProvided`,
    `CanonicalRequest`, `CanonicalRequestBytes`, any case): `CanonicalRequest` lists every signed
    header value, the session token included.
  - `impl.Redaction` replaces the secret key, the session token, the request's `Authorization`
    value and its signature with `[REDACTED]` wherever an error response echoes them, whatever the
    field: the message (a non-XML excerpt is redacted before it is cut), code, resource, request ids
    and details. Names alone can't cover every server: AWS also echoes the session token as
    `Token-0` with `ExpiredToken` (seen in real responses, not documented), and a proxy's page may
    quote the request's headers.
  - Option validation no longer quotes an endpoint with user info, a query or a fragment (a
    presigned URL pasted as the endpoint, `https://key:secret@host`), and doesn't attach the
    `URISyntaxException`, whose message quotes the value.
  - Not covered: Vert.x, Netty and JDK exceptions attached as causes stay as they are; they describe
    connection, TLS and protocol failures, not the request's headers.
- **`logActivity`** can't be redacted. The manual, the README and the `S3ClientOptions` javadoc say
  never to enable it in production, and a client created with it on logs a warning, once, through
  Vert.x's logger (owner decision: `io.vertx.core.internal.logging.LoggerFactory`, approved as a new
  internal API, used only in `impl.ContextSupport`; the rule-3 guard now lists every internal type
  `ContextSupport` uses and fails on any other). The module reads `io.vertx.core.logging`, vertx-core's
  own logging module, already a dependency of vertx-core.
- **Tests:** `LogRedactionStubTest` holds the control (with `logActivity` on, the capture sees
  Netty's hex dump with the `Authorization` value and the token) and checks the warning, AWS's real
  `SignatureDoesNotMatch` and `ExpiredToken` documents, echoes in every field, a proxy page cut
  mid-header, HEAD, the CompleteMultipartUpload 200 error and transport failures. The
  `S3ClientLogRedaction*` suites (Silo, Silo-TLS, Ceph, Ceph-TLS, External) capture everything
  logged at every level over the main operations, presigning and S3 failures. The External run
  checks a real account's error documents.

### Gate 4 — Netty leak detection (2026-11-25)
- Every test run tracks every buffer: surefire sets `io.netty.leakDetection.level=paranoid`
  (`NettyLeaks.install()` sets it too, for runs outside Maven).
- `NettyLeakCheck` is registered before `VertxExtension` on every test class that runs Vert.x
  (`PackagePolicyTest` checks it). It checks after each class, once its Vert.x instances are
  closed (an `ExtensionContext` store closes its values in reverse insertion order), and at the end
  of the run (the root store). Each check forces two garbage collections, each confirmed by a
  sentinel reference reaching its queue, then an allocation that makes Netty drain its queue; a
  leak report fails the class or the run, with Netty's access records. A leak is reported when its
  buffer is collected, so it may surface in a later class's check.
- The control, `NettyLeakCheckTest`: a buffer leaked on purpose, with a hint, is reported once.
- **Finding:** the only leak reports came from a test stub, not from the client. Vert.x 5.2.3's
  HTTP server keeps a paused request's body in pooled buffers and drops them unreleased when the
  connection closes: `StreamingUploadStubTest`'s stalled server paused every request. It is now a
  TCP server that pauses every connection, with the same backpressure. The full suite, on every
  container backend, has no leak reports.

### Gate 3 — docs (2026-11-26)
- The README gains "Running in Kubernetes": memory (why large objects are streamed; about 16 MiB per
  concurrent streamed upload, a few chunks for `putFile`; room for Netty's direct buffers), the
  connection pool (5 per host by default, an unbounded wait queue, a connection held by each object
  stream), graceful shutdown (closing aborts the uploads still running), and the public endpoint vs
  the in-cluster one, with uploads going to the origin, not a CDN.
- The migration note is a README section, "Migrating from object-storage-client 0.4.x": 0.4.x was
  never released to Maven Central (the only artifact there under the group is
  `vertx-web-object-storage-client:0.0.1-DEV`, from 2024), so there is no relocation. It lists the
  new coordinates and package, the configuration and API changes, and the renamed and dropped
  operations.
- The "under development" warnings are gone from the README and the manual.

### Gate 6 — Ceph RGW suites (2026-11-26)
- Green locally, with Netty leak detection at paranoid (gate 4): the workflow's command
  (`S3_TEST_CEPH=true mvn test -Dtest='S3Client*CephTest,S3Client*CephTlsTest'`) passed three runs
  out of three on JDK 21, 220 tests each (bucket 5, object 52, presign 39, multipart 12, log
  redaction 2, over HTTP and HTTPS), and once on JDK 11. A full `mvn clean verify` with
  `S3_TEST_CEPH=true` passed 1,134 tests; the 57 skipped are the external suites (no credentials)
  and two harness checks that don't apply to non-Vert.x callers. No leak reports.
- Environment: `quay.io/ceph/ceph:v20.2.5`, Docker 29.10.0, Temurin 21.0.9 and 11.0.33.
- Green locally again on 2026-12-02, with the streamed-upload part-buffer fix: 220 tests on JDK 21,
  on the code `1.0.0-RC.1` was released with.
- GitHub offers the `Ceph RGW` workflow for dispatch only once it is on the default branch, so it
  couldn't run before `revamping` was merged (2026-12-03). It hadn't run when `v1.0.0-RC.1` was
  tagged the same day, so gate 6 for `1.0.0-RC.1` rests on the local run above. The workflow must
  pass on `master` before `v1.0.0-RC.2` is tagged (release checklist, step 4).
- The workflow's first run, `Ceph RGW` #1, passed on 2026-12-03. It was dispatched on `master`, at
  the commit "Leave inline TLS key material out of S3ClientOptions.toJson()", after `1.0.0-RC.1`.

### Gate 5 — soak (owner decisions, 2026-11-26)
- **Design**, approved as is:
  - HTTPS only, with Netty leak detection at `paranoid`.
  - 8 workers, each pausing 0–20 ms between operations.
  - Fail-fast on hard violations.
  - On demand only: it needs `S3_SOAK_DURATION` (e.g. `8h`, `15m`), and it is skipped without it
    and on CI (`CI=true`). No workflow runs it, and GitHub-hosted jobs stop at 6 h anyway.
  - Linux only (`/proc`).
  - The test JVM must clear soft references at every GC (`-XX:SoftRefLRUPolicyMSPerMB=0`, through
    `-DargLine`), checked at start (see the first finding).
  - The documented command also caps the heap at 512 MiB (`-Xmx512m`), which by default caps
    direct memory too, so the soak runs under realistic memory pressure (owner decision,
    2026-11-26). 512 MiB rather than 1 GiB: see the validation.
- **Setup:**
  - A dedicated Silo container (the pinned image) over HTTPS, with its data on a 4 GiB tmpfs.
  - One `Vertx`, built with a counting metrics SPI (`SoakMetrics`). It holds:
    - the client under test, pool 16;
    - a plain `HttpClient` for the presigned URLs, pool 8;
    - two clients for expected errors (a wrong secret; `maxBufferedObjectSize` 512), pool 2 each.

    That's 28 connections at most.
  - Fixtures of 1 KiB, 4 MiB and 24 MiB, and 50 keys to list. Uploads read files of exact sizes
    from a temporary directory.
  - A worker deletes every object it creates, and completes or aborts every multipart upload it
    starts, in the same operation.
- **Workload** (weights out of 100). Every outcome is verified (digests, sizes, statuses, error
  types), and an expected error counts as a success:
  - buffered round trip, 20: put, get, head, delete; 0 B to 1 MiB.
  - streamed download, 12: a fixture, digest-checked; one in four reads with a slow consumer.
  - ranged download, 6.
  - streamed upload, 8: `putObject(ReadStream)`, 0 B to 24 MiB, single PUT and multipart.
  - file upload, 4: `putFile`, 1 KiB to 17 MiB.
  - presigned, 14:
    - a PUT signing `Content-Type`, `Content-MD5` and `Content-Length`, then a GET;
    - a two-part upload through presigned part URLs signing `Content-Length`;
    - a body longer than its signed length, refused (403) and not stored.
  - cancels, 8:
    - a 24 MiB object stream cancelled after its first chunk;
    - a streamed upload whose source fails after 9 MiB, which must be aborted.
  - listings, 8: ListObjectsV2 paging, ListBuckets, ListMultipartUploads.
  - expected errors, 10: 404 on get and head, 403 with a wrong secret, the size cap, an invalid
    key, a completion with a wrong ETag.
  - multipart lifecycle, 4: create, list parts, abort.
- **Silo's trash:**
  - Silo moves deleted objects' data to `.minio.sys/tmp/.trash` and purges it every 5 min by
    default. At the soak's rate (about 150 MiB/s) that's tens of GiB, and the first validation runs
    filled the tmpfs within 15 s (`507 XMinioStorageFull`).
  - `MINIO_API_DELETE_CLEANUP_INTERVAL=5s` purges every 5 s. But Silo arms its first purge before
    it reads that setting, so the first purge comes 5 min after start-up.
  - The in-memory backend's `start()` therefore puts a directory into the trash and waits for it
    to be purged twice: once in the 5-minute cycle, and once more within 30 s, which proves the
    5 s interval. The soak makes no Docker calls after that.
- **Measurements:**
  - A sample every 30 s under load.
  - A checkpoint every duration/48 (1–10 min); checkpoints count once warm-up, duration/16
    (2–30 min), is over:
    - 8 h: a checkpoint every 10 min, 30 min of warm-up, 46 checkpoints judged;
    - 15 min: every minute, 2 min of warm-up, 14 judged.
  - At a checkpoint:
    1. The workers finish their operations (safety net: 2 min).
    2. Netty's leak check runs (two confirmed GCs).
    3. The pools get up to 5 s to see the last requests end.
    4. Everything is measured, then the workers resume.
- **Checks** (`SoakLimits`). Hard checks stop the run at once; trends are judged at the end,
  against the baseline (the median of the first three checkpoints after warm-up):

  | Check | Limit | When |
  |---|---|---|
  | Netty leak reports; unexpected outcomes | 0 | every checkpoint; every operation |
  | requests waiting for a connection; requests in flight | 0 when idle | every checkpoint |
  | `CLOSE_WAIT` sockets | 0 when idle; no socket or connection left after closing | every checkpoint; the end |
  | sockets to the server; connections | at most 28, the pools' sizes | every sample (sockets); every checkpoint (both) |
  | open multipart uploads; leftover objects | 0 when idle | every checkpoint |
  | live heap | at most 64 MiB above the baseline | every checkpoint |
  | live heap, Netty direct memory, JVM direct buffers | growth at most 32 MiB; slope at most 4 MiB/h, judged over at least 1 h | the end |
  | threads; open files besides the sockets to the server | at most 2 and 8 above the baseline | the end |

  Vert.x 5.2's HTTP client reports only the wait for a connection through pool metrics, never
  how long a connection is held. A request in flight holds its connection, so "in flight when
  idle" catches a connection that is never released (fault 2 below). Open files are counted
  without the sockets to the server, because the number of pooled keep-alive connections at an
  idle checkpoint varies legitimately (11 to 15 in the validation).
- **Report:** `target/soak/report.md`, with:
  - the setup;
  - per operation: the count, unexpected outcomes, p50, p99 and max latency, and MiB moved;
  - the checks, the violations, and every checkpoint.

  Next to it, `checkpoints.csv` and `samples.csv`.
- **Java Flight Recording:** the command is in AGENTS.md, "Commands". It goes through `argLine` (no
  pom change), because `MAVEN_OPTS` doesn't reach the forked test JVM. It uses `settings=default`
  plus `memory-leaks=gc-roots`, which gives the sampled objects still alive at exit their stack
  traces and paths to GC roots. It turns off `jdk.GCPhaseParallel`, which made up 60 of the 90 MB
  recorded in 20 minutes. With the 512 MiB heap, GC events still added up to about 5 MB per
  minute of load before the streamed-upload part-buffer fix, and about 3 MB after it:
  `1.0.0-RC.1`'s 8-hour run recorded 1.5 GiB, so `maxage=10h` and `maxsize=2g` keep about the last
  10 hours, a whole 8-hour run. A heap dump is written on
  `OutOfMemoryError`. The old-object samples didn't catch the slow growth in the first finding
  (small objects among some 400 MB/s of allocation are rarely sampled): two
  `jcmd <pid> GC.class_histogram` snapshots a few minutes apart did.

  The command turns off the JVM's start-up message for the recording (`-Xlog:jfr+startup=off`,
  owner decision, 2026-12-03). The JVM's unified logging writes that message
  (`[jfr,startup] Started recording 1.`, an empty line, and
  `Use jcmd <pid> JFR.dump name=1 to copy recording data to file.`) straight to the test JVM's
  standard output, which surefire uses as its channel to Maven. Surefire can't decode it, so it
  warns "Corrupted channel by directly writing to native stream in forked JVM 1" and writes a
  `.dumpstream` file to `target/surefire-reports`. That happened in `1.0.0-RC.1`'s gate run, which
  used the command without the flag: harmless, and the test results were unaffected. With the flag
  the recording is still written, and what it logs at exit is off by default, so a dumpstream now
  means something else wrote to that stream: read it.
- **Findings:**
  1. **The JDK's TLS 1.3 client retains resumed sessions softly.** The first 15-minute validation
     passed, but the live heap rose at every checkpoint, about 0.2 MiB a minute, which would fail
     an 8-hour run. Two class histograms 8 minutes apart showed 3,872 more `SSLSessionImpl` (5,699
     in all, against 785 soft cache entries), and nothing else growing; connections, SSL engines
     and channels stayed at 11 to 14. In Temurin 21.0.9:
     - the client caches the session of every full handshake (`Finished.java:966`), and nothing
       removes it;
     - each ticket the server sends becomes a child of the connection's session, in an add-only
       `childSessions` queue, and is cached for the next connection (`NewSessionTicket.java:618`);
     - a resumed connection's session is that ticket session (`ServerHello.java:1264`), so it in
       turn holds the next ticket.

     Each cached full-handshake session therefore keeps its whole line of resumed sessions
     reachable, through a soft reference. With the soak JVM's default heap (about 31 GiB on a
     125 GiB machine), soft references that aren't used survive for hours. A connection
     `maxLifetime` of 60 s or 300 s changed nothing, because the root is the cache, not a
     connection. With `-XX:SoftRefLRUPolicyMSPerMB=0`, the live heap stayed at 73.1 MiB at every
     checkpoint from minute 4 to minute 12, with 37 to 39 sessions. This isn't a leak in the
     library, and it isn't an out-of-memory risk: soft references are cleared before an
     `OutOfMemoryError`, and with a container-sized heap within minutes. The soak requires the
     flag, so that it measures what stays strongly reachable whatever the machine's memory.
  2. **Vert.x doesn't release a paused connection's pending messages when the connection closes**
     (`VertxConnection.pending`; `handleClosed()` drops them). Fault 2 below surfaced it on the
     client: after Vert.x closed, the class-level leak check (gate 4) reported the paused object
     streams' raw HTTP chunks (`DefaultHttpContent`). It's the client side of the server-side
     issue drafted for upstream during gate 4. An object stream reaches it only when it stays
     paused while its connection closes: neither consumed nor cancelled (which the docs forbid), or
     held paused past the server's timeout.
  3. **Vert.x 5.2's HTTP client reports only the wait for a connection through pool metrics**
     (`enqueue`/`dequeue`, never `begin`/`end`), so the planned "leased connections" count was
     always 0; it was dropped. Requests in flight cover it: each holds its connection.
- **Validation** (15 minutes each, JDK 21, the documented command with the recording; Silo ready
  after 5 minutes): passed, with `-Xmx512m` and with `-Xmx1g`, run side by side.
  - With `-Xmx512m`: 93,330 operations, none with an unexpected outcome; p99 latency 28 to 262 ms,
    except for the slow-consumer downloads (4.2 s). Live heap 51.1 to 51.2 MiB over 13 judged
    checkpoints; Netty direct memory 27.1 MiB and JVM direct buffers 28.5 MiB, flat; threads 66
    throughout; 163 other open files. At most 15 sockets and 14 connections (the pools hold 28);
    nothing waiting or in flight at any checkpoint; no `CLOSE_WAIT`, open upload or leftover
    object; nothing left after closing; no leak report.
  - GC with `-Xmx512m`: no full collection besides the checkpoints' own, longest pause 19 ms. The
    heap reached at most 326 MiB before a collection and 224 MiB after one: 2.3 times headroom.
    With `-Xmx1g` (also passed, live heap 78.5 to 79.3 MiB, Netty direct memory 117.3 MiB, flat),
    the heap never passed 482 MiB before a collection, so there was little pressure. Netty sizes
    its pools from the direct-memory cap, which `-Xmx` sets: with 512 MiB it used 27 MiB.
  - Without a cap and without clearing soft references (the first runs), the results were the
    same apart from the heap trend in the first finding: 97,774 operations, all hard checks met.
  - The thresholds stay as designed. Against the baseline, the heap grew 0.1 MiB and direct memory
    under 0.1 MiB (limits 32 MiB), threads +0 (limit +2), other open files +0 (limit +8).
- **Fault injection** (throwaway copies, never committed; each run stopped at its first
  violation):

  | Fault | Injected | Caught |
  |---|---|---|
  | heap leak | 16 KiB kept per `deleteObject` call (in `impl`) | at minute 5: the live heap grew 97.1 MiB from its baseline (120 → 312 MiB in 4 minutes) |
  | connection never released | every 1,000th operation opens an object stream and drops it | at the first checkpoint: idle, yet 6 requests in flight; then the class-level leak check (finding 2) |
  | Netty buffer leak | a pooled 1 KiB buffer never released, every 100th request (in `impl`) | at the first checkpoint: Netty's leak report, its access record pointing at the injected line |
- **Pre-bump baseline: the owner's first 8-hour run** (2026-11-30 20:30 to 2026-12-01 04:30 UTC),
  passed. It doesn't satisfy gate 5 (owner decision, 2026-12-02): `1.0.0-RC.1`'s gate run is the
  8-hour soak of the commit "Release 1.0.0-RC.1" (the part-buffer fix, on Vert.x 5.2.3). Each
  later release candidate gets its own run (see "Release sequence after 1.0.0-RC.1").
  - The code of the commit "Add an on-demand soak test against Silo (gate 5)"; Vert.x 5.2.3, Netty
    4.2.20.Final, Temurin 25.0.5.1+2; Silo `RELEASE.2026-11-12T00-00-00Z`, ready after 5 min 20 s;
    20 cores, 125 GiB. The documented command with the recording (`-Xmx512m`,
    `-XX:SoftRefLRUPolicyMSPerMB=0`).
  - 2,901,215 operations, none with an unexpected outcome; 46 checkpoints judged after 30 minutes
    of warm-up, no violation.
  - Live heap 50.4 to 50.7 MiB (+0.0 MiB/h). Netty direct memory 27.1 MiB, flat (-0.1 MiB/h). JVM
    direct buffers 0.0 MiB (28.5 MiB in the validation, on JDK 21). Threads 67 and other open
    files 163 throughout. At most 16 sockets and 16 connections (the
    pools hold 28); nothing waiting or in flight at any checkpoint; no `CLOSE_WAIT`, open upload or
    leftover object; nothing left after closing; no leak report.
  - Latency: p99 at most 371 ms, and max at most 788 ms, for every operation but the streamed
    download (p50 19 ms, p99 4,194 ms, max 5,262 ms). One streamed download in twelve reads the
    24 MiB fixture pausing after every chunk until a 1 ms timer fires, and Vert.x delivers a
    response body in chunks of at most 8 KiB (the `HttpClientOptions` default): 3,073 timers in a
    row, 3.4 s on an idle machine (measured), 4.2 s at p99 under load.
  - Resident memory: 716 MiB at the first checkpoint, 849 MiB at the last. Its growth slowed from
    92 MiB/h in the first hour to 1.8 MiB/h over the last two. The peak was 969 MiB, in the
    recording's 1-second samples (931 MiB at the 99th percentile of the per-minute peaks). After
    a collection the committed heap stayed between 170 and 339 MiB, and metaspace at 58 MiB.
  - GC, over the recorded part: 5.7% of the time in pauses, the longest 6.8 ms under load and
    21 ms in the checkpoints' full collections. 77% of the collections were started by humongous
    allocations (arrays of 512 KiB or more, half a G1 region).
  - The recording, capped at 2 GiB, kept the last 6 h 12 min. The owner archived the report and
    the recording.
  - **Analysis:** the streamed-download tail is the soak's own slow consumer (a 1 ms timer per
    8 KiB chunk), not the pool, server or client. RSS growth is memory glibc keeps after the JVM
    frees it, levelling off (+92 → +1.8 MiB/h); JVM-tracked memory stays flat (NMT). A 30-minute
    run as a 2-CPU JVM (`-XX:ActiveProcessorCount=2`, with NMT) peaked at 886 MiB resident. The
    JVM's direct-buffer counter reads 0 on JDK 25: Netty 4.2 allocates through `java.lang.foreign`.
- **`1.0.0-RC.1`'s gate run: passed** (2026-12-02 22:46 to 2026-12-03 06:46 UTC): the owner's
  8-hour soak of the commit "Release 1.0.0-RC.1" (Vert.x 5.2.3, with the part-buffer fix), which
  meets gate 5 for `1.0.0-RC.1`.
  - Vert.x 5.2.3, Netty 4.2.20.Final, Temurin 25.0.5.1+2; Silo `RELEASE.2026-11-12T00-00-00Z`,
    ready after 5 min 5 s; 20 cores, 125 GiB. The documented command with the recording. Its
    compiled classes match a fresh build of that commit byte for byte.
  - 3,103,965 operations, none with an unexpected outcome; 46 checkpoints judged after 30 minutes
    of warm-up, no violation. Every limit held, rechecked from `checkpoints.csv` and
    `samples.csv`:
    - live heap 51.5 to 51.8 MiB (+0.3 MiB, +0.0 MiB/h), at most 0.3 MiB above the baseline at any
      checkpoint;
    - Netty direct memory 27.1 MiB at every checkpoint (27.1 to 57.1 MiB in the samples under
      load) and JVM direct buffers 0.0 MiB, flat;
    - threads 66 and other open files 163 at every checkpoint;
    - at most 17 sockets under load and 15 connections at a checkpoint (the pools hold 28);
    - nothing waiting or in flight at any checkpoint; no `CLOSE_WAIT`, open upload or leftover
      object; nothing left after closing; no leak report.
  - Latency: p99 at most 312 ms, and max at most 765 ms, for every operation but the streamed
    download (p50 19 ms, p99 4,194 ms, max 5,132 ms), the slow consumer explained in the baseline.
  - Resident memory: 748 MiB at the first checkpoint, 829 MiB at the last, levelling off as in the
    baseline. The peak was 896 MiB in the recording's 1-second samples (889 MiB at the 99th
    percentile of the per-minute peaks), against 969 and 931 MiB in the baseline: within the
    README's sizing.
  - The part-buffer fix shows in the recording: `StreamingUpload` accounted for 0.13% of the
    sampled allocation (8.0% in the baseline). Over the part of the run the baseline's recording
    kept, there were 23 collections a second instead of 49, 34% of them started by humongous
    allocations instead of 77%, and 2.5% of the time went to GC pauses instead of 5.7%. The longest
    pause was 7.1 ms under load and 20 ms in the checkpoints' full collections.
  - The recording (1.5 GiB, under the 2 GiB cap) kept the whole run. The owner archived the
    report, the recording and surefire's dumpstream. Surefire's "Corrupted channel" warning came
    from the recording's start-up message (see "Java Flight Recording").

### Streamed-upload part buffer (owner decisions, 2026-12-02)
- **Finding** (the pre-bump baseline's recording):
  - `StreamingUpload` started each part with `Buffer.buffer()` and appended every chunk, so an
    8 MiB part was reallocated seven times (64 KiB to 8 MiB). That is about 16 MiB allocated and
    8 MiB copied per part, five of the arrays humongous.
  - It was 8% of all allocation in the recording and 5% of the event loops' CPU.
- **Decision:** keep a part as the source's own buffers (`impl.PartChunks`). Send them with the
  exact `Content-Length` through `Transport.executeStreamed`, the path a `putFile` range takes.
  - Presizing was rejected: without the stream's length it either wastes 8 MiB per small upload
    or still regrows.
  - Runs of chunks under 4 KiB are appended into buffers of at most 64 KiB. This is required:
    otherwise a source of tiny chunks would hold one `Buffer` per chunk.
  - Over plain HTTP, parts are hashed through one reused array instead of a copy of every chunk.
  - `S3ClientImpl.uploadPart(Buffer)` is gone.
- **Every resource is released (R4):** a part keeps the source's buffers until they are written,
  as any `WriteStream` does. It drops each one once written, and all of them on failure, abort or
  close.
  - Vert.x buffers aren't reference counted, so nothing else needs releasing.
  - The `putObject(ReadStream)` javadoc says a stream must not change a buffer after emitting it.
- **Reproducer** (`StreamingUploadMemoryTest`, written and run first): 24 MiB in 64 KiB chunks
  against a plain-HTTP stub, in three 8 MiB parts.
  - Before the fix, the uploading event loop allocated 3.03 bytes per byte streamed on JDK 25, 21
    and 11: 1.99 for the regrowth, 1.00 for the hashing copies and 0.04 for the rest.
  - After the fix it allocated 0.33 to 0.39, under paranoid leak detection. Most of what remains
    is the detector's stack trace at every buffer access.
  - The test asserts less than 1, which also rules out one copy per part.
  - Measured once with leak detection off, as in production:

  | Chunks | Before | After |
  |---|---|---|
  | 8 KiB | 3.01 | 0.042 |
  | 64 KiB | 3.00 | 0.009 |
  | 1 MiB | 2.88 | 0.006 |

- **Tiny chunks:** 100-byte chunks, 256 KiB parts. An upload waiting for part 1's reply holds
  262,156 bytes in 6 buffers. Without the refinement it holds 2,623, which fails the test's bound.
- **Memory per upload:** 8 uploads, each waiting for part 1's reply with part 2 full, measured as
  live heap after GC.
  - With the fix: 8.2 MiB per upload.
  - Before it: 16 MiB of live data, but 32 MiB of heap in the test JVM, whose 16 MiB G1 regions
    hold one 8 MiB array each.
  - The README, the manual and the `putObject(ReadStream)` javadoc now say at most 16 MiB, about
    8 MiB while the server keeps up.
- **Test run:** reading a thread's allocated bytes needs `com.sun.management`. The pom adds the
  module reads to the test compile and to surefire's `argLine`, after `${argLine}`, so the soak's
  `-DargLine` flags still reach the test JVM.
  - Chosen over reflection: declared once, verified on JDK 25, 21 and 11, and the module itself is
    unchanged.

### Release sequence after 1.0.0-RC.1 (owner decisions, 2026-12-04)
- **Sequence:** `1.0.0-RC.2` adds CopyObject, on Vert.x 5.2.3. `1.0.0-RC.3` follows with the
  Vert.x 5.2.4 bump, the range metadata and `S3ClientException.isRequestSent()`. Conditional
  reads go to `1.1.0`. Each release candidate changes the public API, and gets its own 8-hour
  soak (gate 5) and the steps of "Phase 6 — release checklist".
- **How it came about:** ranged, conditional object reads were first made an exception to the
  feature freeze for `1.0.0-RC.2` (important and urgent). CopyObject, another exception, then
  came first, and the reads were split: the range metadata into `1.0.0-RC.3`, the conditions
  into `1.1.0`.
- **CopyObject, `1.0.0-RC.2`:** it returns to scope, reversing its drop of 2026-11-21 (step 9);
  DeleteObjects stays dropped. `1.0.0-RC.1` has no CopyObject: no API, implementation or test.
  - One request, no UploadPartCopy: within a bucket and between two buckets of the same account
    and region, objects up to 5 GiB. Whatever can be validated is validated before sending.
  - `copyObject(sourceBucket, sourceKey, destinationBucket, destinationKey)` and an overload
    with a codegen-legal options data object: the metadata directive (`COPY` or `REPLACE`), and
    the content type and user metadata when replacing. Nothing else unless needed.
  - The result: the new object's ETag and `Last-Modified` from `CopyObjectResult`.
  - `x-amz-copy-source` URL-encoded (keys with spaces, Unicode, slashes) and signed.
  - Failures: a `200` whose body is an `<Error>` document fails as an `S3ServiceException`, as
    CompleteMultipartUpload does; a missing source (`404`), `403` and invalid arguments are
    distinguishable.
  - Tests: stub (success, `200` with an `<Error>`, a malformed result, `404`, validation without
    a request); Silo and Ceph integration (within a bucket, across buckets, `COPY` vs `REPLACE`,
    content verified by digest, odd keys); context tests; leak detection. Copies join the soak's
    workload.
  - Docs: a manual section, a compiling example, the README, AGENTS.md and this plan.
  - Release: the release commit, its 8-hour soak, the `Release dry run` and `Ceph RGW` workflows
    on `master`, the tag `v1.0.0-RC.2`, then publishing.
  - Status: design approved on 2026-12-04 (owner decision), with these choices:
    - A missing source or destination bucket is `404 NoSuchBucket`. Servers differ in which
      bucket the error names (Silo the missing one, Ceph RGW always the destination), so the
      javadoc says either.
    - The 5 GiB limit is documented, not checked: the source's size isn't read first, and a
      larger source fails with the server's error.
    - Rejected before any request, with an `S3ClientException`: a copy onto itself without
      `REPLACE` (servers answer `400 InvalidRequest`), and a content type or user metadata with
      `COPY` (servers silently ignore them).
    - The soak copies into a second bucket; its thresholds don't change.
    - `Examples.getObjectRange`, which doesn't cancel the stream when its pipe fails, is fixed in
      the docs step.
    - When the request was sent but no result was read, the outcome is unknown. The docs don't
      stop at reading the destination, which may already hold an older object: they say to
      compare its ETag and `Last-Modified` with the values from before the copy, or its ETag with
      the source's. For a multipart source, Silo gives the copy a new ETag; Ceph RGW keeps the
      source's.
  - **Every future completes (R1):** on success, on every error response (a `200` with an
    `<Error>` included), on a malformed result, on close, on undeploy of the owning verticle and
    on connection loss. A copy whose result never comes ends only with an `HttpClientOptions` idle
    timeout, and Vert.x sets none by default: until then, only close or undeploy ends it. That
    holds for every operation. No library default (owner decision, 2026-12-04): the docs step
    says production clients should set an idle timeout, with the trade-off for long, silent
    copies, and the integration step measures whether Silo and Ceph send anything during a long
    copy. R1 made precise (owner decision, 2026-12-05): every wait the library itself starts is
    bounded by the library; waits on the network are bounded by the connection idle timeout,
    which the docs require in production; any exception is a recorded known issue. Still no
    library default: the 2026-12-04 decision stands. The README, the manual, the javadoc and
    AGENTS.md state the requirement in the same words: "Set an idle timeout in production: it's
    what bounds a request whose server or network goes silent."
  - **Every failure tells the truth (R2):** an error answered by the server means nothing was
    copied; a `502`, `503` or `504` without an S3 error code may come from a proxy while the copy
    goes on, and counts as unknown. An `S3ClientException` from an argument check or a closed
    client means nothing was sent; any other (connection lost, idle timeout, client closed
    mid-request, unreadable result) means the outcome is unknown. Today only the message tells
    these two kinds of `S3ClientException` apart; `S3ClientException.isRequestSent()` fixes that
    for the whole library in `1.0.0-RC.3` (see below).
  - **Every resource is released (R4):** a copy sends no body and holds only a pooled connection.
    Every response, success or error, is read to its end and its connection goes back to the pool,
    open; close, undeploy and connection loss close it. One request leaves no server-side state
    to clean up.
  - Steps, each shown as a diff first: the API, implementation, unit, stub and context tests; the
    copy integration suites (Silo, Silo-TLS, Ceph, Ceph-TLS, External), log redaction, and a
    measurement of whether Silo and Ceph send anything during a long copy; the soak; the docs,
    with the idle-timeout guidance and a "Core principles (owner decision, 2026-12-04)" section
    in AGENTS.md (R1 to R4, R3 marked not applicable); the release.
  - Done: the API (`copyObject` twice, `S3CopyObjectOptions`, `S3MetadataDirective`,
    `S3CopyObjectResult`), the implementation, and the unit, stub (`CopyObjectStubTest`) and
    context tests. The `S3ClientCopy*` suites (Silo, Silo-TLS, Ceph, Ceph-TLS, External), each with
    a source and a destination bucket, so an External run now creates seven buckets, not five
    (owner decision, 2026-12-04; the docs step adds it to AGENTS.md's testing rules). Every copy
    is checked by digest, its ETag against `headObject`'s and its `Last-Modified` to the second;
    a failed copy is checked to have stored nothing. The multipart source's ETag and the bucket
    that `NoSuchKey` and a missing source bucket's `NoSuchBucket` name are explicit expectations:
    the defaults are Silo's (the ETag also what AWS documents for an object a copy creates), Ceph
    overrides both, and External keeps the defaults (owner decision, 2026-12-04), unverified
    until gate 7 runs the external profile against real Spaces. A control run with the
    expectations swapped fails exactly those three tests on each server. A successful and a
    failing copy (wrong secret key) run in the log-redaction suites. The soak copies too (owner
    decision, 2026-12-04): its `copy` operation (weight 8 of 102) copies a fixture (1 KiB, 4 MiB
    or 24 MiB) from the soak's bucket into a second bucket, keeping the fixture's metadata or, one
    copy in three, replacing it; it checks the result's ETag and `Last-Modified`, the replaced
    content type and user metadata, and the copy's content by digest, then deletes the copy. One
    copy in ten copies a missing source instead and expects a `404`. Checkpoints count the
    leftover objects in both buckets; the thresholds don't change. The docs: the manual's "Copying
    objects" (two compiling examples: a copy between buckets, and `REPLACE` onto the object
    itself), the README's quick start and migration table, and the `copyObject` javadoc, which now
    adds that a server may finish a copy after the client has given up, and that copying again is
    safe while the source is unchanged. `Examples.getObjectRange` printed the range's length and
    then neither read nor cancelled its stream (it had no pipe to fail); it now reads the range
    with `collect`. The idle-timeout guidance, from the measurement below: production clients set
    one, longer than the longest silence of their requests (a copy, which may send nothing until
    it is done; an object stream, which reads nothing while paused; a slow answer); a cut-off copy's
    outcome is unknown; a longer timeout notices a dead connection later and lets closing wait
    longer under the first known issue; copies can get a client of their own when no single value
    suits both. It is in the manual's "Transport options" (whose example sets 60 s, as an
    illustration, not a default), "Streaming objects of any size", "Copying objects" and
    "Closing", the README's "Timeouts", and the `getHttpClientOptions` javadoc. AGENTS.md gets
    "Core principles (owner decision, 2026-12-04)" (R1 to R4, R3 not applicable, and the
    no-workarounds rule), the CopyObject conventions, the idle-timeout decision, the copy suites
    with the seven buckets of an External run, and the soak's copies. Checking the guidance found
    a Vert.x 5.2.3 leak when a paused object stream's connection closes (see "Known issues").
  - Long-copy measurement (2026-12-04, a scratch probe, not committed), the input for the docs
    step's idle-timeout guidance. A 512 MiB random object, uploaded with `putFile` (64 parts of
    8 MiB), was copied over HTTP through a TCP proxy that timestamps every read, on Silo
    `RELEASE.2026-11-12T00-00-00Z` and Ceph RGW `v20.2.5`: first unthrottled, then with the
    server's container limited to 5% of a CPU (`docker update --cpus 0.05`), so the copy runs long.
    - Silo copies the data: 0.83 to 0.85 s unthrottled, 21.4 to 23.3 s throttled (four copies
      each, within a bucket and between buckets, in two runs).
    - Ceph RGW moves no data within one data pool: 3 to 4 ms unthrottled, 0.1 to 0.5 s
      throttled. Into a bucket on a second placement target, with its own pools, it copies the
      data: 3.1 s unthrottled, 12.7 s throttled. Both kinds of copy keep the source's ETag.
    - Neither server sends anything while it copies: no status line, no whitespace, no progress.
      The headers and the whole `CopyObjectResult` arrive together when the copy ends, with a
      `Content-Length` from Silo and chunked from Ceph RGW.
    - With a 5 s `HttpClientOptions` idle timeout, the throttled copy fails after 5 s with an
      `S3ClientException` ("S3 request failed: Connection was closed"), and the servers part
      ways: Silo abandons the copy (`headObject` answered 404 for the next 120 s, and for 300 s in
      a first run), while Ceph RGW finishes it (the whole object appeared 9.4 s after the client
      gave up).
    So an idle timeout shorter than a copy makes its outcome unknown, the case the javadoc
    already covers: the docs step sets the guidance from these numbers.
- **Known bug in `1.0.0-RC.1`: `close()` could hang** (owner decision, 2026-12-04: a release
  blocker, R1 and R4, handled in its own step before the soak).
  - What happened: an upload that failed, or whose client was closed, while a part or file range
    was still being written to a server that had stopped reading reset its request. Resetting an
    HTTP/1.1 request closes its connection, and Vert.x 5.2.3 first writes out what is queued,
    without limit, while `HttpClient.close()` leaves a connection already closing alone: the
    connection never closed, and `close()` never completed. Closing also waited without limit for
    a streamed upload's part in flight to settle, and for every abort, one after the other.
  - Found as an intermittent timeout of
    `StreamingUploadStubTest.aStalledServerPausesTheFileInsteadOfBuffering`, which reset a range
    and closed the client: it hung whenever bytes were still queued at the reset.
  - Fixed in `1.0.0-RC.2`, with the public API only: the two library causes.
    - Closing the client resets a streamed upload's part in flight, as it already did for file
      ranges, so the abort goes out while the transport is open.
    - Closing the client fails every upload at once and waits at most 10 seconds (a Vert.x
      `Timer`; fixed and internal, owner decision, 2026-12-04) for the aborts and for completions
      already in flight, then closes the transport, which fails whatever still waits. An abort
      that didn't finish is attached as suppressed, and its multipart upload stays on the server,
      where `listMultipartUploads` finds it.
  - Not worked around (owner decision, 2026-12-04: no workarounds): the Vert.x bug, now a known
    issue that an idle timeout covers (see "Known issues"). A first design also reset a streamed
    request only once its last write had completed, leaving the rest to `HttpClient.close()`; it
    was dropped as a workaround of the Vert.x bug.
  - Tests (`TransportStubTest`, `StreamingUploadStubTest`): the stalled-server tests fix both
    socket buffers and write 1 MiB chunks, more than the sockets and the paused server can hold,
    so bytes are queued whatever the timing, and set a 1 s idle timeout, which closes the
    connection the reset leaves open. They wait for nothing the idle timeout can preempt and check
    only what holds in every order (diagnostic runs, not committed, made it fire after the close,
    before the close, and before the file paused): `close()` completes, the connection is released
    (counted through a metrics SPI) and every file handle is closed; a request reset with bytes
    queued fails, and closing the transport completes. A part in flight is reset on close, and the
    abort is sent before the close completes; an abort never answered holds the close for the
    (shortened) grace only; undeploy during an unanswered abort completes on all three threading
    models. With the part reset taken out, its test failed after the 10-second grace; with the
    grace taken out, the unanswered-abort test timed out.
- **Known bug in `1.0.0-RC.1`: undeploy and `Vertx.close()` didn't abort uploads** (owner
  decision, 2026-12-04: R4, fixed in its own step before the soak, after the `close()` fix).
  - What happened: the client registers its close hook with the context it is created on, or with
    the `Vertx` instance outside a verticle, and Vert.x registered the client's `HttpClient` with
    the same one. Undeploying the verticle, or closing Vert.x, closes everything registered there
    at once (`CloseFuture`), so the `HttpClient` was closed while the client was still aborting its
    uploads: the aborts failed, attached as suppressed, and the multipart uploads stayed on the
    server. An explicit `close()` aborted them.
  - Fixed in `1.0.0-RC.2` (owner decision, 2026-12-04): the client owns its `HttpClient`'s
    lifecycle. `Transport` creates it through `ContextSupport.createOwned`, while a context is
    current whose close future only the transport closes, so Vert.x registers the `HttpClient`
    there. Undeploy and `Vertx.close()` close the client, which aborts its uploads within the
    10-second grace, then closes the `HttpClient` and that scope. The README, the manual, the
    `close()` javadoc and AGENTS.md promise the aborts on undeploy and `Vertx.close()` again.
  - Why: cleanup needs a request after the close has started. A multipart upload's parts stay on
    the server when the connection closes, so the client must send an AbortMultipartUpload after
    it is told to close, and its `HttpClient` must stay open until then. Vert.x's own `HttpClient`
    doesn't need that: closing its connections is all its cleanup. vertx-core scopes resources
    the same way: every deployed verticle's context gets its own `CloseFuture`
    (`DefaultDeployment`), and the clustered event bus builds its own context with its own
    `CloseFuture` and closes its client and server itself (`ClusteredEventBus`). Not a
    workaround: no Vert.x bug is avoided, and closing a scope's resources at once is what
    `CloseFuture` is for. Asking users to call `close()` in `stop()` was rejected: they would
    compensate for a library flaw.
  - Internal APIs (owner decision, 2026-12-04): `io.vertx.core.internal.CloseFuture`,
    `io.vertx.core.internal.ContextBuilder` and `ContextInternal.dispatch`, confined to
    `impl.ContextSupport` and listed in `PackagePolicyTest.ALLOWED_INTERNAL_TYPES`. `dispatch`
    reports an exception to Vert.x instead of throwing it, so `createOwned` catches what creating
    the `HttpClient` throws and rethrows it, unchanged, after closing the scope. Creating a client
    on a closed `Vertx` fails as before, with a `RejectedExecutionException` (checked in a scratch
    copy); `1.0.0-RC.3` makes it a clear `IllegalStateException` (see below).
  - Tests: `StreamingUploadStubTest` checks that undeploying the verticle that created the client
    aborts its upload in progress on all three threading models, and that `Vertx.close()` does for
    a client created in a verticle and for one created outside any: the abort reaches the server
    and succeeds, and the client's transport, with its scope, is closed. `ContextSupportTest`
    checks that the caller's context is current again after the creation (event loop, worker,
    virtual thread, a non-Vert.x thread), that only the owner closes the scope, and that a failure
    is thrown unchanged, not reported to Vert.x. The registration and lifecycle tests check that
    closing the client closes its transport. The unanswered-abort undeploy tests now wait for the
    (shortened) grace, since undeploy no longer closes the `HttpClient` under the abort. Another
    test closes the client in a verticle that is then undeployed within the (shortened) grace,
    with the abort unanswered: the close still ends at the grace, because the grace's Vert.x timer
    isn't cancelled with the verticle's context, and the undeploy completes without waiting for
    it (an explicit close unregisters the client first). Both calls run in one task on the
    verticle's event loop, so the undeploy closes the verticle's context before the timer can
    fire, whatever the timing. Scratch controls: with the `HttpClient` created on the caller's
    context again, exactly the five new undeploy and `Vertx.close()` tests failed (no abort reached
    the server, or it failed with "Connection was closed"); with the failure left to `dispatch`,
    the failure test failed; with `setTimer` instead of `Vertx.timer`, the close-then-undeploy test
    failed, the close never completing, which no other test showed.
  - Those five tests join the internal API re-check on every Vert.x bump (AGENTS.md).
- **Known bug in `1.0.0-RC.1`: `S3ObjectStream.pipeTo` and `collect` returned context-less
  Futures** (owner decision, 2026-12-05: a library bug against Vert.x rule 3, fixed at its root
  in its own step, after the docs step and before the release commit).
  - What happened: `S3ObjectStream` inherits `pipeTo`, `collect` and `pipe` from Vert.x's
    `ReadStream`, whose defaults build their Futures on context-less promises. A pipe's Future
    completed wherever the destination completed `end()`: an `HttpServerResponse` of another
    verticle completed it on that server connection's context. And once complete, each of these
    Futures ran a listener on whatever thread attached it. The rule-3 guard scans main sources,
    where inherited methods don't appear, and the context tests used `collect` only inside a
    composition, which completes on the context of the Future it starts from.
  - Fixed in `1.0.0-RC.2`: `ObjectStreamImpl` overrides `pipeTo` and `collect`, and `pipe`, whose
    `to` it wraps, binding their Futures to the context that calls them, as `cancel()`'s already
    was. The finding named `pipeTo` and `collect`; `pipe` had the same defect.
  - Tests: the context suites (all four caller kinds) run `collect`, `pipeTo` and `pipe().to`
    against Silo, `pipeTo` also to the response of a server in another verticle, and `collect`
    and `pipeTo` on a stub that announces 1024 bytes and closes the connection once they are
    called. Each checks the Future itself with the harness's new binding check
    (`CallerContext.assertBoundToCallerContext`): once the Future is complete, a listener attached
    from a plain thread must run on the context it completed on, which a Future built on a
    context-less promise never does, whatever the timing. The harness's self-tests check that a
    bound Future passes it and that two context-less ones fail it, one completed on the caller's
    context and one already complete. A second rule-3 guard (`PackagePolicyTest`) fails when an
    impl class doesn't override a default method returning a `Future` or a `Pipe` that its API
    interfaces inherit from Vert.x. Scratch control, with `ObjectStreamImpl` as before: all 24 new
    context tests failed on JDK 21, the server-response ones of the three verticle kinds at the
    first listener, which ran on the server's event loop, the others at the listener attached
    from a plain thread, which ran on that thread; the new guard failed for `pipe` and `pipeTo`
    (`collect` was already overridden, to resume the stream: only the context tests catch it).
- **Known bug in `1.0.0-RC.1`: a failure before an object stream's consumer attached was lost**
  (owner decision, 2026-12-05: a library bug, against R1 and R2, fixed at its root in its own
  step, before the release commit).
  - What happened: an object stream is handed out paused, and Vert.x reports a closed connection
    to a response's exception handler even while it is paused. When the connection closed before
    anything consumed the stream (an idle timeout, the server, the network), the stream recorded
    its one terminal event, found no exception handler and dropped the failure: a `collect`,
    `pipeTo` or `pipe().to` started afterwards waited forever, and so did an exception handler
    set later, with no error to say why. A `cancel()` before a pipe did the same, against its
    javadoc: the cancellation is delivered on the stream's context after `cancel()` returns.
    Found while writing the tests of the fix above; a scratch probe on a stub that closes the
    connection after the head showed `collect` and `pipeTo`, called 500 ms after the close,
    still pending 3 s later.
  - Fixed in `1.0.0-RC.2`: `ObjectStreamImpl` keeps a terminal failure that found no exception
    handler and delivers it once, on the stream's context and never from inside the setter, to
    the next exception handler set.
  - Tests: the context suites (all four caller kinds) cut a stream's connection off before
    `collect`, `pipeTo` and `pipe().to`, cancel a stream before `pipeTo`, and set an exception
    handler twice after the cut-off: it is called exactly once, on the stream's context and not
    from inside the setter, and a handler set after it is never called. The failure is scripted
    on a fake response (`impl.ScriptedObjectStream`), so it comes before the consumer on every
    caller kind, whatever the timing. Scratch control, with `ObjectStreamImpl` as before: all 20
    new context tests failed on JDK 21, the 16 that consume a cut-off or cancelled stream when
    the harness gave up on their pending Future after 10 s, the four late-handler ones because
    the handler was never called; the 24 tests of the fix above passed. Over a real connection
    (owner decision, 2026-12-05), the context suites also have a stub send a head announcing 1024
    bytes and close the connection at once, and call `collect`, `pipeTo` and `pipe().to` without
    waiting for anything: the close reaches the stream before or after the consumer attaches, so
    these tests assert only what holds in every order, a failure with an `S3ClientException` on
    the caller's context. With the fix, 20 runs of these 12 tests passed, with no leak report.
    Without it, each of 10 runs hung somewhere: 46 of the 120 tests timed out, on the worker
    (25), virtual-thread (17) and non-Vert.x (4) callers, in `collect`, `pipeTo` and
    `pipe().to` alike, and none on the event loop, where the consumer attached first every time.
    A scratch probe that labelled each test's order (a print in `ObjectStreamImpl`, not
    committed) matched them exactly: without the fix, the 22 of 60 tests in five runs where the
    close came first were the 22 that hung; with the fix, 34 of 120 in ten runs saw the close
    first, and all passed.
- **`S3ClientException.isRequestSent()`, `1.0.0-RC.3`** (owner decision, 2026-12-04): an
  `S3ClientException` means either that nothing was sent (an argument check, a closed client) or
  that the request was sent and the outcome is unknown (a lost connection, an idle timeout, a
  close during the request, an unreadable result). Only its message tells which today, for every
  operation: an R2 gap for the whole library, not only CopyObject. `isRequestSent()` tells them
  apart. It is additive, so it goes into `1.0.0-RC.3`, before `1.0.0`, not into `1.0.0-RC.2`.
- **The stalled-server stub, `1.0.0-RC.3`** (owner decision, 2026-12-04): on Vert.x 5.2.3 a
  paused HTTP server drops a paused request's pooled body buffers unreleased when the connection
  closes (Vert.x issue #6589, fixed by PR #6597, merged into the `5.2` branch on 2026-11-26 for
  5.2.4), so `StreamingUploadStubTest`'s stalled server is a paused TCP server, a test-only
  workaround. Checked on `5.2.4-SNAPSHOT` (build `5.2.4-20261204.064211-52`, built after PR #6597
  was merged) under paranoid leak detection, in a scratch copy: with a paused HTTP server again,
  the stalled-server test leaked nothing in four runs (on 5.2.3 it leaked in four of four), and the
  six stub suites passed. `1.0.0-RC.3` removes the workaround after the bump to 5.2.4, which
  carries the fix for #6589 (PR #6597), once the same two runs pass on the released 5.2.4. The
  same fix stops a paused object stream's read-ahead from leaking when its connection closes (see
  "Known issues").
- **`S3Client.create` on a closed `Vertx`, `1.0.0-RC.3`** (owner decision, 2026-12-05): it throws
  Vert.x's raw `RejectedExecutionException` ("event executor terminated"), as it already did in
  `1.0.0-RC.1` (checked in a scratch copy, before and after the `HttpClient`'s own scope). It
  should fail with a clear `IllegalStateException` instead.
- **Range metadata, `1.0.0-RC.3`, and conditional reads, `1.1.0`:** a service that relays HTTP
  range requests for a large object in a private bucket (for example a video read with seeking)
  needs a range on every read path, the response's range metadata before the body, and
  conditions that keep every range on one version of the object. A presigned GET URL that must
  stay short-lived can't serve a read that outlasts it.
  - `1.0.0-RC.3`, with the Vert.x 5.2.4 bump: ranges (`bytes=first-last`, `bytes=first-`,
    `bytes=-suffix`, one per request) validated before any request, on `getObjectStream` and,
    where it makes sense, the buffered `getObject`; the status (`200`, `206`), `Content-Range`
    (start, end, total), length, type, ETag, `Last-Modified` and `Accept-Ranges` before the body
    is read; a `416` distinguishable without parsing messages.
  - Also in `1.0.0-RC.3`: a read whose consumer disconnects is released and leaks nothing, and
    the docs say whether its connection is reused or closed; no total-request timeout cuts a
    multi-GB read, while an idle timeout still ends a stalled one; confirm that a presigned GET
    signs only `host`, so `Range` stays unsigned. Stub, Silo and Ceph tests, with any server
    difference recorded; ranged reads and a cancel mid-range in the soak; a manual section and a
    compiling example relaying a `Range` request to an `HttpServerResponse`.
  - `1.1.0`: `If-Match`, `If-None-Match`, `If-Modified-Since` and `If-Unmodified-Since` on
    `getObject`, `getObjectStream` and `headObject`, and `If-Range` on ranged reads, as S3
    defines them; `304`, `412` and an object changed between ranges distinguishable without
    parsing messages.
  - Status: a design covering both was proposed on 2026-12-04. It is revisited for `1.0.0-RC.3`
    once `1.0.0-RC.2` is released.

### Known issues (owner decision, 2026-12-04)
- **A reset request can keep its connection, and closing waits for it** (Vert.x 5.2.3; R1 and
  R4). Vert.x closes the connection of an HTTP/1.1 request reset while its bytes are still queued
  only once they are written, and `HttpClient.close()` and `shutdown(timeout)` leave a connection
  already closing alone. In this library, an upload that fails, or whose client is closed, while a
  part or file range is stuck that way (the server or the network stopped taking it) keeps its
  connection, and `close()`, an undeploy or `Vertx.close()` waits for it, until an idle timeout
  (`HttpClientOptions.setIdleTimeout`) or the server closes it.
  - Reproducer (plain Vert.x 5.2.3, no library code, kept outside the repository): a
    `java.net.ServerSocket` that accepts and never reads, 64 KiB socket buffers, a `PUT` with
    `Content-Length: 8388608` written as eight 1 MiB buffers, then `request.reset()` or
    `request.connection().close()`, then `HttpClient.close()`, or `request.reset()`, then
    `HttpClient.shutdown(2 s)`: the Future never completes and the socket stays open; with a 2 s
    idle timeout it completes after about 2 s. Undeploying the verticle that created the
    `HttpClient`, or closing Vert.x, after the reset doesn't complete either, and completes after
    about 2 s with the idle timeout. The same on Java 11, 21 and 25.
  - Upstream: Vert.x issue #6614 (https://github.com/eclipse-vertx/vert.x/issues/6614). Still
    present on `5.2.4-SNAPSHOT` (build `5.2.4-20261204.064211-52`, the `5.2` branch) and on
    `master` (`5.3.0-SNAPSHOT`, build `5.3.0-20261204.052759-124`), checked 2026-12-04: the
    reproducer gives the same output, and the code involved (`VertxConnection.writeClose`, its
    `ShutdownEvent` handling) is unchanged. A different bug from #6589 (fixed by PR #6597, which
    that `5.2.4-SNAPSHOT` build already includes).
  - In the library: no workaround. The docs require an idle timeout in production (the
    `close()` javadoc, the manual's "Transport options" and "Closing", the README's "Timeouts"
    and "Graceful shutdown"), AGENTS.md records the issue, and the stalled-server stub tests set a
    1 s idle timeout.
  - Removal: when a Vert.x release fixes #6614, the bump to that release runs the reproducer and
    the stalled-server tests without the idle timeout. Once they pass, the bump removes the docs'
    notes, the AGENTS.md entry, this entry and the tests' idle timeout.
- **A paused object stream's read-ahead leaks when its connection closes** (Vert.x 5.2.3; R4; owner
  decision, 2026-12-05; found while checking the docs' idle-timeout advice). Vert.x queues the
  messages it reads for a paused response, and 5.2.3 drops that queue unreleased when the connection
  closes (`VertxConnection.handleClosed`). So when an idle timeout, the server or the network closes
  the connection of a paused `S3ObjectStream`, the pooled buffers Vert.x had already read for it
  leak. `cancel()` leaks nothing: it resumes the response, so Vert.x drains the queue and releases
  every buffer.
  - Reproducer (a stub test in a scratch copy, not committed): a stub serves a 64 MiB object, and
    the stream, handed out paused, is never resumed; the client has a 1 s idle timeout. The stream
    fails after about 1 s ("The object stream failed: Connection was closed"), and paranoid leak
    detection reports six leaked buffers, decoded response content last touched by Vert.x's handler:
    in each of five runs on 5.2.3 (two of them with that test alone), in none of four on
    `5.2.4-SNAPSHOT` (build `5.2.4-20261204.064211-52`). Without the idle timeout the stream stays
    paused and open; paused for 2 s, then cancelled, it leaks nothing on either version. The server
    or the network closing the connection takes the same path (code reading; a probe in which the
    stub server closes the connection was inconclusive).
  - Upstream: the cause of Vert.x issue #6589 (https://github.com/eclipse-vertx/vert.x/issues/6589),
    fixed by PR #6597 (https://github.com/eclipse-vertx/vert.x/pull/6597), "A paused HTTP/1.x server
    request leaks pooled buffers when its connection closes", merged into the `5.2` branch on
    2026-11-26, for 5.2.4. Its one change to the main code, eight lines in
    `VertxConnection.handleClosed`, releases the queue, and `VertxConnection` serves clients and
    servers alike. 5.2.4 isn't released yet (Maven Central, checked 2026-12-05).
  - In the library: no workaround. The manual ("Streaming objects of any size") and the README
    ("Timeouts") state it where they require an idle timeout, and AGENTS.md records it. No
    committed test closes the connection of a paused object stream while body data is queued for
    it: on 5.2.3, the leak check would fail it.
  - Removal: the bump to 5.2.4 (`1.0.0-RC.3`) adds that test to the stub suites, under the leak
    check. Once it passes, the bump removes the docs' notes, the AGENTS.md entry and this entry.

### Fixed known issues
- **Undeploy and `Vertx.close()` could leave multipart uploads on the server** (found 2026-12-04;
  also in `1.0.0-RC.1`; R4; fixed in `1.0.0-RC.2`). The client's own close hook and its
  `HttpClient` were registered on the same context (or on the `Vertx`), and Vert.x's `CloseFuture`
  closes all of its hooks at once. So the aborts of the uploads in progress failed ("Client is
  closed", attached as suppressed), and their multipart uploads stayed on the server. Measured in a
  scratch copy, on all three threading models and on `Vertx.close()`: no abort reached the server,
  while with an explicit `close()` every one did. Fixed by the client owning its `HttpClient`'s
  lifecycle (owner decision, 2026-12-04): see "Known bug in `1.0.0-RC.1`: undeploy and
  `Vertx.close()` didn't abort uploads" under "Release sequence after 1.0.0-RC.1".

### Unreproduced build failure (2026-11-22, during step 4b)
One `mvn test` run (an incremental build: a clean main-only compile, then edited test files)
reported BUILD FAILURE without running any test, most likely in compilation; its output was lost
to a log filter. Not reproduced: 5 × `mvn clean verify` and 3 × the same incremental sequence all
passed, with full logs kept; the logs show no annotation-processor errors (e.g. "Attempt to
recreate a file") and the incremental runs did recompile. Recorded as a one-off; if a build fails
again, keep the full log.

### Phase 3 — step 3.6 findings (Silo `RELEASE.2026-11-12T00-00-00Z`, verified 2026-11-22)
- **ListMultipartUploads:** without a prefix, Silo lists every open upload, but it ignores
  `max-uploads` and `key-marker` (everything in one response, `IsTruncated=false`), so paging is
  covered by the stub tests only. A prefix only matches whole keys: `orphans/` finds nothing,
  `orphans/a.mp4` finds that upload. AWS matches the start of keys. The integration suite makes
  this an explicit expectation; the docs tell cleanup jobs to list without a prefix and filter.
- **AbortMultipartUpload** is idempotent on Silo: `204` for an unknown, aborted or completed
  upload, where AWS answers `404 NoSuchUpload`. `ListParts` after an abort is `404 NoSuchUpload`.
- **ListParts** pages correctly (`max-parts`, `NextPartNumberMarker`).
- **CompleteMultipartUpload** with a wrong ETag is `400 InvalidPart`.
- **Confirmed by the multipart suite (HTTP and HTTPS):** a presigned part URL for an aborted
  upload is `404 NoSuchUpload`; a part under 5 MiB other than the last is `400 EntityTooSmall` on
  completion; an unsorted part list is `400 InvalidPartOrder` (the client sorts, so this only
  shows without the sort); a signed per-part `Content-MD5` with other bytes is `400 BadDigest`.

### Ceph RGW test backend (owner decision, 2026-11-22)
- **Why:** DigitalOcean Spaces is built on Ceph RGW, and S3-compatible servers differ in ways that
  matter to this library (multipart listing prefixes and paging, abort replies, how a missing
  signed header is reported).
- **Image:** the official `quay.io/ceph/ceph`, pinned to `v20.2.5`; the all-in-one images
  (`ceph/demo`, `ceph/daemon`, `s3gw`) are no longer maintained. A test-only bootstrap script
  (a test resource, the container's entrypoint) starts a single-node RADOS cluster (one monitor,
  one memstore OSD) and one radosgw for HTTP and HTTPS, with a realm and a zonegroup named after
  the test region (`test-west-1`, which RGW then accepts as the LocationConstraint).
- **Measured (2026-11-22):** about 545 MB compressed (2.1 GB unpacked); ready in about 13 s once
  the image is present (the first start after a pull took about 3 minutes, once); about 150 MiB of
  memory; the Bucket, Object, Presign and Multipart suites over HTTP and HTTPS run in about 45 s.
- **Integration:** `CephContainer`, `CephBackend` and one JVM-wide container
  (`S3TestBackend.sharedCeph()`/`sharedCephTls()`); `*CephTest`/`*CephTlsTest` subclasses of the
  four shared suites, with AWS expectations except ListParts after an abort (`NoSuchKey`). Opt-in
  with `S3_TEST_CEPH=true`; skipped otherwise. Silo stays the default for regular runs.
- **Steps:** (1) backend and suites; (2) a separate CI job (`.github/workflows/ceph.yml`, manual
  trigger and weekly schedule, JDK 21), and `1.0.0-RC.1` gate 6 (the `1.0.0` gates become 7 and
  8); (3) docs: the Silo/Ceph/AWS behaviour table and the Spaces notes. GitHub runs scheduled and
  manually dispatched workflows from the default branch, so the job couldn't start before
  `revamping` was merged into `master` (2026-12-03).

### Server behaviour: Silo, Ceph RGW v20 and AWS (verified 2026-11-22)
Silo `RELEASE.2026-11-12T00-00-00Z` and Ceph RGW `v20.2.5` (single node, RADOS on memstore) were
checked with the shared suites and with `curl --aws-sigv4`; AWS is as documented and as the suites
expect by default. Each difference is an explicit expectation in the backend's subclasses.

| Behaviour | AWS | Silo | Ceph RGW v20 |
|---|---|---|---|
| ListMultipartUploads prefix | Matches the start of keys | Whole keys only | Start of keys |
| ListMultipartUploads paging | Pages | Doesn't page (everything at once) | Pages |
| Abort of an unknown or finished upload | `404 NoSuchUpload` | `204` | `404 NoSuchUpload` |
| ListParts after an abort | `404 NoSuchUpload` | `404 NoSuchUpload` | `404 NoSuchKey` |
| Part upload after an abort | `404 NoSuchUpload` | `404` | `404 NoSuchUpload` |
| Presigned request missing a signed header | `403 SignatureDoesNotMatch` | `400 AccessDenied` | `403 SignatureDoesNotMatch` |
| `LocationConstraint` | Must match the region | Accepted | Must equal the zonegroup name (else `400 InvalidLocationConstraint`) |
| Region in the SigV4 credential scope | Enforced | Enforced (`400 AuthorizationHeaderMalformed`) | Not enforced |
| `UNSIGNED-PAYLOAD` over HTTPS; signed payloads over HTTP | Accepted | Accepted | Accepted |
| Keys with `.`/`..` segments; a leading `/` | Stored as is; distinct keys | Rejected; `/` stripped | Stored as is; distinct keys |
| `BadDigest`, `InvalidPart`, `EntityTooSmall`, `InvalidPartOrder`, GET overrides | As documented | Same | Same |

Ceph RGW behaves like AWS almost everywhere Silo differs. Spaces runs its own Ceph version and
configuration, so gate 7 (the external profile against real Spaces) still decides, in particular
for the `LocationConstraint` against the region slug and ListObjectsV2 pagination.

### DigitalOcean Spaces notes (from the Spaces documentation, recorded 2026-11-22)
Library-relevant points; to be confirmed at gate 7 where testable.
- **CDN body limit:** the Spaces CDN endpoint accepts request bodies of at most 8100 KiB, so
  presigned uploads and multipart parts go to the origin endpoint
  (`<region>.digitaloceanspaces.com`). The manual says so for `publicEndpoint` and part sizes.
- **Addressing:** Spaces documents virtual-hosted-style addressing; the manual's and README's Spaces
  examples set `setPathStyleAccess(false)`. Path-style stays the library default, which every
  S3-compatible server supports.
- **`503 SlowDown`:** Spaces limits request rates and answers `503 SlowDown`, with guidance to
  retry with backoff. The library has no retry framework (non-goal): the manual tells applications
  to retry idempotent requests with exponential backoff and jitter.
- **ListObjectsV2 pagination:** the Spaces documentation lists a known issue with ListObjectsV2
  pagination; the manual documents `startAfter` (the last key of the previous page) as the fallback
  for listings without a delimiter. No helper is added (the caller pages).
- **Incomplete multipart uploads** are deleted automatically after 30 days on Spaces; the manual
  still recommends a cleanup job with `listMultipartUploads`, which works on every server.

### Phase 6 — release checklist
The release gates are in "1.0.0 release gates" at the top of this file. This checklist holds
the concrete steps.
- [x] For `1.0.0-RC.1`: remove the "being rewritten" WARNING banner from the manual
  (`src/main/asciidoc/index.adoc`) and the "under active development" WARNING from `README.adoc`.
- [x] Gate 3: a "Running in Kubernetes" section in `README.adoc`: memory limits and why large
  objects must be streamed, pool sizing, closing the client on graceful shutdown, and the
  presigner's public vs internal endpoint. Buffer memory is up to about 16 MiB per concurrent
  `putObject(ReadStream)` upload (two 8 MiB parts): size pod memory for the expected concurrency.
  `putFile` streams file ranges and needs only a few chunks per upload.
- [x] Gate 3: a migration note from `object-storage-client` 0.4.x: new coordinates and package;
  the old API is replaced, not migrated.
- [x] Release `1.0.0-RC.1` (the owner; the same steps for every release, 0 and 1 only once):
  0. Before the first release, check the repository's secrets: `SONATYPE_NEXUS_USERNAME` and
     `SONATYPE_NEXUS_PASSWORD` must hold a Central Portal user token; `GPG_PRIVATE_KEY` and
     `MAVEN_GPG_PASSPHRASE` must be set. The GPG public key must be on a public key server.
  1. Rename the GitHub repository to `vertx-s3-client`, the name the pom's `url` and `scm` already
     use; GitHub redirects the old name. Point the README's CI badge and links at it.
  2. Make the release commit: the pom's `version` and the README's dependency snippets become
     the release version (here `1.0.0-RC.1`).
     - The manual takes `${maven.version}` from the pom, and the `User-Agent` version is filtered
       from it at build time.
     - The 8-hour soak (gate 5) runs on this commit. If it ran on an earlier commit instead,
       nothing under `src` may differ: `git diff <soaked commit> HEAD -- src` is empty.
  3. Once the soak passes, merge the branch into `master`, keeping the commits (a merge commit or a
     fast-forward, not a squash). CI's snapshot deploy skips a version without `-SNAPSHOT`.
  4. Dispatch the `Ceph RGW` workflow (gate 6) and the `Release dry run` workflow on `master`, and
     wait for both to pass. The dry run signs and bundles the release with the real secrets, but
     doesn't upload it.
  5. Tag the release commit `v<version>` and push the tag. CI tests it, checks that the tag is `v`
     followed by the pom's version, then runs `mvn deploy -Prelease` on JDK 11, which signs,
     uploads to the Central Portal and waits for validation.
     - Nothing is published automatically (`autoPublish` is off): publish the validated deployment
       in the Central Portal.
  6. Create a GitHub release from the tag, marked as a pre-release for a release candidate. The
     GitHub releases are the release notes; there is no CHANGELOG (owner decision, 2026-12-03).
  7. Set the pom back to `1.0.0-SNAPSHOT` on a branch; the README keeps the released version.
     - Pushes to `master` then deploy snapshots to the Central Portal (snapshots are enabled for
       the namespace).

  `1.0.0-RC.1` was released on 2026-12-03:
  - `revamping` was fast-forwarded into `master` (its pull request, #42, shows as merged), and the
    repository was renamed to `vertx-s3-client`.
  - The tag `v1.0.0-RC.1` is on the commit "Release 1.0.0-RC.1", the commit the 8-hour soak ran on
    (see "Gate 5 — soak"). The GitHub release is a pre-release.
  - Step 4 wasn't done: the `Ceph RGW` workflow hadn't run when the tag was pushed, so gate 6
    rests on the local run of the same code (see "Gate 6 — Ceph RGW suites").
  - CI's release job signed and uploaded the bundle, then failed while it waited for validation:
    `central-publishing-maven-plugin` 0.7.0 couldn't read the `warnings` field the Central
    Portal's status response now carries (`UnrecognizedPropertyException`). The owner published
    the deployment manually in the Central Portal. A re-run of the job then failed with
    "Component ... already exists", as expected once a version is published. The plugin is now
    0.12.0, which reads that field and ignores unknown ones (since 0.11.0).
  - Step 7 is the commit "Clean up the build and CI after 1.0.0-RC.1", with the plugin bump and
    the CI changes the owner asked for (releases from `v*` tags only, the tag checked against the
    pom's version, `actions/checkout@v7` and `actions/setup-java@v6`, job names without "OSSRH",
    the `Release dry run` workflow).
  - On 2026-12-03, with step 7 and the two commits after it on `master`, all three workflows passed
    on its tip, the commit "Leave inline TLS key material out of S3ClientOptions.toJson()":
    - CI #190, on the push: the tests on JDK 11 and 21, and the deploy of `1.0.0-SNAPSHOT` to the
      Central Portal's snapshot repository.
    - `Release dry run` #1, dispatched: it signed `1.0.0-SNAPSHOT` with the real key and verified
      every staged signature. The version is a snapshot, so it made no bundle.
    - `Ceph RGW` #1, dispatched: the workflow's first run, the suites on JDK 21.
  - Signing and the snapshot deploy are thus proven with `actions/setup-java@v6`, which leaves the
    GPG passphrase out of `settings.xml`: maven-gpg-plugin reads `MAVEN_GPG_PASSPHRASE` itself.
- [ ] Release `1.0.0-RC.2`, CopyObject on Vert.x 5.2.3 (owner decision, 2026-12-04), by steps 2
  to 7 above: the release commit, its 8-hour soak (gate 5), the `Ceph RGW` and `Release dry run`
  workflows on `master`, the tag `v1.0.0-RC.2`, publishing.
- [ ] Release `1.0.0-RC.3` after the Vert.x 5.2.4 bump, the range metadata and
  `S3ClientException.isRequestSent()`, with its own 8-hour soak (gate 5), by steps 2 to 7 above.
- [ ] Publish the generated manual (e.g. GitHub Pages, from `mvn -DskipTests package site`) and
  link it from the README's "Documentation" section instead of the manual's source.
- [x] Gate 6 for `1.0.0-RC.1`: the Ceph suites green locally (2026-11-26, and 2026-12-02 on its
  code), which the gate allows; the `Ceph RGW` workflow hadn't run yet.
- [ ] Gate 6 for `1.0.0-RC.2` (required for each release candidate): the `Ceph RGW` workflow is
  green on `master`. Its first run (#1) passed on 2026-12-03, on the commits after `1.0.0-RC.1`;
  dispatch it again on the release commit before tagging `v1.0.0-RC.2` (step 4).
- [ ] Gate 7 (required for `1.0.0`, not for the release candidates): run the external profile
  against real Spaces, in both addressing styles:
  ```
  export S3_ENDPOINT=https://<region>.digitaloceanspaces.com
  export S3_REGION=<region>
  export S3_ACCESS_KEY=<key>
  read -rs S3_SECRET_KEY && export S3_SECRET_KEY
  mvn test -Dtest='S3Client*ExternalTest' -Dsurefire.failIfNoSpecifiedTests=false
  S3_PATH_STYLE=false mvn test -Dtest='S3Client*ExternalTest' -Dsurefire.failIfNoSpecifiedTests=false
  unset S3_ENDPOINT S3_REGION S3_ACCESS_KEY S3_SECRET_KEY
  ```
  Unverified until then: LocationConstraint, UNSIGNED-PAYLOAD on Spaces, virtual-hosted addressing, dot-segment and leading-slash key behavior, the presign options (how a missing signed header is reported, `BadDigest`, GET response overrides), multipart uploads (ListMultipartUploads prefix matching and paging, a second abort, ListParts after an abort, `EntityTooSmall`/`InvalidPart`/`BadDigest`), the `LocationConstraint` against the region slug (e.g. `nyc3`), ListObjectsV2 pagination (a known issue in the Spaces documentation; see "DigitalOcean Spaces notes"), and `503 SlowDown` under load.

## Decision questions for you (answer before Phase 1)
1. **Coordinates/package:** keep groupId `io.github.emadalblueshi`, root package `io.github.emadalblueshi.vertx.s3`, module `io.github.emadalblueshi.vertx.s3`? (alt: `io.github.emadalblueshi.s3`)
2. **Minimum Java:** 21 (I recommend it: needed for virtual-thread verticle tests, plus records, sealed exceptions, `HexFormat`) or 17? And should CI also test 25?
3. **Internal Vert.x APIs:** allow `ContextInternal`/`PromiseInternal`/close hooks, confined to `impl` (I recommend it), or public API only (no close hooks)?
4. **Large-payload signing:** default to signed payloads with incremental part hashing plus `executeBlocking` above a threshold for big Buffers (I recommend it), or `UNSIGNED-PAYLOAD` over HTTPS by default? Is `aws-chunked` streaming signing wanted at all?
5. **Module layout:** a single module (I recommend it), or core plus a separate `vertx-s3-client-testing` module with the MinIO container helpers?
6. **XML:** drop Jackson for JDK StAX (I recommend it), or keep Jackson XML with versions aligned to the BOM?
7. **Transport:** HttpClient directly (I recommend it), or keep WebClient?
8. **Codegen:** keep `@DataObject` + `@JsonGen` converters for options (I recommend it), or hand-write `toJson`/`fromJson`?

---

## Step 4 — Files to write on approval (nothing else; no commit)

### `AGENTS.md`
*History: the first draft, superseded by `AGENTS.md` at the repository root.*

Items marked *(pending decision)* use my recommended defaults until you answer the questions above.

````markdown
# AGENTS.md — vertx-s3-client

## Purpose
Asynchronous, idiomatic Vert.x 5 client for Amazon S3 and S3-compatible storage
(e.g. DigitalOcean Spaces; MinIO for local dev/tests).

**Rename in progress:** formerly `object-storage-client`
(`io.github.emadalblueshi.objectstorage.client`). The old API is being replaced, not
migrated; backward compatibility is NOT a goal. Do not add code to the old package.

## Tech stack
- Java 21 *(pending decision)*, Maven
- Vert.x 5.2.x (`vertx-core`, `HttpClient`) *(transport pending decision)*
- `vertx-codegen` (`@DataObject` / `@JsonGen`) for options classes, provided scope
- Tests: JUnit 5, `vertx-junit5`, Testcontainers (MinIO)

## Coordinates & layout *(pending decision)*
- Maven: `io.github.emadalblueshi:vertx-s3-client`
- Module: `io.github.emadalblueshi.vertx.s3` (exports the API package only)
- `io.github.emadalblueshi.vertx.s3` — public API (client interface, options, results, exceptions)
- `io.github.emadalblueshi.vertx.s3.impl` — internals (signer, transport, XML, streams). Never exported.

## Commands
- Compile: `mvn -q -DskipTests compile`
- Unit + integration tests: `mvn verify` (needs a running Docker for Testcontainers)
- Single test: `mvn test -Dtest=ClassName#method`
- Format check: `mvn spotless:check` (once configured)

## Vert.x rules (NON-NEGOTIABLE)
1. **Future-only public API** (Vert.x 5 style). No callback overloads, no
   `CompletableFuture`, no blocking methods in the public API.
2. **Context capture:** every public async method captures the caller's context at call
   time (`vertx.getOrCreateContext()`; `ContextInternal` only inside `impl`, where justified)
   and completes its Future ON THAT CONTEXT, whether the caller is an event loop, a worker,
   or a virtual-thread verticle. Never use an unbound `Promise.promise()` for a result that
   crosses an async boundary.
3. **Streams:** `ReadStream`/`WriteStream` handlers (`handler`, `endHandler`,
   `exceptionHandler`, `drainHandler`) run on the owning context, with real backpressure
   (`pause`/`resume`/`fetch`, `pipeTo`). Pause any user-supplied stream BEFORE the first
   async step. Never emit while paused.
4. **Never block the event loop:** no blocking file I/O (use `FileSystem`/`AsyncFile`),
   no `*Blocking` calls, no heavy inline CPU. Hash large payloads incrementally per chunk or
   via `executeBlocking`, or use an unsigned/streaming payload strategy.
5. **No own threads, executors, or static `Vertx`.** The client is bound to the `Vertx`
   passed in. `close()` returns `Future<Void>`. A client created inside a verticle is
   closed when that context closes (close hook).
6. **Prefer Vert.x primitives:** `HttpClient`, `Buffer`, `Future` composition
   (`compose`, `transform`, `eventually`, `recover`), Vert.x timers for retries/timeouts,
   JsonObject-backed options classes with a copy constructor plus `toJson`/`fromJson`.
7. Public async methods never throw; validation failures return a failed Future.

## S3 conventions
- Path-style and virtual-hosted-style are both supported. The endpoint is a URI, the region is required
  (no magic defaults). A separate public endpoint is allowed for presigned URLs.
- SigV4: sorted, RFC 3986-encoded canonical query; S3 single-encoded path; Host includes
  a non-default port; never sign the stale `Authorization` header; request options are immutable
  per call and never mutated by the client.
- Multipart: abort on every failure path; close every opened `AsyncFile`; an empty or small body
  uses a single PutObject.
- Don't send AWS-only trailing checksums by default. They must work against Spaces/MinIO.
- Errors map to the library's `S3Exception` hierarchy (HTTP status, S3 code, requestId);
  handle bodiless (HEAD) and non-XML error responses.

## Security
- Never log credentials, `Authorization`, `x-amz-security-token`, or presigned URLs.
- Options `toJson()`/`toString()` must not expose the secret key.
- XML parsing has DTDs and external entities disabled.
- No default credentials; fail fast when they are missing.

## Testing rules
- vertx-junit5. Integration tests run against MinIO via Testcontainers (pinned image tag).
- Every public async operation has a context test: from an **event-loop verticle**, a
  **worker verticle**, and a **virtual-thread verticle**, assert that
  `Vertx.currentContext()` inside every callback / Future completion is the same instance as
  the context captured before the call.
- Streaming tests cover backpressure (slow consumer), empty stream, exact part-size multiples,
  failures, and abort.
- The signer has unit tests against the AWS SigV4 test vectors (no Docker).
- No `*Blocking` calls on event-loop threads in tests. Tests are independent (no ordering, no
  shared static client state across test classes).

## Branch & commit conventions
- Work on feature branches off `revamping` (or `master` after the merge). Never commit to `master` directly.
- Small, focused commits, imperative subject (≤72 chars), body explains why.
- Mark breaking API changes with `BREAKING:` in the commit body.

## Do / Don't for AI agents
**Do**
- Read this file and the relevant code before editing. Keep changes scoped to the task.
- Add or adjust tests (including context tests) with every behavior change. Run `mvn verify`.
- Prefer deleting dead code over preserving it. There are no compatibility obligations.
- Ask before adding a dependency, using a new `io.vertx.core.internal` API, or changing
  public API shape.

**Don't**
- Don't introduce callbacks, `CompletableFuture`, blocking calls, threads, executors,
  or static state.
- Don't use WebClient/web-client `impl` classes or other non-`internal` Vert.x impl packages.
- Don't commit, push, tag, or release unless explicitly asked.
- Don't commit secrets, real endpoints, or large binary fixtures. Generate test data at runtime.
- Don't edit generated sources (`*Converter.java`).
````

---

## Verification (after writing the file)
- `git status` shows only `AGENTS.md` as untracked; nothing is committed.
- The repo build is unaffected: `mvn -q -DskipTests compile` still passes.
