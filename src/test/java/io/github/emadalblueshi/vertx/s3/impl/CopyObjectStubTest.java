package io.github.emadalblueshi.vertx.s3.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

import io.github.emadalblueshi.vertx.s3.NettyLeakCheck;
import io.github.emadalblueshi.vertx.s3.S3Client;
import io.github.emadalblueshi.vertx.s3.S3ClientException;
import io.github.emadalblueshi.vertx.s3.S3ClientOptions;
import io.github.emadalblueshi.vertx.s3.S3CopyObjectOptions;
import io.github.emadalblueshi.vertx.s3.S3CopyObjectResult;
import io.github.emadalblueshi.vertx.s3.S3Credentials;
import io.github.emadalblueshi.vertx.s3.S3MetadataDirective;
import io.github.emadalblueshi.vertx.s3.S3ServiceException;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.VerticleBase;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.PoolOptions;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

/**
 * CopyObject against a local HTTP stub: what goes on the wire (the encoded, signed copy source),
 * the result, the error inside a 200 response, malformed results, error responses, checks that
 * fail before any request, the pooled connection's reuse, and an in-flight copy ended by close,
 * undeploy or a lost connection. Against real servers, see the copy integration suites.
 */
@ExtendWith(NettyLeakCheck.class)
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CopyObjectStubTest {

  private static final String RESULT = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<CopyObjectResult "
    + "xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><LastModified>2026-12-04T12:46:05.834Z</LastModified>"
    + "<ETag>&quot;0123abcd&quot;</ETag></CopyObjectResult>";
  private static final String NO_SUCH_KEY = "<Error><Code>NoSuchKey</Code><Message>The specified key does not exist."
    + "</Message><Key>missing.bin</Key><BucketName>src</BucketName><RequestId>r-404</RequestId></Error>";
  private static final String INTERNAL_ERROR = "\n   \n<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Code>"
    + "InternalError</Code><Message>We encountered an internal error. Please try again.</Message><RequestId>req-9"
    + "</RequestId></Error>";
  private static final Pattern SIGNED_HEADERS = Pattern.compile("SignedHeaders=([^,]+)");

  private Vertx vertx;
  private HttpServer http;
  private final AtomicReference<Function<Captured, Reply>> responder = new AtomicReference<>();
  private final List<Captured> requests = Collections.synchronizedList(new ArrayList<>());
  private final Set<HttpConnection> connections =
    Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  /** Completed when the stub has read a request; replaced before each test. */
  private final AtomicReference<Promise<Void>> arrived = new AtomicReference<>();
  /** Completed when the stub sees a connection close; replaced before each test. */
  private final AtomicReference<Promise<Void>> connectionClosed = new AtomicReference<>();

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
    connections.clear();
    arrived.set(Promise.promise());
    connectionClosed.set(Promise.promise());
    responder.set(c -> new Reply(500, "unexpected request"));
  }

  private void handle(HttpServerRequest request) {
    Promise<Void> closed = connectionClosed.get();
    connections.add(request.connection());
    request.connection().closeHandler(v -> closed.tryComplete());
    request.body().onSuccess(body -> {
      Captured captured = new Captured(request.method(), request.uri(),
        MultiMap.caseInsensitiveMultiMap().addAll(request.headers()), body);
      requests.add(captured);
      Reply reply = responder.get().apply(captured);
      arrived.get().tryComplete();
      if (reply.withheld) {
        return; // no response, until the client goes away
      }
      if (reply.closeConnection) {
        request.connection().close();
        return;
      }
      HttpServerResponse response = request.response().setStatusCode(reply.status);
      if (!reply.inPieces) {
        response.end(reply.body);
        return;
      }
      // As a server that pads its answer while it works: whitespace first, then the document
      response.setChunked(true);
      Buffer document = Buffer.buffer(reply.body);
      for (int i = 0; i < document.length(); i += 16) {
        response.write(document.slice(i, Math.min(document.length(), i + 16)));
      }
      response.end();
    });
  }

  // --- what goes on the wire ---------------------------------------------------------------------

  @Test
  void copySendsASignedPutNamingTheEncodedSource(VertxTestContext testContext) {
    responder.set(c -> new Reply(200, RESULT));
    S3Client client = client();
    client.copyObject("src", "dir/a b+c%d?.txt", "dst", "copies/a b.txt")
      .eventually(client::close)
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        assertEquals("\"0123abcd\"", result.getEtag());
        assertEquals(Instant.parse("2026-12-04T12:46:05.834Z"), result.getLastModified());
        Captured c = requests.get(0);
        assertEquals(HttpMethod.PUT, c.method);
        assertEquals("/dst/copies/a%20b.txt", c.uri);
        assertEquals("/src/dir/a%20b%2Bc%25d%3F.txt", c.headers.get("x-amz-copy-source"));
        assertNull(c.headers.get("x-amz-metadata-directive"), "COPY is S3's default");
        assertNull(c.headers.get("Content-Type"));
        assertEquals("0", c.headers.get("Content-Length"));
        assertEquals(0, c.body.length());
        assertEquals("host;x-amz-content-sha256;x-amz-copy-source;x-amz-date", signedHeaders(c));
        testContext.completeNow();
      })));
  }

  @Test
  void replaceSendsTheDirectiveContentTypeAndMetadataSigned(VertxTestContext testContext) {
    responder.set(c -> new Reply(200, RESULT));
    S3Client client = client();
    client.copyObject("bucket", "k", "bucket", "k", new S3CopyObjectOptions()
        .setMetadataDirective(S3MetadataDirective.REPLACE).setContentType("video/mp4").putUserMetadata("Title", "Clip"))
      .eventually(client::close)
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        Captured c = requests.get(0);
        assertEquals("/bucket/k", c.uri);
        assertEquals("/bucket/k", c.headers.get("x-amz-copy-source"));
        assertEquals("REPLACE", c.headers.get("x-amz-metadata-directive"));
        assertEquals("video/mp4", c.headers.get("Content-Type"));
        assertEquals("Clip", c.headers.get("x-amz-meta-title"));
        assertEquals("content-type;host;x-amz-content-sha256;x-amz-copy-source;x-amz-date;x-amz-meta-title;"
          + "x-amz-metadata-directive", signedHeaders(c));
        testContext.completeNow();
      })));
  }

  // --- results and failures ----------------------------------------------------------------------

  /** S3 can fail a copy after starting a 200 response; here the body also arrives in pieces. */
  @Test
  void errorInsideA200ResponseFailsAsAServiceException(VertxTestContext testContext) {
    responder.set(c -> new Reply(200, INTERNAL_ERROR).inPieces());
    S3Client client = client();
    client.copyObject("src", "a", "dst", "b")
      .eventually(client::close)
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        S3ServiceException service = assertInstanceOf(S3ServiceException.class, e);
        assertEquals(200, service.getStatusCode());
        assertEquals("InternalError", service.getErrorCode());
        assertEquals("req-9", service.getRequestId());
        testContext.completeNow();
      })));
  }

  @Test
  void resultPaddedWithWhitespaceSucceeds(VertxTestContext testContext) {
    responder.set(c -> new Reply(200, "  \n \n" + RESULT).inPieces());
    S3Client client = client();
    client.copyObject("src", "a", "dst", "b")
      .eventually(client::close)
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        assertEquals("\"0123abcd\"", result.getEtag());
        testContext.completeNow();
      })));
  }

  @Test
  void malformedOrEmptyResultsFailAsClientErrors(VertxTestContext testContext) {
    responder.set(c -> c.uri.endsWith("/empty") ? new Reply(200, "")
      : new Reply(200, "<CopyObjectResult><ETag>\"e\"</ETag></CopyObjectResult>"));
    S3Client client = client();
    settle(client.copyObject("src", "a", "dst", "no-date"))
      .compose(noDate -> settle(client.copyObject("src", "a", "dst", "empty")).map(empty -> List.of(noDate, empty)))
      .eventually(client::close)
      .onComplete(testContext.succeeding(results -> testContext.verify(() -> {
        for (AsyncResult<S3CopyObjectResult> result : results) {
          S3ClientException e = assertInstanceOf(S3ClientException.class, result.cause());
          assertTrue(e.getMessage().startsWith("Invalid CopyObject response: "), e.getMessage());
          assertInstanceOf(XmlParseException.class, e.getCause());
        }
        testContext.completeNow();
      })));
  }

  @Test
  void missingSourceFailsWithNoSuchKey(VertxTestContext testContext) {
    responder.set(c -> new Reply(404, NO_SUCH_KEY));
    S3Client client = client();
    client.copyObject("src", "missing.bin", "dst", "b")
      .eventually(client::close)
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        S3ServiceException service = assertInstanceOf(S3ServiceException.class, e);
        assertEquals(404, service.getStatusCode());
        assertEquals("NoSuchKey", service.getErrorCode());
        assertEquals("missing.bin", service.getDetails().get("Key"));
        testContext.completeNow();
      })));
  }

  @Test
  void refusedAccessFailsWith403(VertxTestContext testContext) {
    responder.set(c -> new Reply(403, "<Error><Code>AccessDenied</Code><Message>Access Denied</Message></Error>"));
    S3Client client = client();
    client.copyObject("src", "a", "dst", "b")
      .eventually(client::close)
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        S3ServiceException service = assertInstanceOf(S3ServiceException.class, e);
        assertEquals(403, service.getStatusCode());
        assertEquals("AccessDenied", service.getErrorCode());
        testContext.completeNow();
      })));
  }

  @Test
  void invalidArgumentsFailWithoutAnyRequest(VertxTestContext testContext) {
    S3Client client = client();
    List<Future<S3CopyObjectResult>> attempts = List.of(
      client.copyObject(null, "a", "dst", "b"),
      client.copyObject("Not_Valid", "a", "dst", "b"),
      client.copyObject("src", "", "dst", "b"),
      client.copyObject("src", "a", "dst", null),
      client.copyObject("src", "a", "x", "b"),
      client.copyObject("src", "a", "dst", "b", new S3CopyObjectOptions().putUserMetadata("k", "v")),
      client.copyObject("src", "a", "src", "a"),
      client.copyObject("src", "a", "src", "a", new S3CopyObjectOptions()),
      client.copyObject("src", "a", "dst", "b", new S3CopyObjectOptions()
        .setMetadataDirective(S3MetadataDirective.REPLACE).setContentType("téxt/plain")));
    List<String> expected = List.of(
      "Source: The bucket name is required",
      "Source: Invalid bucket name \"Not_Valid\": must contain only lowercase letters, digits, dots and hyphens, and "
        + "start and end with a letter or digit",
      "Source: The object key must not be empty",
      "Destination: The object key is required",
      "Destination: Invalid bucket name \"x\": must be 3 to 63 characters long",
      "A content type or user metadata needs the REPLACE metadata directive (with COPY, the copy keeps the source's)",
      "Copying an object onto itself needs the REPLACE metadata directive",
      "Copying an object onto itself needs the REPLACE metadata directive",
      "The content type must be non-empty printable US-ASCII");
    Future.join(attempts).eventually(client::close).onComplete(ar -> testContext.verify(() -> {
      for (int i = 0; i < attempts.size(); i++) {
        S3ClientException e = assertInstanceOf(S3ClientException.class, attempts.get(i).cause());
        assertEquals(expected.get(i), e.getMessage());
      }
      assertEquals(0, requests.size());
      testContext.completeNow();
    }));
  }

  /**
   * The source bucket is only named in a header, so dots are fine with virtual-hosted-style access
   * over HTTPS, where the destination bucket, in the host, can't have them. No request is sent: the
   * second copy fails on its source key, checked after the source bucket.
   */
  @Test
  void aDottedSourceBucketIsValidWithEveryAddressingStyle(VertxTestContext testContext) {
    S3Client client = S3Client.create(vertx, new S3ClientOptions().setEndpoint("https://s3.example.com")
      .setPathStyleAccess(false).setRegion("test-west-1").setCredentials(new S3Credentials("AKIDEXAMPLE", "secret")));
    Future<S3CopyObjectResult> dottedDestination = client.copyObject("src.with.dots", "a", "dst.with.dots", "b");
    Future<S3CopyObjectResult> dottedSource = client.copyObject("src.with.dots", "", "dst", "b");
    Future.join(dottedDestination, dottedSource).eventually(client::close).onComplete(ar -> testContext.verify(() -> {
      String destination = dottedDestination.cause().getMessage();
      assertTrue(destination.startsWith("Destination: Invalid bucket name \"dst.with.dots\": contains dots"),
        destination);
      assertEquals("Source: The object key must not be empty", dottedSource.cause().getMessage());
      testContext.completeNow();
    }));
  }

  // --- resources and completion (R1, R4) ---------------------------------------------------------

  /**
   * A response read to its end, success or error, gives its connection back to the pool, open: with
   * a pool of one connection, a copy that kept it would leave the next one waiting, and one that
   * closed it would make the next one open another.
   */
  @Test
  void copiesReuseOnePooledConnectionAfterSuccessesAndErrors(VertxTestContext testContext) {
    responder.set(c -> c.uri.endsWith("/missing") ? new Reply(404, NO_SUCH_KEY)
      : c.uri.endsWith("/error") ? new Reply(200, INTERNAL_ERROR) : new Reply(200, RESULT));
    S3Client client = S3Client.create(vertx, options().setPoolOptions(new PoolOptions().setHttp1MaxSize(1)));
    client.copyObject("src", "a", "dst", "ok")
      .compose(result -> settle(client.copyObject("src", "a", "dst", "missing")))
      .compose(missing -> settle(client.copyObject("src", "a", "dst", "error")))
      .compose(error -> client.copyObject("src", "a", "dst", "ok-again"))
      .eventually(client::close)
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        assertEquals(4, requests.size());
        assertEquals(1, connections.size(), "every copy used the same connection");
        testContext.completeNow();
      })));
  }

  @Test
  void aClosedClientFailsWithoutAnyRequest(VertxTestContext testContext) {
    S3Client client = client();
    client.close()
      .compose(v -> settle(client.copyObject("src", "a", "dst", "b")))
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        S3ClientException e = assertInstanceOf(S3ClientException.class, result.cause());
        assertEquals("The S3 client is closed", e.getMessage());
        assertEquals(0, requests.size());
        testContext.completeNow();
      })));
  }

  /** Closing the client ends a copy whose response never comes: its Future fails with a client error. */
  @Test
  void closingTheClientFailsAnInFlightCopy(VertxTestContext testContext) {
    responder.set(c -> Reply.withheld());
    S3Client client = client();
    Future<S3CopyObjectResult> copy = client.copyObject("src", "a", "dst", "b");
    arrived.get().future()
      .compose(v -> client.close())
      .compose(v -> settle(copy))
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        S3ClientException e = assertInstanceOf(S3ClientException.class, result.cause());
        assertTrue(e.getMessage().startsWith("S3 request failed: "), e.getMessage());
        connectionClosed.get().future().onComplete(testContext.succeedingThenComplete());
      })));
  }

  /** A client created in a verticle is closed on undeploy, which ends a copy whose response never comes. */
  @Test
  void undeployingTheOwningVerticleFailsAnInFlightCopy(VertxTestContext testContext) {
    responder.set(c -> Reply.withheld());
    Promise<Future<S3CopyObjectResult>> started = Promise.promise();
    vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() {
          started.complete(S3Client.create(vertx, options()).copyObject("src", "a", "dst", "b"));
          return Future.succeededFuture();
        }
      })
      .compose(id -> arrived.get().future().compose(v -> vertx.undeploy(id)))
      .compose(v -> started.future().compose(CopyObjectStubTest::settle))
      .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
        assertInstanceOf(S3ClientException.class, result.cause());
        connectionClosed.get().future().onComplete(testContext.succeedingThenComplete());
      })));
  }

  @Test
  void aLostConnectionFailsTheCopy(VertxTestContext testContext) {
    responder.set(c -> Reply.closeConnection());
    S3Client client = client();
    client.copyObject("src", "a", "dst", "b")
      .eventually(client::close)
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        S3ClientException failure = assertInstanceOf(S3ClientException.class, e);
        assertTrue(failure.getMessage().startsWith("S3 request failed: "), failure.getMessage());
        assertNotNull(failure.getCause());
        testContext.completeNow();
      })));
  }

  // --- helpers -----------------------------------------------------------------------------------

  private S3Client client() {
    return S3Client.create(vertx, options());
  }

  private S3ClientOptions options() {
    return new S3ClientOptions()
      .setEndpoint("http://localhost:" + http.actualPort())
      .setRegion("test-west-1")
      .setCredentials(new S3Credentials("AKIDEXAMPLE", "secret"));
  }

  /** The outcome of {@code future}, as a succeeded Future, so a test can go on after a failure. */
  private static <T> Future<AsyncResult<T>> settle(Future<T> future) {
    return future.transform(Future::succeededFuture);
  }

  private static String signedHeaders(Captured c) {
    Matcher m = SIGNED_HEADERS.matcher(String.valueOf(c.headers.get("Authorization")));
    assertTrue(m.find(), c.headers.get("Authorization"));
    return m.group(1);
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
  }

  private static final class Reply {
    final int status;
    final String body;
    boolean inPieces;
    boolean withheld;
    boolean closeConnection;

    Reply(int status, String body) {
      this.status = status;
      this.body = body;
    }

    /** Sent chunked, 16 bytes at a time. */
    Reply inPieces() {
      inPieces = true;
      return this;
    }

    /** No response at all. */
    static Reply withheld() {
      Reply reply = new Reply(0, "");
      reply.withheld = true;
      return reply;
    }

    /** The connection is closed instead of a response. */
    static Reply closeConnection() {
      Reply reply = new Reply(0, "");
      reply.closeConnection = true;
      return reply;
    }
  }
}
