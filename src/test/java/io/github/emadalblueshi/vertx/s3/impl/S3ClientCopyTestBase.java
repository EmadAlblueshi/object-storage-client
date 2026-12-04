package io.github.emadalblueshi.vertx.s3.impl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.emadalblueshi.vertx.s3.NettyLeakCheck;
import io.github.emadalblueshi.vertx.s3.S3Client;
import io.github.emadalblueshi.vertx.s3.S3CopyObjectOptions;
import io.github.emadalblueshi.vertx.s3.S3CopyObjectResult;
import io.github.emadalblueshi.vertx.s3.S3Credentials;
import io.github.emadalblueshi.vertx.s3.S3MetadataDirective;
import io.github.emadalblueshi.vertx.s3.S3ObjectMetadata;
import io.github.emadalblueshi.vertx.s3.S3PutObjectOptions;
import io.github.emadalblueshi.vertx.s3.S3ServiceException;
import io.github.emadalblueshi.vertx.s3.backend.S3TestBackend;
import io.github.emadalblueshi.vertx.s3.backend.TestResources;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.OpenOptions;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

/**
 * CopyObject end to end, against one {@link S3TestBackend} per subclass (Silo and Ceph RGW over HTTP
 * and HTTPS, and the opt-in external backend). Every copy is checked against the server: its bytes
 * by SHA-256 digest, its ETag against headObject's, and its Last-Modified against headObject's to
 * the second. A failed copy is checked to have stored nothing. Server differences are explicit
 * expectations in the subclasses. Test data is random, generated at runtime.
 * <p>
 * Safe on a real account: two uniquely named buckets for the suite (the second for copies between
 * buckets), every key registered before it is written, cleanup even when tests fail.
 */
@ExtendWith(NettyLeakCheck.class)
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class S3ClientCopyTestBase {

  /** S3's smallest part: a file upload of a part and a byte is a multipart upload of two parts. */
  private static final int MIN_PART = 5 * 1024 * 1024;

  protected Vertx vertx;
  protected S3TestBackend backend;
  protected S3Client client;
  protected final TestResources resources = new TestResources();
  protected final String bucket = resources.bucket(TestResources.uniqueBucketName());
  /** The destination of copies between buckets. */
  protected final String otherBucket = resources.bucket(TestResources.uniqueBucketName());

  /** The backend for this suite; may abort the class (skipped) if it isn't available. */
  protected abstract S3TestBackend backend();

  /**
   * Whether the copy of a multipart object keeps the source's ETag ({@code "...-N"}), as Ceph RGW
   * does, rather than getting the MD5 of its data, as Silo does and as AWS documents for objects a
   * copy creates.
   */
  protected boolean copyKeepsMultipartEtag() {
    return false;
  }

  /**
   * Whether a copy's {@code NoSuchKey} and {@code NoSuchBucket} errors name the destination bucket,
   * as Ceph RGW's do, rather than the source bucket (for {@code NoSuchBucket}, the missing one), as
   * Silo's do. A missing destination bucket is named by both.
   */
  protected boolean errorsNameTheDestinationBucket() {
    return false;
  }

  /** The content type of a copy made with {@code REPLACE} and no content type: S3's default, on Silo and Ceph RGW. */
  protected String replacedContentType() {
    return "binary/octet-stream";
  }

  @BeforeAll
  void setUp(Vertx vertx, VertxTestContext testContext) {
    this.vertx = vertx;
    this.backend = backend();
    this.client = S3Client.create(vertx, TestResources.clientOptions(backend));
    client.createBucket(bucket)
      .compose(v -> client.createBucket(otherBucket))
      .onComplete(testContext.succeedingThenComplete());
  }

  @AfterAll
  void tearDown(VertxTestContext testContext) {
    if (client == null) {
      testContext.completeNow();
      return;
    }
    // The multipart source's upload, if a failing test left it open, would keep its parts (billed
    // on a real account) and its bucket: abort every open upload first
    client.listMultipartUploads(bucket, null)
      .compose(open -> Future.join(open.stream()
        .map(upload -> client.abortMultipartUpload(bucket, upload.getKey(), upload.getUploadId()))
        .collect(Collectors.toList())))
      .otherwiseEmpty()
      .compose(v -> resources.cleanUp(client))
      .eventually(client::close)
      .onComplete(testContext.succeedingThenComplete());
  }

  @Test
  void copyWithinABucketKeepsTheContentAndMetadata(VertxTestContext testContext) {
    byte[] data = random(1000);
    String source = "within/source.bin";
    String copy = resources.key(bucket, "within/copy.bin");
    put(bucket, source, data, new S3PutObjectOptions().setContentType("application/x-test").putUserMetadata("Owner-Id", "42"))
      .compose(etag -> client.copyObject(bucket, source, bucket, copy).compose(result -> {
        testContext.verify(() -> assertEquals(etag, result.getEtag(), "a single-part copy has the source's ETag"));
        return verifyCopy(bucket, copy, data, result);
      }))
      .onComplete(testContext.succeeding(head -> testContext.verify(() -> {
        assertEquals("application/x-test", head.getContentType());
        assertEquals(Map.of("owner-id", "42"), head.getUserMetadata());
        testContext.completeNow();
      })));
  }

  @Test
  void copyBetweenBucketsKeepsTheContentAndMetadata(VertxTestContext testContext) {
    byte[] data = random(1001);
    String source = "across/source.bin";
    String copy = resources.key(otherBucket, "across/copy.bin");
    put(bucket, source, data, new S3PutObjectOptions().setContentType("application/x-test").putUserMetadata("Owner-Id", "43"))
      .compose(etag -> client.copyObject(bucket, source, otherBucket, copy).compose(result -> {
        testContext.verify(() -> assertEquals(etag, result.getEtag(), "a single-part copy has the source's ETag"));
        return verifyCopy(otherBucket, copy, data, result);
      }))
      .onComplete(testContext.succeeding(head -> testContext.verify(() -> {
        assertEquals("application/x-test", head.getContentType());
        assertEquals(Map.of("owner-id", "43"), head.getUserMetadata());
        testContext.completeNow();
      })));
  }

  /** COPY keeps the source's content type and user metadata; REPLACE gives the copy the options' alone. */
  @Test
  void copyKeepsTheMetadataAndReplaceReplacesIt(VertxTestContext testContext) {
    byte[] data = random(1002);
    String source = "directive/source.txt";
    String kept = resources.key(bucket, "directive/kept.txt");
    String replaced = resources.key(bucket, "directive/replaced.json");
    put(bucket, source, data, new S3PutObjectOptions().setContentType("text/plain").putUserMetadata("a", "1"))
      .compose(etag -> client.copyObject(bucket, source, bucket, kept, new S3CopyObjectOptions()
        .setMetadataDirective(S3MetadataDirective.COPY)))
      .compose(result -> verifyCopy(bucket, kept, data, result))
      .compose(head -> {
        testContext.verify(() -> {
          assertEquals("text/plain", head.getContentType());
          assertEquals(Map.of("a", "1"), head.getUserMetadata());
        });
        return client.copyObject(bucket, source, bucket, replaced, new S3CopyObjectOptions()
          .setMetadataDirective(S3MetadataDirective.REPLACE).setContentType("application/json").putUserMetadata("b", "2"));
      })
      .compose(result -> verifyCopy(bucket, replaced, data, result))
      .onComplete(testContext.succeeding(head -> testContext.verify(() -> {
        assertEquals("application/json", head.getContentType());
        assertEquals(Map.of("b", "2"), head.getUserMetadata());
        testContext.completeNow();
      })));
  }

  /** REPLACE without a content type or user metadata: the copy gets the server's default type and no metadata. */
  @Test
  void replaceAloneLeavesTheServerDefaults(VertxTestContext testContext) {
    byte[] data = random(1003);
    String source = "replace-alone/source.txt";
    String copy = resources.key(bucket, "replace-alone/copy.bin");
    put(bucket, source, data, new S3PutObjectOptions().setContentType("text/plain").putUserMetadata("a", "1"))
      .compose(etag -> client.copyObject(bucket, source, bucket, copy, new S3CopyObjectOptions()
        .setMetadataDirective(S3MetadataDirective.REPLACE)))
      .compose(result -> verifyCopy(bucket, copy, data, result))
      .onComplete(testContext.succeeding(head -> testContext.verify(() -> {
        assertEquals(replacedContentType(), head.getContentType());
        assertEquals(Map.of(), head.getUserMetadata());
        testContext.completeNow();
      })));
  }

  /** A copy onto the source itself with REPLACE changes its metadata in place; the content and ETag stay. */
  @Test
  void replaceOntoItselfChangesTheMetadataInPlace(VertxTestContext testContext) {
    byte[] data = random(1004);
    String key = "onto-itself/object.txt";
    put(bucket, key, data, new S3PutObjectOptions().setContentType("text/plain").putUserMetadata("version", "1"))
      .compose(etag -> client.copyObject(bucket, key, bucket, key, new S3CopyObjectOptions()
          .setMetadataDirective(S3MetadataDirective.REPLACE).setContentType("text/markdown").putUserMetadata("version", "2"))
        .compose(result -> {
          testContext.verify(() -> assertEquals(etag, result.getEtag(), "the content didn't change"));
          return verifyCopy(bucket, key, data, result);
        }))
      .onComplete(testContext.succeeding(head -> testContext.verify(() -> {
        assertEquals("text/markdown", head.getContentType());
        assertEquals(Map.of("version", "2"), head.getUserMetadata());
        testContext.completeNow();
      })));
  }

  @Test
  void emptyObject(VertxTestContext testContext) {
    byte[] data = new byte[0];
    String source = "empty/source.bin";
    String copy = resources.key(bucket, "empty/copy.bin");
    put(bucket, source, data, null)
      .compose(etag -> client.copyObject(bucket, source, bucket, copy).compose(result -> {
        testContext.verify(() -> assertEquals(etag, result.getEtag()));
        return verifyCopy(bucket, copy, data, result);
      }))
      .onComplete(testContext.succeedingThenComplete());
  }

  /** An object of a part and a byte, uploaded in one request. */
  @Test
  void objectOfAPartAndAByte(VertxTestContext testContext) {
    byte[] data = random(MIN_PART + 1);
    String source = "part-and-a-byte/source.bin";
    String copy = resources.key(otherBucket, "part-and-a-byte/copy.bin");
    put(bucket, source, data, null)
      .compose(etag -> client.copyObject(bucket, source, otherBucket, copy).compose(result -> {
        testContext.verify(() -> assertEquals(etag, result.getEtag(), "a single-part copy has the source's ETag"));
        return verifyCopy(otherBucket, copy, data, result);
      }))
      .onComplete(testContext.succeedingThenComplete());
  }

  /** A multipart object of two parts: the copy's ETag is a server difference ({@link #copyKeepsMultipartEtag()}). */
  @Test
  void multipartSource(VertxTestContext testContext) {
    byte[] data = random(MIN_PART + 2);
    String source = resources.key(bucket, "multipart/source.bin");
    String copy = resources.key(bucket, "multipart/copy.bin");
    tempFile(data)
      .compose(path -> ((S3ClientImpl) client).putFile(bucket, source, path, null, MIN_PART, MultipartRequests.MAX_PARTS,
        name -> vertx.fileSystem().open(name, new OpenOptions().setRead(true).setWrite(false).setCreate(false))))
      .compose(etag -> client.copyObject(bucket, source, bucket, copy).compose(result -> {
        testContext.verify(() -> {
          assertTrue(etag.endsWith("-2\""), etag);
          assertEquals(copyKeepsMultipartEtag() ? etag : "\"" + hex(digest("MD5", data)) + "\"", result.getEtag());
        });
        return verifyCopy(bucket, copy, data, result);
      }))
      .onComplete(testContext.succeedingThenComplete());
  }

  /** The source key goes in the encoded x-amz-copy-source header, the destination key in the request path. */
  @ParameterizedTest
  @ValueSource(strings = {"dir/sub/file.txt", "a b+c=d&e.txt", "ünïcødé/文件.bin", "مستند/ملف.txt", "percent%20literal",
    "question?mark#hash", "tilde~star*(paren)!", "semi;colon,comma@at$dollar", "quote'single\"double",
    "brackets[]{}^|`<>", "..dots..", "trailing-dot."})
  void specialCharacterKeysAsSourceAndDestination(String key, VertxTestContext testContext) {
    byte[] data = ("content of " + key).getBytes(StandardCharsets.UTF_8);
    String copy = resources.key(bucket, "copies/" + key);
    put(bucket, key, data, null)
      .compose(etag -> client.copyObject(bucket, key, bucket, copy))
      .compose(result -> verifyCopy(bucket, copy, data, result))
      .onComplete(testContext.succeedingThenComplete());
  }

  /** Between buckets, so the bucket the error names tells source from destination. */
  @Test
  void missingSourceKeyIsNoSuchKey(VertxTestContext testContext) {
    String copy = resources.key(otherBucket, "missing-key/copy.bin");
    client.copyObject(bucket, "missing-key/" + UUID.randomUUID(), otherBucket, copy)
      .transform(outcome -> {
        testContext.verify(() -> {
          S3ServiceException e = assertInstanceOf(S3ServiceException.class, outcome.cause());
          assertEquals(404, e.getStatusCode());
          assertEquals("NoSuchKey", e.getErrorCode());
          assertEquals(errorsNameTheDestinationBucket() ? otherBucket : bucket, e.getDetails().get("BucketName"));
        });
        return notStored(otherBucket, copy);
      })
      .onComplete(testContext.succeedingThenComplete());
  }

  @Test
  void missingSourceBucketIsNoSuchBucket(VertxTestContext testContext) {
    String missing = TestResources.uniqueBucketName();
    String copy = resources.key(bucket, "missing-source-bucket/copy.bin");
    client.copyObject(missing, "key", bucket, copy)
      .transform(outcome -> {
        testContext.verify(() -> {
          S3ServiceException e = assertInstanceOf(S3ServiceException.class, outcome.cause());
          assertEquals(404, e.getStatusCode());
          assertEquals("NoSuchBucket", e.getErrorCode());
          assertEquals(errorsNameTheDestinationBucket() ? bucket : missing, e.getDetails().get("BucketName"));
        });
        return notStored(bucket, copy);
      })
      .onComplete(testContext.succeedingThenComplete());
  }

  @Test
  void missingDestinationBucketIsNoSuchBucket(VertxTestContext testContext) {
    String missing = TestResources.uniqueBucketName();
    String source = "missing-destination-bucket/source.bin";
    put(bucket, source, random(1005), null)
      .compose(etag -> client.copyObject(bucket, source, missing, "copy.bin"))
      .onComplete(testContext.failing(e -> testContext.verify(() -> {
        S3ServiceException service = assertInstanceOf(S3ServiceException.class, e);
        assertEquals(404, service.getStatusCode());
        assertEquals("NoSuchBucket", service.getErrorCode());
        assertEquals(missing, service.getDetails().get("BucketName"));
        testContext.completeNow();
      })));
  }

  @Test
  void wrongSecretIsSignatureDoesNotMatch(VertxTestContext testContext) {
    S3Client wrongSecret = S3Client.create(vertx, TestResources.clientOptions(backend)
      .setCredentials(new S3Credentials(backend.accessKey(), "wrong" + UUID.randomUUID().toString().replace("-", ""))));
    String source = "wrong-secret/source.bin";
    String copy = resources.key(bucket, "wrong-secret/copy.bin");
    put(bucket, source, random(1006), null)
      .compose(etag -> wrongSecret.copyObject(bucket, source, bucket, copy))
      .transform(outcome -> {
        testContext.verify(() -> {
          S3ServiceException e = assertInstanceOf(S3ServiceException.class, outcome.cause());
          assertEquals(403, e.getStatusCode());
          assertEquals("SignatureDoesNotMatch", e.getErrorCode());
        });
        return notStored(bucket, copy);
      })
      .eventually(wrongSecret::close)
      .onComplete(testContext.succeedingThenComplete());
  }

  /**
   * Checks a copy against the server: its bytes by SHA-256 digest, its ETag against headObject's, its
   * Last-Modified against headObject's to the second. Returns headObject's metadata.
   */
  private Future<S3ObjectMetadata> verifyCopy(String in, String key, byte[] data, S3CopyObjectResult result) {
    return client.headObject(in, key).compose(head -> client.getObjectStream(in, key)
      .compose(stream -> stream.collect(Collectors.toList()))
      .map(chunks -> {
        Buffer content = Buffer.buffer();
        chunks.forEach(content::appendBuffer);
        assertEquals(data.length, head.getContentLength());
        assertArrayEquals(digest("SHA-256", data), digest("SHA-256", content.getBytes()), "the copy's bytes");
        assertEquals(head.getEtag(), result.getEtag(), "the result's ETag is the copy's");
        assertEquals(head.getLastModified().getEpochSecond(), result.getLastModified().getEpochSecond(),
          "the result's Last-Modified is the copy's, to the second");
        return head;
      }));
  }

  /** Succeeds if {@code key} doesn't exist in {@code in}: the failed copy stored nothing. */
  private Future<Void> notStored(String in, String key) {
    return client.headObject(in, key).transform(head -> head.failed()
      && head.cause() instanceof S3ServiceException && ((S3ServiceException) head.cause()).getStatusCode() == 404
      ? Future.succeededFuture()
      : Future.failedFuture(new AssertionError("the failed copy stored " + in + "/" + key)));
  }

  /** Puts an object, registering its key for cleanup first. */
  private Future<String> put(String in, String key, byte[] data, S3PutObjectOptions options) {
    resources.key(in, key);
    return client.putObject(in, key, Buffer.buffer(data), options);
  }

  /** A temporary file with {@code content}, deleted when the JVM exits. */
  private Future<String> tempFile(byte[] content) {
    return vertx.fileSystem().createTempFile("vertx-s3-it-", ".bin").compose(path -> {
      new File(path).deleteOnExit();
      return vertx.fileSystem().writeFile(path, Buffer.buffer(content)).map(path);
    });
  }

  private static byte[] digest(String algorithm, byte[] data) {
    try {
      return MessageDigest.getInstance(algorithm).digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String hex(byte[] bytes) {
    StringBuilder hex = new StringBuilder();
    for (byte b : bytes) {
      hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
    }
    return hex.toString();
  }

  private static byte[] random(int size) {
    byte[] data = new byte[size];
    new Random(size).nextBytes(data);
    return data;
  }
}
