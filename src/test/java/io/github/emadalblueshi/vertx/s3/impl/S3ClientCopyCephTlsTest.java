package io.github.emadalblueshi.vertx.s3.impl;

import org.junit.jupiter.api.condition.EnabledIf;

import io.github.emadalblueshi.vertx.s3.backend.CephBackend;
import io.github.emadalblueshi.vertx.s3.backend.S3TestBackend;

/** The copy suite against Ceph RGW over HTTPS (opt-in: {@code S3_TEST_CEPH=true}). */
@EnabledIf(value = "configured", disabledReason = CephBackend.DISABLED_REASON)
class S3ClientCopyCephTlsTest extends S3ClientCopyTestBase {

  /** Skips the class unless the Ceph backend is enabled (a local method: JUnit can only reflect on this package). */
  static boolean configured() {
    return CephBackend.configured();
  }

  @Override
  protected S3TestBackend backend() {
    return S3TestBackend.sharedCephTls();
  }

  /** Ceph RGW gives the copy of a multipart object the source's ETag (AWS: the MD5 of the copy's data). */
  @Override
  protected boolean copyKeepsMultipartEtag() {
    return true;
  }

  /** Ceph RGW's NoSuchKey and NoSuchBucket name the destination bucket, whichever bucket the error is about. */
  @Override
  protected boolean errorsNameTheDestinationBucket() {
    return true;
  }
}
