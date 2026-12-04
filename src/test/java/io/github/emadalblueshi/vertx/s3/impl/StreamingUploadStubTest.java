package io.github.emadalblueshi.vertx.s3.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

import io.github.emadalblueshi.vertx.s3.NettyLeakCheck;
import io.github.emadalblueshi.vertx.s3.S3Client;
import io.github.emadalblueshi.vertx.s3.S3ClientException;
import io.github.emadalblueshi.vertx.s3.S3ClientOptions;
import io.github.emadalblueshi.vertx.s3.S3Credentials;
import io.github.emadalblueshi.vertx.s3.S3PutObjectOptions;
import io.github.emadalblueshi.vertx.s3.S3ServiceException;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VerticleBase;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.AsyncFile;
import io.vertx.core.file.OpenOptions;
import io.vertx.core.http.HttpClientConfig;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.metrics.MetricsOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.spi.VertxMetricsFactory;
import io.vertx.core.spi.metrics.ClientMetrics;
import io.vertx.core.spi.metrics.HttpClientMetrics;
import io.vertx.core.spi.metrics.VertxMetrics;
import io.vertx.core.spi.observability.HttpRequest;
import io.vertx.core.spi.observability.HttpResponse;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

/**
 * Streamed uploads against a local HTTP stub, with 4-byte parts and a {@link ScriptedReadStream}
 * source on its own context: which requests are sent (single PutObject or multipart), when the
 * source is paused and resumed, and how failures abort the upload. The order of events is
 * controlled explicitly: the stub can withhold a reply until the test releases it, and the test
 * waits for the source to be paused or resumed.
 */
@ExtendWith(NettyLeakCheck.class)
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StreamingUploadStubTest {

  private static final String CREATED = "<InitiateMultipartUploadResult><UploadId>up-1</UploadId></InitiateMultipartUploadResult>";
  private static final String COMPLETED = "<CompleteMultipartUploadResult><ETag>\"etag-final\"</ETag></CompleteMultipartUploadResult>";

  private Vertx vertx;
  private HttpServer http;
  private final AtomicReference<Function<Captured, Future<Reply>>> responder = new AtomicReference<>();
  private final List<Captured> requests = Collections.synchronizedList(new ArrayList<>());
  /** Completed when a request whose description starts with the key arrives. */
  private final Map<String, Promise<Captured>> arrivals = new ConcurrentHashMap<>();

  @BeforeAll
  void startStub(Vertx vertx, VertxTestContext testContext) {
    this.vertx = vertx;
    vertx.createHttpServer().requestHandler(this::handle).listen(0, "localhost")
      .onComplete(testContext.succeeding(server -> {
        http = server;
        testContext.completeNow();
      }));
  }

  @AfterAll
  void stopStub(VertxTestContext testContext) {
    http.close().onComplete(testContext.succeedingThenComplete());
  }

  @BeforeEach
  void reset() {
    requests.clear();
    arrivals.clear();
    responder.set(StreamingUploadStubTest::s3);
  }

  private void handle(HttpServerRequest request) {
    request.body().onSuccess(body -> {
      Captured captured = new Captured(request.method(), request.uri(),
        MultiMap.caseInsensitiveMultiMap().addAll(request.headers()), body);
      requests.add(captured);
      arrivals.forEach((prefix, promise) -> {
        if (captured.describe().startsWith(prefix)) {
          promise.tryComplete(captured);
        }
      });
      responder.get().apply(captured).onSuccess(reply -> {
        reply.headers.forEach(request.response()::putHeader);
        request.response().setStatusCode(reply.status).end(reply.body);
      });
    });
  }

  /** A well-behaved S3: answers every request at once. */
  private static Future<Reply> s3(Captured c) {
    if (c.method == HttpMethod.POST && c.uri.endsWith("?uploads=")) {
      return Future.succeededFuture(new Reply(200, CREATED));
    }
    if (c.method == HttpMethod.PUT && c.uri.contains("partNumber=")) {
      return Future.succeededFuture(new Reply(200, "").header("ETag", "\"etag-" + c.query("partNumber") + "\""));
    }
    if (c.method == HttpMethod.POST && c.uri.contains("uploadId=")) {
      return Future.succeededFuture(new Reply(200, COMPLETED));
    }
    if (c.method == HttpMethod.DELETE) {
      return Future.succeededFuture(new Reply(204, ""));
    }
    if (c.method == HttpMethod.PUT) {
      return Future.succeededFuture(new Reply(200, "").header("ETag", "\"etag-single\""));
    }
    return Future.succeededFuture(new Reply(500, "unexpected request"));
  }

  // --- single PutObject or multipart ---------------------------------------------------------------

  @Test
  void emptyStreamIsOneEmptyPutObject(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    source.end();
    upload.onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
      assertEquals("\"etag-single\"", etag);
      assertEquals(List.of("PUT /bucket/k "), descriptions());
      assertEquals("0", requests.get(0).headers.get("Content-Length"));
      testContext.completeNow();
    })));
  }

  @Test
  void streamWithinOnePartIsOnePutObjectWithItsHashAndOptions(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, new S3PutObjectOptions().setContentType("text/plain"), 4);
    source.emit("ab").compose(v -> source.emit("c")).compose(v -> source.end());
    upload.onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
      assertEquals(List.of("PUT /bucket/k abc"), descriptions());
      assertEquals("text/plain", requests.get(0).headers.get("Content-Type"));
      // Over plain HTTP the body is signed with its SHA-256, computed as the chunks arrived
      assertEquals(HashUtil.sha256Hex("abc".getBytes()), requests.get(0).headers.get("x-amz-content-sha256"));
      testContext.completeNow();
    })));
  }

  /** A full part is only shipped when more bytes follow: exactly one part's worth is still a single PutObject. */
  @Test
  void exactlyOnePartIsOnePutObject(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    source.emit("abcd").compose(v -> source.end());
    upload.onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
      assertEquals(List.of("PUT /bucket/k abcd"), descriptions());
      testContext.completeNow();
    })));
  }

  @Test
  void onePartAndOneByteIsAMultipartUpload(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, new S3PutObjectOptions().setContentType("video/mp4"), 4);
    source.emit("abcd").compose(v -> source.emit("e")).compose(v -> source.end());
    upload.onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
      assertEquals("\"etag-final\"", etag);
      assertEquals(List.of("POST /bucket/k?uploads= ", "PUT /bucket/k?partNumber=1&uploadId=up-1 abcd",
        "PUT /bucket/k?partNumber=2&uploadId=up-1 e", "POST /bucket/k?uploadId=up-1 "), descriptionsWithoutBodies(3));
      assertEquals("video/mp4", requests.get(0).headers.get("Content-Type"));
      assertEquals(HashUtil.sha256Hex("abcd".getBytes()), requests.get(1).headers.get("x-amz-content-sha256"));
      String complete = requests.get(3).body.toString();
      assertTrue(complete.contains("<Part><PartNumber>1</PartNumber><ETag>\"etag-1\"</ETag></Part>"
        + "<Part><PartNumber>2</PartNumber><ETag>\"etag-2\"</ETag></Part>"), complete);
      testContext.completeNow();
    })));
  }

  /** An exact multiple of the part size, even in one chunk, gives full parts and no empty last part. */
  @Test
  void exactMultipleOfThePartSizeHasNoEmptyPart(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    source.emit("abcdefgh").compose(v -> source.end());
    upload.onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
      assertEquals(List.of("POST /bucket/k?uploads= ", "PUT /bucket/k?partNumber=1&uploadId=up-1 abcd",
        "PUT /bucket/k?partNumber=2&uploadId=up-1 efgh", "POST /bucket/k?uploadId=up-1 "), descriptionsWithoutBodies(3));
      testContext.completeNow();
    })));
  }

  // --- backpressure --------------------------------------------------------------------------------

  /**
   * One part uploads while the next one fills; once that one is full and another byte arrives, the
   * source is paused until the upload finishes, then resumed.
   */
  @Test
  void sourceIsPausedWhileAFullPartWaitsForTheUploadInFlight(VertxTestContext testContext) {
    Promise<Reply> part1Reply = Promise.promise();
    responder.set(c -> c.describe().startsWith("PUT /bucket/k?partNumber=1&") ? part1Reply.future() : s3(c));
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    source.whenResumed()
      .compose(v -> source.emit("abcd"))
      .compose(v -> source.emit("efgh"))
      .compose(v -> part1Sent)
      .compose(v -> {
        testContext.verify(() -> assertFalse(source.isPaused(), "part 1 in flight, part 2 filling: still reading"));
        return source.emit("i");
      })
      .compose(v -> source.whenPaused())
      .compose(v -> {
        testContext.verify(() -> assertEquals(1, partRequests().size(), "part 2 waits for part 1"));
        part1Reply.complete(new Reply(200, "").header("ETag", "\"etag-1\""));
        return source.whenResumed();
      })
      .compose(v -> source.end())
      .compose(v -> upload)
      .onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
        assertEquals(List.of("abcd", "efgh", "i"), partRequests().stream().map(c -> c.body.toString()).collect(Collectors.toList()));
        assertEquals("\"etag-final\"", etag);
        testContext.completeNow();
      })));
  }

  // --- failures ------------------------------------------------------------------------------------

  @Test
  void sourceFailureBeforeTheFirstPartSendsNothing(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    RuntimeException boom = new RuntimeException("source failed");
    source.emit("ab").compose(v -> source.fail(boom));
    upload.onComplete(testContext.failing(e -> testContext.verify(() -> {
      assertSame(boom, e);
      assertEquals(List.of(), descriptions());
      assertTrue(source.isPaused());
      testContext.completeNow();
    })));
  }

  @Test
  void sourceFailureDuringAMultipartUploadAbortsIt(VertxTestContext testContext) {
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    RuntimeException boom = new RuntimeException("source failed");
    source.emit("abcd").compose(v -> source.emit("ef")).compose(v -> part1Sent).compose(v -> source.fail(boom));
    upload.onComplete(testContext.failing(e -> testContext.verify(() -> {
      assertSame(boom, e);
      List<String> sent = descriptionsWithoutBodies(Integer.MAX_VALUE);
      assertEquals("DELETE /bucket/k?uploadId=up-1 ", sent.get(sent.size() - 1));
      assertFalse(sent.stream().anyMatch(d -> d.startsWith("POST /bucket/k?uploadId=")), "never completed: " + sent);
      testContext.completeNow();
    })));
  }

  @Test
  void partFailureAbortsAndAFailedAbortIsAttached(VertxTestContext testContext) {
    responder.set(c -> c.describe().startsWith("PUT /bucket/k?partNumber=2&")
      ? Future.succeededFuture(new Reply(500, "<Error><Code>InternalError</Code><Message>part</Message></Error>"))
      : c.method == HttpMethod.DELETE
        ? Future.succeededFuture(new Reply(500, "<Error><Code>InternalError</Code><Message>abort</Message></Error>"))
        : s3(c));
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    source.emit("abcd").compose(v -> source.emit("efgh")).compose(v -> source.emit("i"));
    upload.onComplete(testContext.failing(e -> testContext.verify(() -> {
      S3ServiceException part = assertInstanceOf(S3ServiceException.class, e);
      assertEquals("InternalError: part (HTTP 500 Internal Server Error)", part.getMessage());
      assertEquals(1, part.getSuppressed().length);
      assertTrue(part.getSuppressed()[0].getMessage().startsWith("InternalError: abort"), part.getSuppressed()[0].getMessage());
      assertTrue(descriptions().contains("DELETE /bucket/k?uploadId=up-1 "), descriptions().toString());
      testContext.completeNow();
    })));
  }

  /** An error inside the 200 response of CompleteMultipartUpload also aborts the upload. */
  @Test
  void completionFailureAborts(VertxTestContext testContext) {
    responder.set(c -> c.method == HttpMethod.POST && c.uri.contains("uploadId=")
      ? Future.succeededFuture(new Reply(200, "<Error><Code>InternalError</Code><Message>late</Message></Error>"))
      : s3(c));
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4);
    source.emit("abcde").compose(v -> source.end());
    upload.onComplete(testContext.failing(e -> testContext.verify(() -> {
      assertEquals(200, assertInstanceOf(S3ServiceException.class, e).getStatusCode());
      List<String> sent = descriptionsWithoutBodies(Integer.MAX_VALUE);
      assertEquals("DELETE /bucket/k?uploadId=up-1 ", sent.get(sent.size() - 1));
      testContext.completeNow();
    })));
  }

  @Test
  void streamOverThePartLimitFailsAndAborts(VertxTestContext testContext) {
    ScriptedReadStream source = source();
    Future<String> upload = upload(client(), source, null, 4, 2);
    source.emit("abcdefghijklm");
    upload.onComplete(testContext.failing(e -> testContext.verify(() -> {
      assertInstanceOf(S3ClientException.class, e);
      assertEquals("A streamed upload is limited to 2 parts of 4 bytes (8 bytes); upload a larger file with putFile",
        e.getMessage());
      assertEquals(2, partRequests().size());
      List<String> sent = descriptionsWithoutBodies(Integer.MAX_VALUE);
      assertEquals("DELETE /bucket/k?uploadId=up-1 ", sent.get(sent.size() - 1));
      assertTrue(source.isPaused());
      testContext.completeNow();
    })));
  }

  /**
   * Closing the client resets a streamed part in flight instead of waiting for it, so the upload is
   * aborted before the transport closes: here the server never answers the part.
   */
  @Test
  void closingTheClientResetsThePartInFlightAndAborts(VertxTestContext testContext) {
    responder.set(c -> c.describe().startsWith("PUT /bucket/k?partNumber=1&") ? Promise.<Reply>promise().future() : s3(c));
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    S3Client client = client();
    ScriptedReadStream source = source();
    Future<String> upload = upload(client, source, null, 4);
    source.emit("abcd").compose(v -> source.emit("e")).compose(v -> part1Sent).compose(v -> client.close())
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        assertTrue(abortSent.succeeded(), "aborted before the close completed");
        assertTrue(upload.failed());
        assertEquals("The S3 client was closed during the upload", upload.cause().getMessage());
        assertEquals(0, upload.cause().getSuppressed().length, "the abort succeeded");
        testContext.completeNow();
      })));
  }

  @Test
  void invalidArgumentsLeaveTheStreamPausedAndUnread(VertxTestContext testContext) {
    S3Client client = client();
    ScriptedReadStream source = source();
    client.putObject("Bad_Bucket", "k", source).onComplete(testContext.failing(e -> testContext.verify(() -> {
      assertInstanceOf(S3ClientException.class, e);
      assertTrue(source.isPaused());
      assertFalse(source.handlerSet(), "never read");
      assertEquals(List.of(), descriptions());
      testContext.completeNow();
    })));
  }

  // --- files: each part streamed from its own file range -----------------------------------------

  @Test
  void smallFileIsOnePutObjectAndEveryHandleIsClosed(VertxTestContext testContext) {
    RecordingOpener opener = new RecordingOpener();
    tempFile("abc")
      .compose(path -> client().putFile("bucket", "k", path, null, 4, 2, opener))
      .onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
        assertEquals("\"etag-single\"", etag);
        assertEquals(List.of("PUT /bucket/k abc"), descriptions());
        assertEquals("3", requests.get(0).headers.get("Content-Length"));
        // Over plain HTTP the range is read twice: hashed, then sent
        assertEquals(HashUtil.sha256Hex("abc".getBytes()), requests.get(0).headers.get("x-amz-content-sha256"));
        assertTrue(opener.opened.get() > 1, "a check, then a handle per pass");
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  /** The part size comes from the file's length: 10 bytes in at most 2 parts of a multiple of 4 bytes is 8 + 2. */
  @Test
  void largerFileUsesPartsSizedFromItsLength(VertxTestContext testContext) {
    RecordingOpener opener = new RecordingOpener();
    tempFile("abcdefghij")
      .compose(path -> client().putFile("bucket", "k", path, new S3PutObjectOptions().setContentType("video/mp4"), 4, 2, opener))
      .onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
        assertEquals("\"etag-final\"", etag);
        assertEquals(Map.of("1", "abcdefgh", "2", "ij"), partBodies());
        assertEquals("video/mp4", requests.get(0).headers.get("Content-Type"));
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  @Test
  void eachPartHasItsExactLengthAndRangeHash(VertxTestContext testContext) {
    tempFile("abcdefghij")
      .compose(path -> client().putFile("bucket", "k", path, null, 4, 3, new RecordingOpener()))
      .onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
        assertEquals(Map.of("1", "abcd", "2", "efgh", "3", "ij"), partBodies());
        for (Captured part : partRequests()) {
          assertEquals(Integer.toString(part.body.length()), part.headers.get("Content-Length"));
          assertEquals(HashUtil.sha256Hex(part.body.getBytes()), part.headers.get("x-amz-content-sha256"));
        }
        String complete = requests.get(requests.size() - 1).body.toString();
        assertTrue(complete.indexOf("<PartNumber>1<") < complete.indexOf("<PartNumber>2<")
          && complete.indexOf("<PartNumber>2<") < complete.indexOf("<PartNumber>3<"), complete);
        testContext.completeNow();
      })));
  }

  /**
   * Two parts stream at once; the third starts only when one of them is done. Parts are launched in
   * one go, each opening its hash handle at once, so the opens are counted deterministically: a
   * check, then a hash and a send handle for each part started.
   */
  @Test
  void atMostTwoPartsAreInFlight(VertxTestContext testContext) {
    RecordingOpener opener = new RecordingOpener();
    Promise<Reply> part1Reply = Promise.promise();
    Promise<Reply> part2Reply = Promise.promise();
    responder.set(c -> c.describe().startsWith("PUT /bucket/k?partNumber=1&") ? part1Reply.future()
      : c.describe().startsWith("PUT /bucket/k?partNumber=2&") ? part2Reply.future() : s3(c));
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    Future<Captured> part2Sent = arrival("PUT /bucket/k?partNumber=2&");
    Future<Captured> part3Sent = arrival("PUT /bucket/k?partNumber=3&");
    Future<String> upload = tempFile("abcdefghijkl")
      .compose(path -> client().putFile("bucket", "k", path, null, 4, 3, opener));
    Future.all(part1Sent, part2Sent)
      .compose(v -> {
        testContext.verify(() -> {
          assertFalse(part3Sent.isComplete(), "a third part while two are in flight");
          assertEquals(5, opener.opened.get(), "the check, and a hash and a send handle for parts 1 and 2 only");
        });
        part1Reply.complete(new Reply(200, "").header("ETag", "\"etag-1\""));
        return part3Sent;
      })
      .compose(v -> {
        part2Reply.complete(new Reply(200, "").header("ETag", "\"etag-2\""));
        return upload;
      })
      .onComplete(testContext.succeeding(etag -> testContext.verify(() -> {
        assertEquals(Map.of("1", "abcd", "2", "efgh", "3", "ijkl"), partBodies());
        testContext.completeNow();
      })));
  }

  @Test
  void failedFileUploadAbortsAndClosesEveryHandle(VertxTestContext testContext) {
    responder.set(c -> c.describe().startsWith("PUT /bucket/k?partNumber=2&")
      ? Future.succeededFuture(new Reply(500, "<Error><Code>InternalError</Code><Message>part</Message></Error>"))
      : s3(c));
    RecordingOpener opener = new RecordingOpener();
    tempFile("abcdefghij")
      .compose(path -> client().putFile("bucket", "k", path, null, 4, 2, opener))
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        assertEquals(500, assertInstanceOf(S3ServiceException.class, e).getStatusCode());
        assertTrue(descriptions().contains("DELETE /bucket/k?uploadId=up-1 "), descriptions().toString());
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  /** A file that shrinks during the upload fails it: a range reads short. */
  @Test
  void shrinkingFileFailsAndAborts(VertxTestContext testContext) {
    RecordingOpener opener = new RecordingOpener() {
      @Override
      public Future<AsyncFile> apply(String path) {
        // The third open is part 2's hash pass: the file shrinks just before
        return opened.get() == 2 ? vertx.fileSystem().truncate(path, 6).compose(v -> super.apply(path)) : super.apply(path);
      }
    };
    tempFile("abcdefghijkl")
      .compose(path -> client().putFile("bucket", "k", path, null, 4, 3, opener))
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        assertInstanceOf(S3ClientException.class, e);
        assertEquals("The file changed during the upload: 4 bytes expected at offset 4, 2 read", e.getMessage());
        assertTrue(descriptions().contains("DELETE /bucket/k?uploadId=up-1 "), descriptions().toString());
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  /** Closing the client resets the parts in flight, then aborts the upload. */
  @Test
  void closingTheClientResetsTheFilePartsAndAborts(VertxTestContext testContext) {
    responder.set(c -> c.uri.contains("partNumber=") ? Promise.<Reply>promise().future() : s3(c));
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    Future<Captured> part2Sent = arrival("PUT /bucket/k?partNumber=2&");
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    RecordingOpener opener = new RecordingOpener();
    S3ClientImpl client = client();
    Future<String> upload = tempFile("abcdefghijkl").compose(path -> client.putFile("bucket", "k", path, null, 4, 3, opener));
    Future.all(part1Sent, part2Sent)
      .compose(v -> client.close())
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        assertTrue(abortSent.succeeded(), "aborted before the close completed");
        assertTrue(upload.failed());
        assertEquals("The S3 client was closed during the upload", upload.cause().getMessage());
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  /**
   * An abort the server never answers holds closing the client for the close grace at most
   * (shortened here): the transport is then closed, which fails the abort, attached to the upload's
   * failure as suppressed. The abort is sent, because a part failed, before the client closes.
   */
  @Test
  void anUnansweredAbortHoldsTheCloseForTheGraceAtMost(VertxTestContext testContext) {
    responder.set(StreamingUploadStubTest::partFailsAndAbortHangs);
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    RecordingOpener opener = new RecordingOpener();
    S3ClientImpl client = new S3ClientImpl(vertx, stubOptions(), 50);
    Future<String> upload = tempFile("abcdefghijkl").compose(path -> client.putFile("bucket", "k", path, null, 4, 3, opener));
    abortSent
      .compose(v -> client.close())
      .compose(v -> upload.transform(ar -> Future.<Void>succeededFuture()))
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        assertFailedWithUnfinishedAbort(upload);
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  @Test
  void undeployDuringAnUnansweredAbortCompletesOnAnEventLoop(VertxTestContext testContext) {
    undeployDuringAnUnansweredAbort(ThreadingModel.EVENT_LOOP, testContext);
  }

  @Test
  void undeployDuringAnUnansweredAbortCompletesOnAWorker(VertxTestContext testContext) {
    undeployDuringAnUnansweredAbort(ThreadingModel.WORKER, testContext);
  }

  @Test
  @Tag("virtual-threads")
  void undeployDuringAnUnansweredAbortCompletesOnAVirtualThread(VertxTestContext testContext) {
    undeployDuringAnUnansweredAbort(ThreadingModel.VIRTUAL_THREAD, testContext);
  }

  /**
   * Undeploying the verticle that created the client while its abort is unanswered completes on
   * every threading model once the close grace (shortened here) has passed: the transport is then
   * closed, which ends the abort, attached to the upload's failure as suppressed.
   */
  private void undeployDuringAnUnansweredAbort(ThreadingModel threadingModel, VertxTestContext testContext) {
    responder.set(StreamingUploadStubTest::partFailsAndAbortHangs);
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    RecordingOpener opener = new RecordingOpener();
    Promise<String> upload = Promise.promise();
    tempFile("abcdefghijkl")
      .compose(path -> vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() throws Exception {
          new S3ClientImpl(vertx, stubOptions(), 50).putFile("bucket", "k", path, null, 4, 3, opener).onComplete(upload);
          return super.start();
        }
      }, new DeploymentOptions().setThreadingModel(threadingModel)))
      .compose(id -> abortSent.compose(v -> vertx.undeploy(id)))
      .compose(v -> upload.future().transform(ar -> Future.<Void>succeededFuture()))
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        assertFailedWithUnfinishedAbort(upload.future());
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  /**
   * Closing the client in a verticle that is then undeployed within the close grace (shortened
   * here) still ends the close at the grace: the grace is a Vert.x {@code Timer}, which the
   * undeploy doesn't cancel. A {@code setTimer} timer would be cancelled with the verticle's
   * context, and the close would wait for the unanswered abort forever. Both calls are made in one
   * task on the verticle's event loop, so the stop and context close that the undeploy queues on
   * that event loop run before the grace timer can, whatever the timing. The undeploy doesn't wait
   * for the close, because an explicit close unregisters the client from its verticle first.
   */
  @Test
  void closingInAVerticleUndeployedWithinTheGraceEndsAtTheGrace(VertxTestContext testContext) {
    long grace = 50;
    responder.set(StreamingUploadStubTest::partFailsAndAbortHangs);
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    RecordingOpener opener = new RecordingOpener();
    AtomicReference<S3ClientImpl> client = new AtomicReference<>();
    AtomicReference<Context> verticleContext = new AtomicReference<>();
    Promise<String> upload = Promise.promise();
    AtomicLong closeNanos = new AtomicLong();
    tempFile("abcdefghijkl")
      .compose(path -> vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() throws Exception {
          verticleContext.set(context);
          client.set(new S3ClientImpl(vertx, stubOptions(), grace));
          client.get().putFile("bucket", "k", path, null, 4, 3, opener).onComplete(upload);
          return super.start();
        }
      }))
      .compose(id -> abortSent.map(sent -> id))
      .compose(id -> {
        Promise<Void> closedAndUndeployed = Promise.promise();
        verticleContext.get().runOnContext(v -> {
          long start = System.nanoTime();
          Future<Void> closed = client.get().close().andThen(ar -> closeNanos.set(System.nanoTime() - start));
          Future<Void> undeployed = vertx.undeploy(id);
          Future.all(closed, undeployed).<Void>mapEmpty().onComplete(closedAndUndeployed);
        });
        return closedAndUndeployed.future();
      })
      .compose(v -> upload.future().transform(ar -> Future.<Void>succeededFuture()))
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        long closeMillis = TimeUnit.NANOSECONDS.toMillis(closeNanos.get());
        assertTrue(closeMillis >= grace, () -> "the close ended at the grace, not after " + closeMillis + " ms");
        assertTrue(client.get().transport().isClosed(), "the transport is closed, with its scope");
        assertFailedWithUnfinishedAbort(upload.future());
        assertEquals(opener.opened.get(), opener.closed.get());
        testContext.completeNow();
      })));
  }

  /** Part 1 fails at once; part 2 and the abort are never answered. */
  private static Future<Reply> partFailsAndAbortHangs(Captured c) {
    if (c.describe().startsWith("PUT /bucket/k?partNumber=1&")) {
      return Future.succeededFuture(new Reply(500, "<Error><Code>InternalError</Code></Error>"));
    }
    return c.method == HttpMethod.DELETE || c.uri.contains("partNumber=") ? Promise.<Reply>promise().future() : s3(c);
  }

  /** The upload failed with part 1's error, and the abort, cut off by the close, is attached to it. */
  private static void assertFailedWithUnfinishedAbort(Future<String> upload) {
    S3ServiceException failure = assertInstanceOf(S3ServiceException.class, upload.cause());
    assertEquals("InternalError", failure.getErrorCode());
    assertEquals(1, failure.getSuppressed().length, "the abort's failure");
    assertInstanceOf(S3ClientException.class, failure.getSuppressed()[0]);
  }

  /**
   * Memory stays at a few chunks: against a server that stops reading, the 64 MiB range is paused
   * long before it has been read, because nothing but the sockets and the write queue hold it.
   * Closing the client then completes, and every file handle is closed. The server is a TCP server
   * that pauses every connection: an HTTP server holding a paused request's body in pooled buffers
   * drops them without releasing them when the connection closes, which Netty's leak detection
   * reports (Vert.x 5.2.3).
   * <p>
   * The socket buffers are fixed, so the client's socket, the server's socket and the paused server
   * hold less than {@link #STALL_HELD} together, and the file is read in chunks of
   * {@link #STALL_CHUNK}, more than that: from the first chunk on, bytes stay queued in the client,
   * whatever the timing. Closing the client resets the request, and Vert.x 5.2.3 closes the
   * connection of a request reset with bytes queued only once they are written, which never happens
   * here: the client's idle timeout closes it, and {@code close()} completes then (a known issue,
   * see "Known issues" in {@code docs/REVAMP_PLAN.md}). The idle timeout may also fire before the
   * client is closed, even before the file pauses: the test waits for the file to pause or be
   * closed, and every check holds in either order.
   */
  @Test
  void aStalledServerPausesTheFileInsteadOfBuffering(VertxTestContext testContext) {
    int size = 64 * 1024 * 1024;
    RecordingOpener opener = new RecordingOpener(vertx, STALL_CHUNK);
    stalledServer(vertx)
      .compose(server -> tempFile(new byte[size]).compose(path -> {
        S3ClientImpl client = stalledClient(vertx, server.actualPort());
        Future<String> upload = client.putFile("bucket", "k", path, null, 128 * 1024 * 1024, 2, opener);
        return opener.stopped.future()
          .compose(v -> client.close())
          .compose(v -> upload.transform(ar -> Future.<Void>succeededFuture()))
          .onSuccess(v -> testContext.verify(() -> {
            assertTrue(opener.readWhenStopped.get() < size / 2,
              "read " + opener.readWhenStopped.get() + " of " + size + " bytes before pausing");
            assertInstanceOf(S3ClientException.class, upload.cause());
            assertEquals(opener.opened.get(), opener.closed.get(), "file handles closed");
          }))
          .eventually(() -> server.close());
      }))
      .onComplete(testContext.succeedingThenComplete());
  }

  /**
   * Closing the client during an upload stuck on a server that stopped reading completes and
   * releases the upload's connection, counted through Vert.x's metrics SPI, and its file handles.
   * Same server, buffers, chunks and idle timeout as
   * {@link #aStalledServerPausesTheFileInsteadOfBuffering}, and the same two orders: the idle
   * timeout closes the connection while {@code close()} waits for it, or before. Vert.x reports a
   * closed connection to the metrics once Netty reports its channel inactive, which can be after
   * {@code close()} has completed, so the test waits for the report. The metered {@code Vertx} is
   * closed last, and its close Future is listened to directly: it completes on a thread of its own,
   * after the instance's contexts are gone.
   */
  @Test
  void closingTheClientReleasesTheConnectionOfAStalledUpload(VertxTestContext testContext) {
    ConnectionCount connections = new ConnectionCount();
    Vertx metered = Vertx.builder().with(new VertxOptions().setMetricsOptions(new MetricsOptions().setEnabled(true)))
      .withMetrics(connections).build();
    RecordingOpener opener = new RecordingOpener(metered, STALL_CHUNK);
    stalledServer(metered)
      .compose(server -> tempFile(new byte[64 * 1024 * 1024]).compose(path -> {
        S3ClientImpl client = stalledClient(metered, server.actualPort());
        Future<String> upload = client.putFile("bucket", "k", path, null, 128 * 1024 * 1024, 2, opener);
        return opener.stopped.future()
          .compose(v -> client.close())
          .compose(v -> upload.transform(ar -> connections.allClosed.future()))
          .onSuccess(v -> testContext.verify(() -> {
            assertEquals(1, connections.opened.get(), "connections opened");
            assertEquals(0, connections.open.get(), "connections open");
            assertInstanceOf(S3ClientException.class, upload.cause());
            assertEquals(opener.opened.get(), opener.closed.get(), "file handles closed");
          }))
          .eventually(() -> server.close());
      }))
      .onComplete(outcome -> metered.close().onComplete(closed -> {
        if (outcome.failed()) {
          testContext.failNow(outcome.cause());
        } else if (closed.failed()) {
          testContext.failNow(closed.cause());
        } else {
          testContext.completeNow();
        }
      }));
  }

  /** The client's socket send buffer in the stalled-server tests. */
  private static final int STALL_CLIENT_BUFFER = 64 * 1024;
  /** The server's socket receive buffer in the stalled-server tests, also the most it reads at a time. */
  private static final int STALL_SERVER_BUFFER = 4 * 1024;
  /**
   * More than the client's socket, the server's socket and the paused server hold together in the
   * stalled-server tests: twice each socket buffer (Linux doubles the size asked for), and the
   * reads a paused Vert.x server still queues before it stops reading (16 of at most
   * {@link #STALL_SERVER_BUFFER}), about 200 KiB in all.
   */
  private static final int STALL_HELD = 512 * 1024;
  /** File chunk size for the stalled-server tests: more than {@link #STALL_HELD}. */
  private static final int STALL_CHUNK = 1024 * 1024;
  /**
   * The client's idle timeout in the stalled-server tests, in seconds: it closes the connection of
   * a request reset with bytes queued, which Vert.x 5.2.3 doesn't close otherwise.
   */
  private static final int STALL_IDLE_TIMEOUT_SECONDS = 1;

  /** A TCP server that pauses every connection, so it stops reading at once, with a fixed receive buffer. */
  private static Future<NetServer> stalledServer(Vertx vertx) {
    return vertx.createNetServer(new NetServerOptions().setReceiveBufferSize(STALL_SERVER_BUFFER))
      .connectHandler(NetSocket::pause).listen(0, "localhost");
  }

  private static S3ClientImpl stalledClient(Vertx vertx, int port) {
    return (S3ClientImpl) S3Client.create(vertx, new S3ClientOptions()
      .setEndpoint("http://localhost:" + port).setRegion("test-west-1")
      .setCredentials(new S3Credentials("AKIDEXAMPLE", "secret"))
      .setHttpClientOptions(new HttpClientOptions().setSendBufferSize(STALL_CLIENT_BUFFER)
        .setIdleTimeout(STALL_IDLE_TIMEOUT_SECONDS).setIdleTimeoutUnit(TimeUnit.SECONDS)));
  }

  /** Counts the HTTP client connections opened and still open, through Vert.x's metrics SPI. */
  private static final class ConnectionCount implements VertxMetricsFactory {
    final AtomicInteger opened = new AtomicInteger();
    final AtomicInteger open = new AtomicInteger();
    /** Completed once no connection is open any more, after one was. */
    final Promise<Void> allClosed = Promise.promise();

    @Override
    public VertxMetrics metrics(VertxOptions options) {
      return new VertxMetrics() {
        @Override
        public HttpClientMetrics<?, ?> createHttpClientMetrics(HttpClientConfig config) {
          return new HttpClientMetrics<Object, Object>() {
            @Override
            public ClientMetrics<Object, HttpRequest, HttpResponse> createEndpointMetrics(SocketAddress remoteAddress,
                                                                                         int maxPoolSize) {
              return new ClientMetrics<Object, HttpRequest, HttpResponse>() {
                @Override
                public void connected() {
                  opened.incrementAndGet();
                  open.incrementAndGet();
                }

                @Override
                public void disconnected() {
                  if (open.decrementAndGet() == 0) {
                    allClosed.tryComplete();
                  }
                }
              };
            }
          };
        }
      };
    }
  }

  @Test
  void missingFileOrDirectoryFailsWithoutOpeningOrSending(VertxTestContext testContext) {
    RecordingOpener opener = new RecordingOpener();
    S3ClientImpl client = client();
    client.putFile("bucket", "k", "/no/such/file-" + System.nanoTime(), null, 4, 2, opener)
      .transform(missing -> {
        testContext.verify(() -> {
          assertInstanceOf(S3ClientException.class, missing.cause());
          assertTrue(missing.cause().getMessage().startsWith("Cannot read the file /no/such/file-"), missing.cause().getMessage());
        });
        return vertx.fileSystem().createTempDirectory("vertx-s3-dir-");
      })
      .compose(dir -> client.putFile("bucket", "k", dir, null, 4, 2, opener).transform(Future::succeededFuture)
        .compose(directory -> vertx.fileSystem().delete(dir).map(directory)))
      .onComplete(testContext.succeeding(directory -> testContext.verify(() -> {
        assertInstanceOf(S3ClientException.class, directory.cause());
        assertTrue(directory.cause().getMessage().startsWith("Not a regular file: "), directory.cause().getMessage());
        assertEquals(0, opener.opened.get());
        assertEquals(List.of(), descriptions());
        testContext.completeNow();
      })));
  }

  @Test
  void invalidArgumentsFailBeforeTheFileIsRead(VertxTestContext testContext) {
    RecordingOpener opener = new RecordingOpener();
    client().putFile("Bad_Bucket", "k", "/etc/hostname", null, 4, 2, opener)
      .compose(none -> client().putFile("bucket", "k", "", null, 4, 2, opener))
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        assertInstanceOf(S3ClientException.class, e);
        assertEquals(0, opener.opened.get());
        assertEquals(List.of(), descriptions());
        testContext.completeNow();
      })));
  }

  // --- undeploy and Vert.x close -------------------------------------------------------------------
  // The client's HTTP client is registered with a scope of its own, so undeploying the verticle
  // that created the client, or closing Vert.x, closes the client while its HTTP client is still
  // open, and the uploads in progress are aborted. These five tests are part of the internal API
  // re-check on every Vert.x bump (AGENTS.md).

  @Test
  void undeployAbortsTheUploadInProgressOnAnEventLoop(VertxTestContext testContext) {
    undeployAbortsTheUploadInProgress(ThreadingModel.EVENT_LOOP, testContext);
  }

  @Test
  void undeployAbortsTheUploadInProgressOnAWorker(VertxTestContext testContext) {
    undeployAbortsTheUploadInProgress(ThreadingModel.WORKER, testContext);
  }

  @Test
  @Tag("virtual-threads")
  void undeployAbortsTheUploadInProgressOnAVirtualThread(VertxTestContext testContext) {
    undeployAbortsTheUploadInProgress(ThreadingModel.VIRTUAL_THREAD, testContext);
  }

  /**
   * Undeploying the verticle that created the client aborts its streamed upload in progress, as
   * closing the client does: the abort reaches the server and succeeds, and the client's transport
   * is closed once the undeploy has completed.
   */
  private void undeployAbortsTheUploadInProgress(ThreadingModel threadingModel, VertxTestContext testContext) {
    responder.set(StreamingUploadStubTest::partOneHangs);
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    AtomicReference<S3ClientImpl> client = new AtomicReference<>();
    AtomicReference<ScriptedReadStream> source = new AtomicReference<>();
    Promise<String> upload = Promise.promise();
    vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() throws Exception {
          client.set(new S3ClientImpl(vertx, stubOptions()));
          source.set(new ScriptedReadStream(context));
          upload(client.get(), source.get(), null, 4).onComplete(upload);
          return super.start();
        }
      }, new DeploymentOptions().setThreadingModel(threadingModel))
      .compose(id -> source.get().emit("abcd").compose(v -> source.get().emit("e")).compose(v -> part1Sent)
        .compose(v -> vertx.undeploy(id)))
      .compose(v -> upload.future().transform(ar -> Future.<Void>succeededFuture()))
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        assertTrue(client.get().transport().isClosed(), "the transport is closed");
        assertAbortedOnClose(upload.future(), abortSent);
        testContext.completeNow();
      })));
  }

  /**
   * Closing Vert.x undeploys the verticle that created the client, which aborts its streamed
   * upload in progress: the abort reaches the server and succeeds, and the client's transport is
   * closed. The checks run when {@code Vertx.close()} has completed, on its own thread: the closed
   * instance can no longer deliver Future callbacks.
   */
  @Test
  void closingVertxAbortsTheUploadOfAClientCreatedInAVerticle(VertxTestContext testContext) {
    responder.set(StreamingUploadStubTest::partOneHangs);
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    Vertx other = Vertx.vertx();
    AtomicReference<S3ClientImpl> client = new AtomicReference<>();
    AtomicReference<ScriptedReadStream> source = new AtomicReference<>();
    Promise<String> upload = Promise.promise();
    other.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() throws Exception {
          client.set(new S3ClientImpl(vertx, stubOptions()));
          source.set(new ScriptedReadStream(context));
          upload(client.get(), source.get(), null, 4).onComplete(upload);
          return super.start();
        }
      })
      .compose(id -> source.get().emit("abcd").compose(v -> source.get().emit("e")).compose(v -> part1Sent))
      .onComplete(sent -> other.close().onComplete(closed -> testContext.verify(() -> {
        assertTrue(sent.succeeded(), "part 1 sent");
        assertTrue(closed.succeeded(), "Vert.x closed");
        assertTrue(client.get().transport().isClosed(), "the transport is closed");
        assertAbortedOnClose(upload.future(), abortSent);
        testContext.completeNow();
      })));
  }

  /**
   * Closing Vert.x closes a client created outside any verticle, which aborts its streamed upload
   * in progress: the abort reaches the server and succeeds, and the client's transport is closed.
   */
  @Test
  void closingVertxAbortsTheUploadOfAClientCreatedOutsideAVerticle(VertxTestContext testContext) {
    responder.set(StreamingUploadStubTest::partOneHangs);
    Future<Captured> part1Sent = arrival("PUT /bucket/k?partNumber=1&");
    Future<Captured> abortSent = arrival("DELETE /bucket/k?uploadId=up-1");
    Vertx other = Vertx.vertx();
    S3ClientImpl client = new S3ClientImpl(other, stubOptions());
    ScriptedReadStream source = new ScriptedReadStream(other.getOrCreateContext());
    Future<String> upload = upload(client, source, null, 4);
    source.emit("abcd").compose(v -> source.emit("e")).compose(v -> part1Sent)
      .onComplete(sent -> other.close().onComplete(closed -> testContext.verify(() -> {
        assertTrue(sent.succeeded(), "part 1 sent");
        assertTrue(closed.succeeded(), "Vert.x closed");
        assertTrue(client.transport().isClosed(), "the transport is closed");
        assertAbortedOnClose(upload, abortSent);
        testContext.completeNow();
      })));
  }

  /** Part 1 is never answered; everything else, the abort included, is answered at once. */
  private static Future<Reply> partOneHangs(Captured c) {
    return c.describe().startsWith("PUT /bucket/k?partNumber=1&") ? Promise.<Reply>promise().future() : s3(c);
  }

  /** The upload failed because its client closed; its abort reached the server and succeeded. */
  private static void assertAbortedOnClose(Future<String> upload, Future<Captured> abortSent) {
    assertTrue(abortSent.succeeded(), "the abort reached the server");
    assertTrue(upload.failed(), "the upload failed");
    S3ClientException failure = assertInstanceOf(S3ClientException.class, upload.cause());
    assertEquals("The S3 client was closed during the upload", failure.getMessage());
    assertEquals(0, failure.getSuppressed().length, () -> "the abort failed: " + failure.getSuppressed()[0]);
  }

  // --- helpers -------------------------------------------------------------------------------------

  /** A temporary file with {@code content}, deleted when the JVM exits. */
  private Future<String> tempFile(String content) {
    return tempFile(content.getBytes());
  }

  private Future<String> tempFile(byte[] content) {
    return vertx.fileSystem().createTempFile("vertx-s3-upload-", ".bin")
      .compose(path -> {
        new java.io.File(path).deleteOnExit();
        return vertx.fileSystem().writeFile(path, Buffer.buffer(content)).map(path);
      });
  }

  /** The bodies of the part requests, by part number. */
  private Map<String, String> partBodies() {
    return partRequests().stream().collect(Collectors.toMap(c -> c.query("partNumber"), c -> c.body.toString()));
  }

  /**
   * Opens files for reading like the client does, and records opens, closes, and (per handle) the
   * bytes delivered before its first pause after data: the transport's backpressure pause.
   */
  private class RecordingOpener implements Function<String, Future<AsyncFile>> {
    final AtomicInteger opened = new AtomicInteger();
    final AtomicInteger closed = new AtomicInteger();
    /**
     * Completed the first time a handle the upload paused stops reading: when it is paused after
     * reading something, or closed. That is a handle streaming a range; the one hashing a range
     * over plain HTTP is never paused.
     */
    final Promise<Void> stopped = Promise.promise();
    /** The bytes that handle had read when it stopped, or {@code -1}. */
    final AtomicLong readWhenStopped = new AtomicLong(-1);
    /** The Vert.x instance that opens the handles. */
    private final Vertx files;
    /** The read buffer size of every handle, or {@code 0} for Vert.x's default. */
    private final int readBufferSize;

    RecordingOpener() {
      this(vertx, 0);
    }

    RecordingOpener(Vertx files, int readBufferSize) {
      this.files = files;
      this.readBufferSize = readBufferSize;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Future<AsyncFile> apply(String path) {
      opened.incrementAndGet();
      return files.fileSystem().open(path, new OpenOptions().setRead(true).setWrite(false).setCreate(false))
        .map(file -> {
          if (readBufferSize > 0) {
            file.setReadBufferSize(readBufferSize);
          }
          AtomicLong read = new AtomicLong();
          AtomicBoolean paused = new AtomicBoolean();
          return (AsyncFile) Proxy.newProxyInstance(AsyncFile.class.getClassLoader(), new Class<?>[] {AsyncFile.class},
            (proxy, method, args) -> {
              Object[] actual = args;
              if (method.getName().equals("close") && method.getParameterCount() == 0) {
                closed.incrementAndGet();
                if (paused.get()) {
                  stop(read.get());
                }
              } else if (method.getName().equals("handler") && args[0] != null) {
                Handler<Buffer> handler = (Handler<Buffer>) args[0];
                actual = new Object[] {(Handler<Buffer>) chunk -> {
                  read.addAndGet(chunk.length());
                  handler.handle(chunk);
                }};
              } else if (method.getName().equals("pause")) {
                paused.set(true);
                if (read.get() > 0) {
                  stop(read.get());
                }
              }
              Object result = method.invoke(file, actual);
              return result == file ? proxy : result;
            });
        });
    }

    private void stop(long read) {
      if (readWhenStopped.compareAndSet(-1, read)) {
        stopped.tryComplete();
      }
    }
  }


  private S3ClientImpl client() {
    return (S3ClientImpl) S3Client.create(vertx, stubOptions());
  }

  private S3ClientOptions stubOptions() {
    return new S3ClientOptions()
      .setEndpoint("http://localhost:" + http.actualPort())
      .setRegion("test-west-1")
      .setCredentials(new S3Credentials("AKIDEXAMPLE", "secret"));
  }

  /** A source owned by its own context, unlike the caller's. */
  private ScriptedReadStream source() {
    return new ScriptedReadStream(vertx.getOrCreateContext());
  }

  private Future<String> upload(S3Client client, ScriptedReadStream source, S3PutObjectOptions options, int partSize) {
    return upload(client, source, options, partSize, MultipartRequests.MAX_PARTS);
  }

  private Future<String> upload(S3Client client, ScriptedReadStream source, S3PutObjectOptions options, int partSize,
                                int maxParts) {
    return ((S3ClientImpl) client).putObject("bucket", "k", source, options, partSize, maxParts);
  }

  private Future<Captured> arrival(String prefix) {
    Promise<Captured> promise = Promise.promise();
    arrivals.put(prefix, promise);
    return promise.future();
  }

  private List<String> descriptions() {
    synchronized (requests) {
      return requests.stream().map(Captured::describe).collect(Collectors.toList());
    }
  }

  /** The descriptions, with bodies only for the first {@code withBodies} requests. */
  private List<String> descriptionsWithoutBodies(int withBodies) {
    synchronized (requests) {
      List<String> out = new ArrayList<>();
      for (int i = 0; i < requests.size(); i++) {
        Captured c = requests.get(i);
        out.add(i < withBodies && c.method == HttpMethod.PUT ? c.describe() : c.method + " " + c.uri + " ");
      }
      return out;
    }
  }

  private List<Captured> partRequests() {
    synchronized (requests) {
      return requests.stream().filter(c -> c.uri.contains("partNumber=")).collect(Collectors.toList());
    }
  }

  private static final class Captured {
    final HttpMethod method;
    final String uri;
    final MultiMap headers;
    final Buffer body;

    Captured(HttpMethod method, String uri, MultiMap headers, Buffer body) {
      this.method = method;
      this.uri = uri;
      this.headers = headers;
      this.body = body;
    }

    String describe() {
      return method + " " + uri + " " + body;
    }

    String query(String name) {
      return uri.replaceAll(".*[?&]" + name + "=([^&]*).*", "$1");
    }
  }

  private static final class Reply {
    final int status;
    final String body;
    final Map<String, String> headers = new java.util.LinkedHashMap<>();

    Reply(int status, String body) {
      this.status = status;
      this.body = body;
    }

    Reply header(String name, String value) {
      headers.put(name, value);
      return this;
    }
  }
}
