package com.auralink.assistant;

import com.auralink.service.control.OperatorPauseMarker;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Stops new generation admissions and claims while measuring work already owned by this Core. */
public final class AssistantMaintenanceDrain {

   private static final String MARKER_NAME = ".assistant-maintenance-drain-v1";
   private static final String MARKER_CONTENT = "ArtLIVE Assistant maintenance drain v1\n";

   public enum State {
      OPEN, DRAINING, DRAINED, CONTROL_UNAVAILABLE
   }

   public record Snapshot(State state, int inFlightAdmissions, int inFlightExecutions,
                          int inFlightCancellations) {}

   private enum Kind { ADMISSION, EXECUTION, CANCELLATION }

   private enum PermitState { DEFERRED, ACTIVE, CLOSED }

   private final Supplier<OperatorPauseMarker.State> marker;
   private boolean terminated;
   private int admissions;
   private int executions;
   private int cancellations;

   public AssistantMaintenanceDrain(Path privateRoot) {
      this(markerReader(privateRoot));
   }

   private AssistantMaintenanceDrain(Supplier<OperatorPauseMarker.State> marker) {
      this.marker = marker;
   }

   static AssistantMaintenanceDrain alwaysOpen() {
      return new AssistantMaintenanceDrain(() -> OperatorPauseMarker.State.AVAILABLE);
   }

   private static Supplier<OperatorPauseMarker.State> markerReader(Path privateRoot) {
      try {
         return new OperatorPauseMarker(privateRoot, MARKER_NAME, MARKER_CONTENT)::state;
      } catch (IllegalArgumentException unavailable) {
         return () -> OperatorPauseMarker.State.UNAVAILABLE;
      }
   }

   public synchronized Snapshot status() {
      State state = switch (markerState()) {
         case AVAILABLE -> State.OPEN;
         case UNAVAILABLE -> State.CONTROL_UNAVAILABLE;
         case PAUSED -> admissions == 0 && executions == 0 && cancellations == 0
            ? State.DRAINED : State.DRAINING;
      };
      return new Snapshot(state, admissions, executions, cancellations);
   }

   synchronized Permit requireAdmission() {
      requireOpen();
      return track(Kind.ADMISSION);
   }

   /** Checks new writes at their durable admission point while allowing replay to stay uncounted. */
   Permit deferredAdmission() {
      return new Permit(Kind.ADMISSION, PermitState.DEFERRED);
   }

   synchronized Permit tryDispatch() {
      return markerState() == OperatorPauseMarker.State.AVAILABLE ? track(Kind.EXECUTION) : null;
   }

   synchronized Permit tryCancellation(BooleanSupplier locallyOwned) {
      if (terminated || (markerState() != OperatorPauseMarker.State.AVAILABLE && !locallyOwned.getAsBoolean())) {
         return null;
      }
      return track(Kind.CANCELLATION);
   }

   synchronized void shutdown() {
      terminated = true;
   }

   private OperatorPauseMarker.State markerState() {
      return terminated ? OperatorPauseMarker.State.UNAVAILABLE : marker.get();
   }

   private void requireOpen() {
      switch (markerState()) {
         case AVAILABLE -> { }
         case PAUSED -> throw new AssistantFailure(503, "ASSISTANT_GENERATION_SUSPENDED",
            "Assistant generation is suspended. Existing history and attachments remain available.");
         case UNAVAILABLE -> throw new AssistantFailure(503, "ASSISTANT_GENERATION_CONTROL_UNAVAILABLE",
            "Assistant generation control is unavailable. Existing history and attachments remain available.");
      }
   }

   private Permit track(Kind kind) {
      updateCount(kind, 1);
      return new Permit(kind, PermitState.ACTIVE);
   }

   private void updateCount(Kind kind, int delta) {
      switch (kind) {
         case ADMISSION -> admissions += delta;
         case EXECUTION -> executions += delta;
         case CANCELLATION -> cancellations += delta;
      }
   }

   final class Permit implements AutoCloseable {
      private final Kind kind;
      private PermitState state;

      private Permit(Kind kind, PermitState state) {
         this.kind = kind;
         this.state = state;
      }

      void begin() {
         synchronized (AssistantMaintenanceDrain.this) {
            if (state != PermitState.DEFERRED) {
               throw new IllegalStateException("Assistant maintenance admission permit has already been used");
            }
            state = PermitState.CLOSED;
            requireOpen();
            updateCount(kind, 1);
            state = PermitState.ACTIVE;
         }
      }

      @Override
      public void close() {
         synchronized (AssistantMaintenanceDrain.this) {
            if (state == PermitState.ACTIVE) {
               updateCount(kind, -1);
            }
            state = PermitState.CLOSED;
         }
      }
   }
}
