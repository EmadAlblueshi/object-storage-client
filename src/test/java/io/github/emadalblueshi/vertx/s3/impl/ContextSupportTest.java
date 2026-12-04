package io.github.emadalblueshi.vertx.s3.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.github.emadalblueshi.vertx.s3.NettyLeakCheck;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VerticleBase;
import io.vertx.core.Vertx;
import io.vertx.core.internal.CloseFuture;
import io.vertx.core.internal.Closeable;
import io.vertx.core.internal.CloseableResource;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

/**
 * {@link ContextSupport#createOwned}, which the transport creates its HTTP client with: the
 * resource registers itself with a scope that only its owner closes, the caller's context stays
 * current whatever its threading model, and a failure is thrown, not reported to Vert.x.
 */
@ExtendWith(NettyLeakCheck.class)
@ExtendWith(VertxExtension.class)
class ContextSupportTest {

  @Test
  void createOwnedKeepsTheCallersContextOnAnEventLoop(Vertx vertx, VertxTestContext testContext) {
    createOwnedKeepsTheCallersContext(vertx, ThreadingModel.EVENT_LOOP, testContext);
  }

  @Test
  void createOwnedKeepsTheCallersContextOnAWorker(Vertx vertx, VertxTestContext testContext) {
    createOwnedKeepsTheCallersContext(vertx, ThreadingModel.WORKER, testContext);
  }

  @Test
  @Tag("virtual-threads")
  void createOwnedKeepsTheCallersContextOnAVirtualThread(Vertx vertx, VertxTestContext testContext) {
    createOwnedKeepsTheCallersContext(vertx, ThreadingModel.VIRTUAL_THREAD, testContext);
  }

  @Test
  void createOwnedLeavesNoContextOnANonVertxThread(Vertx vertx) {
    assertNull(Vertx.currentContext(), "the test runs on a non-Vert.x thread");
    AtomicReference<Context> during = new AtomicReference<>();
    ContextSupport.Owned<String> owned = ContextSupport.createOwned(vertx, () -> {
      during.set(Vertx.currentContext());
      return "resource";
    });
    assertNull(Vertx.currentContext(), "no context is left current");
    assertCreatedInItsOwnScope(owned, during.get(), ((VertxInternal) vertx).closeFuture());
  }

  /** In a verticle, the verticle's context is current again once the resource is created. */
  private static void createOwnedKeepsTheCallersContext(Vertx vertx, ThreadingModel threadingModel,
                                                        VertxTestContext testContext) {
    vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() throws Exception {
          AtomicReference<Context> during = new AtomicReference<>();
          ContextSupport.Owned<String> owned = ContextSupport.createOwned(vertx, () -> {
            during.set(Vertx.currentContext());
            return "resource";
          });
          testContext.verify(() -> {
            assertSame(context, Vertx.currentContext(), "the verticle's context is current again");
            assertCreatedInItsOwnScope(owned, during.get(), ((ContextInternal) context).closeFuture());
          });
          return super.start();
        }
      }, new DeploymentOptions().setThreadingModel(threadingModel))
      .compose(vertx::undeploy)
      .onComplete(testContext.succeedingThenComplete());
  }

  /**
   * {@code create} ran while another context was current, whose close future is the owned scope:
   * closing the scope closes that close future, not the caller's.
   */
  private static void assertCreatedInItsOwnScope(ContextSupport.Owned<String> owned, Context during,
                                                 CloseFuture callersScope) {
    assertEquals("resource", owned.resource());
    assertNotNull(during, "a context is current while the resource is created");
    CloseFuture scope = ((ContextInternal) during).closeFuture();
    assertNotSame(callersScope, scope, "not the caller's scope");
    assertFalse(owned.isClosed());
    assertFalse(scope.isClosed());
    owned.close();
    assertTrue(owned.isClosed());
    assertTrue(scope.isClosed(), "the owned scope is the creation context's close future");
    assertFalse(callersScope.isClosed(), "the caller's scope stays open");
  }

  /**
   * A resource that registers itself with the current context's close future, as Vert.x's
   * {@code HttpClient} does, isn't closed when the verticle that created it is undeployed, but when
   * its owner closes the scope; one registered in the verticle directly is closed by the undeploy.
   */
  @Test
  void onlyTheOwnerClosesAResourceThatRegistersWithTheCurrentContext(Vertx vertx, VertxTestContext testContext) {
    AtomicBoolean ownedClosed = new AtomicBoolean();
    AtomicBoolean directClosed = new AtomicBoolean();
    AtomicReference<ContextSupport.Owned<CloseableResource<Closeable>>> owned = new AtomicReference<>();
    vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() throws Exception {
          owned.set(ContextSupport.createOwned(vertx, () -> registerWithTheCurrentContext(vertx, ownedClosed)));
          registerWithTheCurrentContext(vertx, directClosed);
          return super.start();
        }
      })
      .compose(vertx::undeploy)
      .compose(v -> {
        testContext.verify(() -> {
          assertTrue(directClosed.get(), "the undeploy closes what is registered with the verticle's context");
          assertFalse(ownedClosed.get(), "the undeploy leaves the owned resource open");
        });
        return owned.get().close();
      })
      .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
        assertTrue(ownedClosed.get(), "its owner closes it");
        testContext.completeNow();
      })));
  }

  /** Registers a resource with the current context's close future, as Vert.x's HttpClient does. */
  private static CloseableResource<Closeable> registerWithTheCurrentContext(Vertx vertx, AtomicBoolean closed) {
    Closeable resource = timeout -> {
      closed.set(true);
      return Future.succeededFuture();
    };
    CloseableResource<Closeable> registered = ((VertxInternal) vertx).registerResource(resource);
    assertNotNull(registered, "registered with an open close future");
    return registered;
  }

  /**
   * What {@code create} throws, a {@code RuntimeException} or an {@code Error}, is thrown unchanged
   * once the scope is closed, never reported to Vert.x's exception handler, and no context is left
   * current.
   */
  @Test
  void createOwnedThrowsWhatCreateThrowsAndClosesTheScope(Vertx vertx) {
    AtomicReference<Throwable> reported = new AtomicReference<>();
    vertx.exceptionHandler(reported::set);
    IllegalArgumentException invalid = new IllegalArgumentException("invalid");
    assertThrownUnchanged(vertx, invalid, () -> {
      throw invalid;
    });
    Error broken = new Error("broken");
    assertThrownUnchanged(vertx, broken, () -> {
      throw broken;
    });
    assertNull(reported.get(), "nothing is reported to Vert.x");
  }

  private static void assertThrownUnchanged(Vertx vertx, Throwable expected, Runnable failure) {
    AtomicReference<Context> during = new AtomicReference<>();
    Throwable thrown = assertThrows(Throwable.class, () -> ContextSupport.createOwned(vertx, () -> {
      during.set(Vertx.currentContext());
      failure.run();
      return "never";
    }));
    assertSame(expected, thrown);
    assertTrue(((ContextInternal) during.get()).closeFuture().isClosed(), "the scope is closed");
    assertNull(Vertx.currentContext(), "no context is left current");
  }
}
