package com.auralink.critic.service;

import static org.junit.jupiter.api.Assertions.*;

import com.auralink.api.v1.error.ApiErrorCode;
import com.auralink.api.v1.error.ApiV1Exception;
import com.auralink.service.control.OperatorPauseMarker.State;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class PaintingCritiqueAdmissionTest {
   private final AtomicReference<State> marker = new AtomicReference<>(State.AVAILABLE);
   private final PaintingCritiqueAdmission admission = new PaintingCritiqueAdmission(marker::get);

   @Test void validPauseRejectsNewSubmissionsAndResumeReopens() {
      assertEquals("accepted", admission.admit(() -> "accepted"));
      marker.set(State.PAUSED);
      assertEquals(PaintingCritiqueAdmission.Status.PAUSED_DRAINED, admission.status());
      ApiV1Exception rejected = assertThrows(ApiV1Exception.class, () -> admission.admit(() -> fail("submitted")));
      assertEquals(ApiErrorCode.CRITIC_SUBMISSIONS_PAUSED, rejected.getCode());

      marker.set(State.AVAILABLE);
      assertEquals(PaintingCritiqueAdmission.Status.OPEN, admission.status());
      assertEquals("accepted", admission.admit(() -> "accepted"));
   }

   @Test void invalidControlNeverReportsDrainedOrRunsAnAdmission() {
      marker.set(State.UNAVAILABLE);
      assertEquals(PaintingCritiqueAdmission.Status.CONTROL_UNAVAILABLE, admission.status());
      ApiV1Exception rejected = assertThrows(ApiV1Exception.class, () -> admission.admit(() -> fail("submitted")));
      assertEquals(ApiErrorCode.CRITIC_PAUSE_CONTROL_UNAVAILABLE, rejected.getCode());
   }

   @Test void pauseTracksAdmissionAndItsEnqueuedTaskUntilBothExit() throws Exception {
      var beforeDispatch = new CountDownLatch(1);
      var allowDispatch = new CountDownLatch(1);
      var taskEntered = new CountDownLatch(1);
      var allowTaskExit = new CountDownLatch(1);
      var submissions = Executors.newSingleThreadExecutor();
      var tasks = executor();
      try {
         var submit = submissions.submit(() -> admission.admit(() -> {
            beforeDispatch.countDown();
            await(allowDispatch);
            admission.dispatch(tasks, () -> {
               taskEntered.countDown();
               await(allowTaskExit);
            });
            return "queued";
         }));
         await(beforeDispatch);
         marker.set(State.PAUSED);
         assertEquals(PaintingCritiqueAdmission.Status.PAUSED_DRAINING, admission.status());
         assertThrows(ApiV1Exception.class, () -> admission.admit(() -> fail("admitted after pause")));

         allowDispatch.countDown();
         assertEquals("queued", submit.get(5, TimeUnit.SECONDS));
         await(taskEntered);
         assertEquals(PaintingCritiqueAdmission.Status.PAUSED_DRAINING, admission.status());
         allowTaskExit.countDown();
         tasks.getThreadPoolExecutor().shutdown();
         assertTrue(tasks.getThreadPoolExecutor().awaitTermination(5, TimeUnit.SECONDS));
         assertEquals(PaintingCritiqueAdmission.Status.PAUSED_DRAINED, admission.status());
      } finally {
         allowDispatch.countDown();
         allowTaskExit.countDown();
         submissions.shutdownNow();
         tasks.shutdown();
      }
   }

   @Test void rejectedDispatchDoesNotLeaveAStalePendingWorker() {
      var tasks = executor();
      tasks.shutdown();
      assertThrows(RejectedExecutionException.class, () ->
         admission.admit(() -> {
            admission.dispatch(tasks, () -> fail("dispatched"));
            return null;
         }));
      marker.set(State.PAUSED);
      assertEquals(PaintingCritiqueAdmission.Status.PAUSED_DRAINED, admission.status());
   }

   private static ThreadPoolTaskExecutor executor() {
      var executor = new ThreadPoolTaskExecutor();
      executor.setCorePoolSize(1);
      executor.setMaxPoolSize(1);
      executor.initialize();
      return executor;
   }

   private static void await(CountDownLatch latch) {
      try {
         assertTrue(latch.await(5, TimeUnit.SECONDS));
      } catch (InterruptedException failure) {
         Thread.currentThread().interrupt();
         throw new AssertionError(failure);
      }
   }
}
