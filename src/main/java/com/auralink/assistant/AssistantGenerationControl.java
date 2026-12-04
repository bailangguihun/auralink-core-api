package com.auralink.assistant;

import com.auralink.service.control.OperatorPauseMarker;
import java.nio.file.Path;

/** Fixed operator-owned stop marker; no billing policy, HTTP mutation or lifecycle owner. */
public final class AssistantGenerationControl {

   public static final String NAME = ".generation-suspended-v1";
   public static final String CONTENT = "ArtLIVE Assistant generation suspended v1\n";

   private final OperatorPauseMarker marker;

   public AssistantGenerationControl(Path root) {
      try {
         marker = new OperatorPauseMarker(root, NAME, CONTENT);
      } catch (IllegalArgumentException unavailable) {
         throw new IllegalArgumentException("Assistant control root is unavailable");
      }
   }

   public String state() {
      return switch (marker.state()) {
         case AVAILABLE -> "AVAILABLE";
         case PAUSED -> "ASSISTANT_GENERATION_SUSPENDED";
         case UNAVAILABLE -> "ASSISTANT_GENERATION_CONTROL_UNAVAILABLE";
      };
   }
}
