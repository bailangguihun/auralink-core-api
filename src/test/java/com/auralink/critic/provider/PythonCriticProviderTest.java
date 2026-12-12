package com.auralink.critic.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.auralink.config.properties.CriticProperties;
import com.auralink.critic.provider.CriticProviderException.Failure;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class PythonCriticProviderTest {
   @TempDir Path temp;

   @ParameterizedTest
   @CsvSource({
      "BAD_GATEWAY, INVALID_RESPONSE, INVALID_RESPONSE",
      "BAD_GATEWAY, , UNAVAILABLE",
      "BAD_GATEWAY, OTHER, UNAVAILABLE",
      "SERVICE_UNAVAILABLE, INVALID_RESPONSE, UNAVAILABLE"
   })
   void onlyExplicitlyMarkedBadGatewayMeansInvalidReport(HttpStatus status, String marker, Failure expected) throws IOException {
      CriticProperties properties = new CriticProperties();
      properties.setEnabled(true);
      properties.setInternalToken("test-token");
      properties.setModelIdentity("stub");
      properties.setServiceUrl("http://127.0.0.1:19085");
      var builder = RestClient.builder();
      var server = MockRestServiceServer.bindTo(builder).build();
      var response = withStatus(status);
      if (marker != null) {
         response.header("X-Auralink-Critic-Error", marker);
      }
      server.expect(requestTo("http://127.0.0.1:19085/api/v1/evaluations")).andRespond(response);
      var provider = new PythonCriticProvider(builder.build(), properties);
      var image = new FileSystemResource(Files.createFile(temp.resolve("fixture.jpg")));
      var request = new CriticEvaluationProvider.Request("authoritative_four", null, image);

      var failure = assertThrows(CriticProviderException.class, () -> provider.evaluate(request));
      assertEquals(expected, failure.failure());
      server.verify();
   }
}
