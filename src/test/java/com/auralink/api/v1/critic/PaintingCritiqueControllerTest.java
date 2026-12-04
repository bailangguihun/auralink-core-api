package com.auralink.api.v1.critic;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.auralink.api.v1.error.ApiV1ExceptionHandler;
import com.auralink.assistant.AssistantAttachmentStorage;
import com.auralink.assistant.AssistantProperties;
import com.auralink.catalogcritic.CatalogCriticProperties;
import com.auralink.catalogcritic.PostgresCatalogCriticStore;
import com.auralink.catalogcritic.PostgresPaintingCritiqueService;
import com.auralink.catalogread.CatalogMediaService;
import com.auralink.catalogread.CatalogReadStore;
import com.auralink.config.properties.CriticProperties;
import com.auralink.critic.provider.CriticEvaluationProvider;
import com.auralink.critic.service.CriticResponseValidator;
import com.auralink.critic.service.PaintingCritiqueAdmission;
import com.auralink.critic.service.PaintingCritiqueService;
import com.auralink.critic.service.PaintingCritiqueTaskStore;
import com.auralink.entity.Painting;
import com.auralink.entity.PaintingCritique;
import com.auralink.service.CurrentUserService;
import com.auralink.service.media.MediaAssetStorageService;
import com.auralink.service.painting.PaintingQueryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PaintingCritiqueControllerTest {
   @TempDir Path directory;
   private final CurrentUserService users = mock(CurrentUserService.class);
   private final CriticProperties properties = mock(CriticProperties.class);
   private final ObjectMapper mapper = new ObjectMapper();
   private Path root;
   private PaintingCritiqueAdmission admission;

   @BeforeEach void configureExplicitPrivateRoot() throws Exception {
      root = Files.createDirectory(directory.resolve("private"), PosixFilePermissions.asFileAttribute(
         PosixFilePermissions.fromString("rwx------")));
      var assistant = new AssistantProperties();
      assistant.setAttachmentRoot(root.toString());
      var beans = new StaticListableBeanFactory();
      admission = new PaintingCritiqueAdmission(assistant, beans.getBeanProvider(AssistantAttachmentStorage.class));
      when(properties.isConfigured()).thenReturn(true);
   }

   @Test void capabilityTracksLiveMarkerAndLegacyHistoryStillWorks() throws Exception {
      var service = spy(legacyService());
      var painting = mock(Painting.class);
      when(painting.getPublicId()).thenReturn("painting-1");
      var completed = mock(PaintingCritique.class);
      when(completed.getPublicId()).thenReturn("critique-1");
      when(completed.getPainting()).thenReturn(painting);
      when(completed.getStatus()).thenReturn("SUCCEEDED");
      doReturn(completed).when(service).current("painting-1");
      var mvc = mvc(service, null);

      mvc.perform(get("/api/v1/critic/capability"))
         .andExpect(status().isOk())
         .andExpect(jsonPath("$.submissionAvailable").value(true))
         .andExpect(jsonPath("$.reason").value("READY_FOR_CONTROLLED_EVALUATION"));
      Path marker = pause();
      expectPaused(mvc);
      mvc.perform(get("/api/v1/paintings/painting-1/critic"))
         .andExpect(status().isOk())
         .andExpect(jsonPath("$.critiqueId").value("critique-1"))
         .andExpect(jsonPath("$.status").value("SUCCEEDED"));
      Files.delete(marker);
      mvc.perform(get("/api/v1/critic/capability"))
         .andExpect(status().isOk())
         .andExpect(jsonPath("$.submissionAvailable").value(true));
      verifyNoInteractions(users);
   }

   @Test void postgresSubmitRefusesBeforePreparingAUserOrDatabaseTask() throws Exception {
      var store = mock(PostgresCatalogCriticStore.class);
      var postgres = new PostgresPaintingCritiqueService(users, mock(CatalogReadStore.class),
         mock(CatalogMediaService.class), properties, new CatalogCriticProperties(), store,
         mock(CriticEvaluationProvider.class), mock(CriticResponseValidator.class), mock(ThreadPoolTaskExecutor.class),
         mapper, admission);
      pause();
      expectPaused(mvc(legacyService(), postgres));
      verifyNoInteractions(users, store);
   }

   private void expectPaused(MockMvc mvc) throws Exception {
      mvc.perform(get("/api/v1/critic/capability"))
         .andExpect(status().isOk())
         .andExpect(header().string("Cache-Control", "no-store"))
         .andExpect(jsonPath("$.submissionAvailable").value(false))
         .andExpect(jsonPath("$.reason").value("CRITIC_PAUSED_DRAINED"));
      mvc.perform(post("/api/v1/paintings/painting-1/critic"))
         .andExpect(status().isServiceUnavailable())
         .andExpect(jsonPath("$.code").value("CRITIC_SUBMISSIONS_PAUSED"));
   }

   private PaintingCritiqueService legacyService() {
      return new PaintingCritiqueService(users, mock(PaintingQueryService.class), properties,
         mock(PaintingCritiqueTaskStore.class), mock(CriticEvaluationProvider.class), mock(CriticResponseValidator.class),
         mock(MediaAssetStorageService.class), mock(ThreadPoolTaskExecutor.class), admission);
   }

   private MockMvc mvc(PaintingCritiqueService service, PostgresPaintingCritiqueService postgres) {
      var beans = new StaticListableBeanFactory();
      if (postgres != null) {
         beans.addBean("postgres", postgres);
      }
      return MockMvcBuilders.standaloneSetup(new PaintingCritiqueController(service, mapper,
         beans.getBeanProvider(PostgresPaintingCritiqueService.class), admission))
         .setControllerAdvice(new ApiV1ExceptionHandler())
         .build();
   }

   private Path pause() throws Exception {
      Path marker = Files.createFile(root.resolve(".painting-critique-suspended-v1"),
         PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      return Files.writeString(marker, "ArtLIVE painting critique submissions suspended v1\n");
   }
}
