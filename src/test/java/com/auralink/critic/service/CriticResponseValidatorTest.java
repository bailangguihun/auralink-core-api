package com.auralink.critic.service;

import static org.junit.jupiter.api.Assertions.*;

import com.auralink.critic.provider.CriticProviderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CriticResponseValidatorTest {
   private final ObjectMapper mapper = new ObjectMapper();
   private final CriticResponseValidator validator = new CriticResponseValidator(mapper);

   private JsonNode reportCases() throws IOException {
      try (var stream = getClass().getResourceAsStream("/critic-report-v1.json")) {
         assertNotNull(stream);
         JsonNode fixture = mapper.readTree(stream);
         assertEquals(1, fixture.required("version").intValue());
         return fixture.required("cases");
      }
   }

   @Test void validatesBothProfilesAndPreservesBlankBulletsInPersistedReports() throws IOException {
      Set<String> seen = new HashSet<>();
      for (var sample : reportCases()) {
         String id = sample.required("id").asText();
         String profile = sample.required("profile").asText();
         String scenario = sample.required("scenario").asText();
         assertEquals(profile + "__" + scenario, id);
         assertTrue(seen.add(id), id);
         JsonNode result = sample.required("result");
         boolean accepted = sample.required("accepted").asBoolean();
         assertEquals(!scenario.equals("blank-conclusion"), accepted, id);
         if (accepted) {
            assertEquals(result, mapper.readTree(validator.canonicalize(result, profile)), id);
         } else {
            assertInvalid(result, profile);
         }
      }
      assertEquals(Set.of(
         "authoritative_four__normal", "authoritative_four__blank-bullets", "authoritative_four__blank-conclusion",
         "requested_four__normal", "requested_four__blank-bullets", "requested_four__blank-conclusion"), seen);
   }

   @ParameterizedTest
   @ValueSource(strings = {"", "\t\n", "\u3000", "\u00a0", "\ufeff", "\u0085", "\u001c", " \u3000\u0085\ufeff"})
   void rejectsBlankFinalConclusionInLastDimension(String blank) throws IOException {
      for (var sample : reportCases()) {
         if ("normal".equals(sample.required("scenario").asText())) {
            JsonNode result = sample.required("result");
            ((ObjectNode) result.at("/report/dimension_assessments/3")).put("conclusion", blank);
            assertInvalid(result, sample.required("profile").asText());
         }
      }
   }

   private void assertInvalid(JsonNode result, String profile) {
      var exception = assertThrows(CriticProviderException.class, () -> validator.canonicalize(result, profile));
      assertEquals(CriticProviderException.Failure.INVALID_RESPONSE, exception.failure());
   }
}
