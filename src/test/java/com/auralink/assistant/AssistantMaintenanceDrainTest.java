package com.auralink.assistant;

import static com.auralink.assistant.AssistantMaintenanceDrain.State.CONTROL_UNAVAILABLE;
import static com.auralink.assistant.AssistantMaintenanceDrain.State.DRAINED;
import static com.auralink.assistant.AssistantMaintenanceDrain.State.DRAINING;
import static com.auralink.assistant.AssistantMaintenanceDrain.State.OPEN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AssistantMaintenanceDrainTest {

   @TempDir
   Path directory;
   private Path root;
   private Path marker;
   private AssistantMaintenanceDrain drain;

   @BeforeEach
   void setUp() throws Exception {
      root = Files.createDirectory(directory.resolve("owned"),
         PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      marker = root.resolve(".assistant-maintenance-drain-v1");
      drain = new AssistantMaintenanceDrain(root);
   }

   @Test
   void pausedMarkerStopsNewAdmissionsAndDispatchUntilReopened() throws Exception {
      assertEquals(new AssistantMaintenanceDrain.Snapshot(OPEN, 0, 0, 0), drain.status());
      pause();
      assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINED, 0, 0, 0), drain.status());
      assertEquals("ASSISTANT_GENERATION_SUSPENDED",
         assertThrows(AssistantFailure.class, drain::requireAdmission).code());
      assertNull(drain.tryDispatch());
      Files.delete(marker);
      try (var admission = drain.requireAdmission(); var dispatch = drain.tryDispatch()) {
         assertNotNull(dispatch);
         assertEquals(new AssistantMaintenanceDrain.Snapshot(OPEN, 1, 1, 0), drain.status());
      }
      assertEquals(new AssistantMaintenanceDrain.Snapshot(OPEN, 0, 0, 0), drain.status());
   }

   @Test
   void deferredPermitAllowsReplayButChecksTheMarkerBeforeNovelAdmission() throws Exception {
      try (var deferred = drain.deferredAdmission()) {
         pause();
         assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINED, 0, 0, 0), drain.status());
         assertEquals("ASSISTANT_GENERATION_SUSPENDED",
            assertThrows(AssistantFailure.class, deferred::begin).code());
      }
      Files.delete(marker);
      try (var deferred = drain.deferredAdmission()) {
         deferred.begin();
         assertThrows(IllegalStateException.class, deferred::begin);
         pause();
         assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINING, 1, 0, 0), drain.status());
      }
      assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINED, 0, 0, 0), drain.status());
   }

   @Test
   void permitsFenceDrainUntilBothTheWorkerAndCancellationFinish() throws Exception {
      var execution = drain.tryDispatch();
      assertNotNull(execution);
      pause();
      assertNull(drain.tryCancellation(() -> false));
      var cancellation = drain.tryCancellation(() -> true);
      assertNotNull(cancellation);
      assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINING, 0, 1, 1), drain.status());
      var executor = Executors.newSingleThreadExecutor();
      try {
         executor.submit(execution::close).get(5, TimeUnit.SECONDS);
         execution.close();
         assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINING, 0, 0, 1), drain.status());
         executor.submit(cancellation::close).get(5, TimeUnit.SECONDS);
         cancellation.close();
         assertEquals(new AssistantMaintenanceDrain.Snapshot(DRAINED, 0, 0, 0), drain.status());
      } finally {
         executor.shutdownNow();
      }
   }

   @Test
   void unsafeMarkerFailsClosedAndOnlyPermitsCancellationForOwnedWork() throws Exception {
      pause();
      Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("rw-r--r--"));
      assertEquals(new AssistantMaintenanceDrain.Snapshot(CONTROL_UNAVAILABLE, 0, 0, 0), drain.status());
      assertEquals("ASSISTANT_GENERATION_CONTROL_UNAVAILABLE",
         assertThrows(AssistantFailure.class, drain::requireAdmission).code());
      assertNull(drain.tryDispatch());
      assertNull(drain.tryCancellation(() -> false));
      try (var cancellation = drain.tryCancellation(() -> true)) {
         assertNotNull(cancellation);
         assertEquals(new AssistantMaintenanceDrain.Snapshot(CONTROL_UNAVAILABLE, 0, 0, 1), drain.status());
      }
   }

   @Test
   void shutdownInvalidatesStatusAndRefusesAllNewWork() throws Exception {
      var admission = drain.requireAdmission();
      var deferred = drain.deferredAdmission();
      pause();
      drain.shutdown();
      assertEquals(new AssistantMaintenanceDrain.Snapshot(CONTROL_UNAVAILABLE, 1, 0, 0), drain.status());
      assertEquals("ASSISTANT_GENERATION_CONTROL_UNAVAILABLE",
         assertThrows(AssistantFailure.class, deferred::begin).code());
      assertNull(drain.tryDispatch());
      assertNull(drain.tryCancellation(() -> true));
      admission.close();
      assertEquals(new AssistantMaintenanceDrain.Snapshot(CONTROL_UNAVAILABLE, 0, 0, 0), drain.status());
   }

   @Test
   void openModeAdmitsCancellationForCompatibilityAndIgnoresTheExpenseMarker() throws Exception {
      Path expense = root.resolve(AssistantGenerationControl.NAME);
      Files.writeString(expense, AssistantGenerationControl.CONTENT);
      try (var cancellation = drain.tryCancellation(() -> false)) {
         assertNotNull(cancellation);
         assertEquals(new AssistantMaintenanceDrain.Snapshot(OPEN, 0, 0, 1), drain.status());
      }
   }

   private void pause() throws Exception {
      Files.createFile(marker, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.writeString(marker, "ArtLIVE Assistant maintenance drain v1\n");
   }
}
