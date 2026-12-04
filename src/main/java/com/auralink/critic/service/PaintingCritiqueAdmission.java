package com.auralink.critic.service;

import com.auralink.api.v1.error.ApiErrorCode;
import com.auralink.api.v1.error.ApiV1Exception;
import com.auralink.assistant.AssistantAttachmentStorage;
import com.auralink.assistant.AssistantProperties;
import com.auralink.service.control.OperatorPauseMarker;
import com.auralink.service.control.OperatorPauseMarker.State;
import java.nio.file.Path;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

/** Covers admission, durable queue insertion and all dispatched work in this Core process. */
@Component
public final class PaintingCritiqueAdmission {
   private static final String MARKER_NAME = ".painting-critique-suspended-v1";
   private static final String MARKER_CONTENT = "ArtLIVE painting critique submissions suspended v1\n";

   public enum Status {
      OPEN, PAUSED_DRAINING, PAUSED_DRAINED, CONTROL_UNAVAILABLE
   }

   private final Supplier<State> marker;
   private final ReentrantReadWriteLock admissions = new ReentrantReadWriteLock(true);
   private final AtomicInteger pendingTasks = new AtomicInteger();

   @Autowired
   public PaintingCritiqueAdmission(AssistantProperties properties, ObjectProvider<AssistantAttachmentStorage> attachments) {
      this(operatorState(properties.getAttachmentRoot(), attachments));
   }

   PaintingCritiqueAdmission(Supplier<State> marker) {
      this.marker = marker;
   }

   private static Supplier<State> operatorState(String configuredRoot, ObjectProvider<AssistantAttachmentStorage> attachments) {
      if (configuredRoot == null || configuredRoot.isBlank()) {
         return () -> State.AVAILABLE;
      }
      try {
         Path root = Path.of(configuredRoot);
         if (root.isAbsolute()) {
            // Let the existing Assistant storage initialize its own namespace first.
            attachments.getIfAvailable();
            return new OperatorPauseMarker(root, MARKER_NAME, MARKER_CONTENT)::state;
         }
      } catch (IllegalArgumentException invalidRoot) {
         // An invalid explicit configuration closes submissions without disabling the website.
      }
      return () -> State.UNAVAILABLE;
   }

   public <T> T admit(Supplier<T> submission) {
      requireOpen();
      var permit = admissions.readLock();
      permit.lock();
      try {
         requireOpen();
         return submission.get();
      } finally {
         permit.unlock();
      }
   }

   public void dispatch(ThreadPoolTaskExecutor executor, Runnable task) {
      if (admissions.getReadHoldCount() == 0) {
         throw new IllegalStateException("Painting critique tasks must be scheduled within admission");
      }
      pendingTasks.incrementAndGet();
      try {
         executor.execute(() -> {
            try {
               task.run();
            } finally {
               pendingTasks.decrementAndGet();
            }
         });
      } catch (RejectedExecutionException rejected) {
         pendingTasks.decrementAndGet();
         throw rejected;
      }
   }

   public Status status() {
      return switch (marker.get()) {
         case AVAILABLE -> Status.OPEN;
         case UNAVAILABLE -> Status.CONTROL_UNAVAILABLE;
         case PAUSED -> pausedStatus();
      };
   }

   private Status pausedStatus() {
      var barrier = admissions.writeLock();
      if (!barrier.tryLock()) {
         return Status.PAUSED_DRAINING;
      }
      try {
         return switch (marker.get()) {
            case AVAILABLE -> Status.OPEN;
            case UNAVAILABLE -> Status.CONTROL_UNAVAILABLE;
            case PAUSED -> pendingTasks.get() == 0 ? Status.PAUSED_DRAINED : Status.PAUSED_DRAINING;
         };
      } finally {
         barrier.unlock();
      }
   }

   private void requireOpen() {
      switch (marker.get()) {
         case AVAILABLE -> { }
         case PAUSED -> throw new ApiV1Exception(HttpStatus.SERVICE_UNAVAILABLE,
            ApiErrorCode.CRITIC_SUBMISSIONS_PAUSED, "智能评析暂时停止接收新任务，请稍后重试");
         case UNAVAILABLE -> throw new ApiV1Exception(HttpStatus.SERVICE_UNAVAILABLE,
            ApiErrorCode.CRITIC_PAUSE_CONTROL_UNAVAILABLE, "智能评析暂时无法接收新任务，请稍后重试");
      }
   }
}
