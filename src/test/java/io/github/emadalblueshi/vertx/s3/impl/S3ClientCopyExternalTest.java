package io.github.emadalblueshi.vertx.s3.impl;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.condition.EnabledIf;

import io.github.emadalblueshi.vertx.s3.backend.ExternalBackend;
import io.github.emadalblueshi.vertx.s3.backend.S3TestBackend;
import io.vertx.junit5.Timeout;

/**
 * The copy suite against the opt-in external backend (see {@link ExternalBackend}), with the base
 * class's default expectations; skipped unless it is configured.
 */
@EnabledIf(value = "configured", disabledReason = ExternalBackend.DISABLED_REASON)
@Timeout(value = 3, timeUnit = TimeUnit.MINUTES)
class S3ClientCopyExternalTest extends S3ClientCopyTestBase {

  /** Skips the class unless the external backend is configured (a local method: JUnit can only reflect on this package). */
  static boolean configured() {
    return ExternalBackend.configured();
  }

  @Override
  protected S3TestBackend backend() {
    return ExternalBackend.fromEnvironment();
  }
}
