package com.auralink.catalogadmin;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.auralink.api.v1.error.ApiV1ExceptionHandler;
import com.auralink.assistant.AssistantExecutionRuntime;
import com.auralink.assistant.AssistantExecutionService;
import com.auralink.assistant.AssistantMaintenanceDrain;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AssistantMaintenanceControllerTest {
   private static final String PATH = "/api/v1/admin/assistant/maintenance-drain";
   private final CatalogAdminAccounts accounts = mock(CatalogAdminAccounts.class);
   @SuppressWarnings("unchecked")
   private final ObjectProvider<AssistantExecutionRuntime> runtimes = mock(ObjectProvider.class);
   private final UsernamePasswordAuthenticationToken admin = new UsernamePasswordAuthenticationToken(
      "test-administrator", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

   @Test
   void reportsOnlyNonCachedManagedCoreDrainStateForAnAuthorizedAdministrator() throws Exception {
      AssistantExecutionService service = mock(AssistantExecutionService.class);
      when(runtimes.getIfAvailable()).thenReturn(new AssistantExecutionRuntime(service, null, "READY"));
      when(service.maintenanceDrainStatus()).thenReturn(
         new AssistantMaintenanceDrain.Snapshot(AssistantMaintenanceDrain.State.DRAINING, 1, 2, 3));

      mvc().perform(get(PATH).principal(admin))
         .andExpect(status().isOk())
         .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
         .andExpect(jsonPath("$.state").value("DRAINING"))
         .andExpect(jsonPath("$.inFlightAdmissions").value(1))
         .andExpect(jsonPath("$.inFlightExecutions").value(2))
         .andExpect(jsonPath("$.inFlightCancellations").value(3))
         .andExpect(jsonPath("$.length()").value(4));
      verify(accounts).requireAdministrator(admin);
      verify(service).maintenanceDrainStatus();
   }

   @Test
   void refusesAnAdministratorPrincipalWhosePersistedAccountCannotAdminister() throws Exception {
      when(accounts.requireAdministrator(admin)).thenThrow(CatalogAdminError.forbidden());

      mvc().perform(get(PATH).principal(admin))
         .andExpect(status().isForbidden())
         .andExpect(jsonPath("$.code").value("FORBIDDEN"));
      verify(accounts).requireAdministrator(admin);
      verifyNoInteractions(runtimes);
   }

   @Test
   void neverReportsDrainedWithMissingOrDisabledExecutionRuntime() throws Exception {
      when(runtimes.getIfAvailable()).thenReturn(null,
         new AssistantExecutionRuntime(null, null, "ASSISTANT_EXECUTION_DISABLED"));
      MockMvc mvc = mvc();

      for (int check = 0; check < 2; check++) {
         mvc.perform(get(PATH).principal(admin))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.state").value("CONTROL_UNAVAILABLE"))
            .andExpect(jsonPath("$.inFlightAdmissions").value(0))
            .andExpect(jsonPath("$.inFlightExecutions").value(0))
            .andExpect(jsonPath("$.inFlightCancellations").value(0));
      }
   }

   private MockMvc mvc() {
      return MockMvcBuilders.standaloneSetup(new AssistantMaintenanceController(accounts, runtimes))
         .setControllerAdvice(new ApiV1ExceptionHandler()).build();
   }
}
