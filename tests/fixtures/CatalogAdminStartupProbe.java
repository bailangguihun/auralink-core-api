package com.auralink.ops.round51;

import com.auralink.Application;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;

/** Starts the real application with the existing isolated fixture maintenance paths. */
public final class CatalogAdminStartupProbe {
   public static void main(String[] args) {
      Path fixture = Path.of("").toAbsolutePath().normalize();
      Round51MaintenanceEnvironmentPostProcessor.installAutomaticPathsForCurrentThread(
         fixture.resolve(".round51-maintenance"), fixture.resolve(".round51-startup-gate"), fixture);
      SpringApplication.run(Application.class, args);
   }
}
