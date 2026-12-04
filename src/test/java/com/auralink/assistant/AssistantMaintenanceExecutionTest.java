package com.auralink.assistant;

import static com.auralink.assistant.AssistantMaintenanceDrain.State.DRAINED;
import static com.auralink.assistant.AssistantMaintenanceDrain.State.DRAINING;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.auralink.assistant.AssistantExecutionRecords.Accepted;
import com.auralink.assistant.AssistantExecutionRecords.Pending;
import com.auralink.assistant.AssistantExecutionRecords.Run;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AssistantMaintenanceExecutionTest {
   @TempDir Path directory;
   private Path marker;
   private AssistantMaintenanceDrain drain;
   private AssistantExecutionStore store;
   private AssistantStore foundation;
   private AssistantAiClient ai;
   private AssistantExecutionProperties properties;

   @BeforeEach
   void createFixture() throws Exception {
      Path root = Files.createDirectory(directory.resolve("owned"),
         PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      marker = root.resolve(".assistant-maintenance-drain-v1");
      drain = new AssistantMaintenanceDrain(root);
      store = mock(AssistantExecutionStore.class);
      foundation = mock(AssistantStore.class);
      ai = mock(AssistantAiClient.class);
      properties = new AssistantExecutionProperties();
      properties.setExpectedConfigSha256("a".repeat(64));
   }

   private AssistantExecutionService service() {
      return new AssistantExecutionService(store, foundation, mock(AssistantAttachmentService.class), ai,
         null, null, properties, new ObjectMapper(), Clock.systemUTC(), null, () -> "AVAILABLE", drain);
   }

   private void pause() throws Exception {
      Files.createFile(marker, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.writeString(marker, "ArtLIVE Assistant maintenance drain v1\n");
   }

   private static void await(CountDownLatch latch) throws InterruptedException {
      assertTrue(latch.await(5, TimeUnit.SECONDS), "expected fixture operation to reach its barrier");
   }

   private static void awaitDrained(AssistantExecutionService service) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (service.maintenanceDrainStatus().state() != DRAINED && System.nanoTime() < deadline) {
         LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
      }
      assertEquals(DRAINED, service.maintenanceDrainStatus().state());
   }

   @Test
   void pauseDuringClaimLetsOwnedWorkerFinishAndLeavesNextClaimAlone() throws Exception {
      UUID session = UUID.randomUUID();
      UUID input = UUID.randomUUID();
      UUID id = UUID.randomUUID();
      Instant now = Instant.now();
      Run run = new Run(id, session, UUID.randomUUID(), "RETRIEVAL", "EXECUTING", input,
         1, 1, "", "_retrieval", Map.of("configSha256", properties.getExpectedConfigSha256()),
         "fixture", now.plusSeconds(30), null, null, null, 1, Map.of(), Map.of(), Map.of(), null, now, now);
      var inputMessage = new AssistantRecords.Message(input, session, null, input, null, "USER",
         "fixture lookup", "ACCEPTED", id, now, List.of());
      CountDownLatch claimEntered = new CountDownLatch(1);
      CountDownLatch releaseClaim = new CountDownLatch(1);
      CountDownLatch workEntered = new CountDownLatch(1);
      CountDownLatch releaseWork = new CountDownLatch(1);
      when(store.pendingSessions(50)).thenReturn(List.of(new Pending(1, session)));
      when(store.claim(eq(1L), eq(session), anyString(), any())).thenAnswer(call -> {
         claimEntered.countDown();
         await(releaseClaim);
         return Optional.of(run);
      });
      when(store.context(1, id, 1)).thenAnswer(call -> {
         workEntered.countDown();
         await(releaseWork);
         return List.of(inputMessage);
      });
      when(store.savePreparation(eq(1L), eq(id), eq(1L), anyString(), anyMap(), anyList(), anyMap()))
         .thenReturn(run);

      var actor = Executors.newSingleThreadExecutor();
      try (var service = service()) {
         var tick = actor.submit(service::tick);
         await(claimEntered);
         pause();
         assertEquals(DRAINING, service.maintenanceDrainStatus().state());
         assertEquals(1, service.maintenanceDrainStatus().inFlightExecutions());
         releaseClaim.countDown();
         tick.get(5, TimeUnit.SECONDS);
         await(workEntered);
         assertEquals(DRAINING, service.maintenanceDrainStatus().state());
         service.tick();
         verify(store, times(1)).claim(eq(1L), eq(session), anyString(), any());

         releaseWork.countDown();
         verify(store, timeout(5000)).complete(eq(1L), eq(id), eq(1L), anyString(),
            eq("COMPLETED"), eq(""), anyList(), anyMap(), anyList());
         awaitDrained(service);
         assertEquals(0, service.maintenanceDrainStatus().inFlightExecutions());
         verifyNoInteractions(ai);
      } finally {
         releaseClaim.countDown();
         releaseWork.countDown();
         actor.shutdownNow();
      }
   }

   @Test
   void pauseWaitsForAnAdmissionAlreadyWritingAndStillAllowsAnExactReplay() throws Exception {
      UUID session = UUID.randomUUID();
      var command = new AssistantExecutionService.Command(UUID.randomUUID(), 0, "admission-fixture",
         "fixture chat", List.of(), "text", Map.of(), List.of());
      var accepted = new Accepted(null, false);
      var replay = new Accepted(null, true);
      CountDownLatch admissionEntered = new CountDownLatch(1);
      CountDownLatch releaseAdmission = new CountDownLatch(1);
      when(ai.models()).thenReturn(Map.of("models", List.of(Map.of("id", "text", "enabled", true, "configured", true))));
      when(store.replayAdmission(eq(1L), any())).thenReturn(Optional.empty());
      when(store.admit(eq(1L), any())).thenAnswer(call -> {
         admissionEntered.countDown();
         await(releaseAdmission);
         return accepted;
      });

      var actor = Executors.newSingleThreadExecutor();
      try (var service = service()) {
         var writing = actor.submit(() -> service.admit(1, session, command));
         await(admissionEntered);
         pause();
         assertEquals(DRAINING, service.maintenanceDrainStatus().state());
         assertEquals(1, service.maintenanceDrainStatus().inFlightAdmissions());
         assertEquals("ASSISTANT_GENERATION_SUSPENDED", service.generationState());
         var refusal = assertThrows(AssistantFailure.class, () -> service.admit(1, session, command));
         assertEquals(503, refusal.status());
         assertEquals("ASSISTANT_GENERATION_SUSPENDED", refusal.code());

         when(store.replayAdmission(eq(1L), any())).thenReturn(Optional.of(replay));
         assertSame(replay, service.admit(1, session, command));
         releaseAdmission.countDown();
         assertSame(accepted, writing.get(5, TimeUnit.SECONDS));
         awaitDrained(service);
         verify(store, times(1)).admit(eq(1L), any());
      } finally {
         releaseAdmission.countDown();
         actor.shutdownNow();
      }
   }

   @Test
   void pauseWaitsForAnIssuedCancelButCannotSendAnUnownedCancelAfterDrain() throws Exception {
      UUID id = UUID.randomUUID();
      CountDownLatch cancellationEntered = new CountDownLatch(1);
      CountDownLatch releaseCancellation = new CountDownLatch(1);
      doAnswer(call -> {
         cancellationEntered.countDown();
         await(releaseCancellation);
         return null;
      }).when(ai).cancel(id);

      var actor = Executors.newSingleThreadExecutor();
      try (var service = service()) {
         var cancellation = actor.submit(() -> service.cancel(1, id));
         await(cancellationEntered);
         pause();
         assertEquals(DRAINING, service.maintenanceDrainStatus().state());
         assertEquals(1, service.maintenanceDrainStatus().inFlightCancellations());
         releaseCancellation.countDown();
         cancellation.get(5, TimeUnit.SECONDS);
         awaitDrained(service);
         service.cancel(1, id);
         verify(store, times(2)).cancel(1, id);
         verify(ai, times(1)).cancel(id);
      } finally {
         releaseCancellation.countDown();
         actor.shutdownNow();
      }
   }

   @Test
   void closingDiscardsOwnedExecutorQueueEntriesAndReleasesTheirPermits() throws Exception {
      properties.setConcurrency(1);
      UUID session = UUID.randomUUID();
      UUID id = UUID.randomUUID();
      Run run = mock(Run.class);
      when(run.id()).thenReturn(id);
      when(store.pendingSessions(50)).thenReturn(List.of(new Pending(1, session)));
      when(store.claim(eq(1L), eq(session), anyString(), any())).thenReturn(Optional.of(run));
      CountDownLatch workerOccupied = new CountDownLatch(1);
      CountDownLatch releaseWorker = new CountDownLatch(1);

      try (var service = service()) {
         var workers = AssistantExecutionService.class.getDeclaredField("workers");
         workers.setAccessible(true);
         ((ExecutorService) workers.get(service)).execute(() -> {
            workerOccupied.countDown();
            try {
               await(releaseWorker);
            } catch (InterruptedException stopping) {
               Thread.currentThread().interrupt();
            }
         });
         await(workerOccupied);
         service.tick();
         assertEquals(1, service.maintenanceDrainStatus().inFlightExecutions());

         service.close();

         assertEquals(AssistantMaintenanceDrain.State.CONTROL_UNAVAILABLE,
            service.maintenanceDrainStatus().state());
         assertEquals(0, service.maintenanceDrainStatus().inFlightExecutions());
         verify(store, never()).context(anyLong(), any(), anyInt());
      } finally {
         releaseWorker.countDown();
      }
   }
}
