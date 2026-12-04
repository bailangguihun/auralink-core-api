package com.auralink.catalogadmin;

import com.auralink.assistant.AssistantExecutionRuntime;
import com.auralink.assistant.AssistantMaintenanceDrain;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(value = "/api/v1/admin/assistant", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name = "auralink.catalog-admin.enabled", havingValue = "true")
class AssistantMaintenanceController {
   private static final AssistantMaintenanceDrain.Snapshot UNAVAILABLE =
      new AssistantMaintenanceDrain.Snapshot(AssistantMaintenanceDrain.State.CONTROL_UNAVAILABLE, 0, 0, 0);

   private final CatalogAdminAccounts accounts;
   private final ObjectProvider<AssistantExecutionRuntime> runtimes;

   AssistantMaintenanceController(CatalogAdminAccounts accounts, ObjectProvider<AssistantExecutionRuntime> runtimes) {
      this.accounts = accounts;
      this.runtimes = runtimes;
   }

   @GetMapping("/maintenance-drain")
   ResponseEntity<AssistantMaintenanceDrain.Snapshot> maintenanceDrain(Authentication actor) {
      accounts.requireAdministrator(actor);
      var runtime = runtimes.getIfAvailable();
      var snapshot = runtime != null && runtime.available() ? runtime.require().maintenanceDrainStatus() : UNAVAILABLE;
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot);
   }
}
