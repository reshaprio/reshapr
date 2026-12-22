/*
 * Copyright The Reshapr Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.reshapr.ctrl.rest.v1;

import io.reshapr.ctrl.model.User;
import io.reshapr.ctrl.model.UserStatus;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.smallrye.jwt.build.Jwt;
import jakarta.enterprise.context.control.ActivateRequestContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests verifying tenant isolation on {@link TokenResource}.
 * @author laurent
 */
@QuarkusTest
@TestProfile(SecretResourceTest.RandomPostgresPortProfile.class)
@ActivateRequestContext
class TokenResourceTest {

   /** Signs a short-lived JWT carrying the given organization id as the {@code org} claim. */
   private String signToken(String tenantId) {
      return Jwt.issuer("https://app.reshapr.io")
            .subject("test-user-" + tenantId)
            .upn("test-user-" + tenantId)
            .groups("user")
            .expiresIn(Duration.ofMinutes(5))
            .claim("org", tenantId)
            .sign();
   }

   @Test
   void apiTokenOfAnotherOrganizationCannotBeDeleted() {
      String owner = "test-org-" + UUID.randomUUID();
      String intruder = "test-org-" + UUID.randomUUID();
      String ownerToken = signToken(owner);
      String intruderToken = signToken(intruder);
      QuarkusTransaction.requiringNew().run(() -> {
         User user = new User();
         user.username = "test-user-" + owner;
         user.email = user.username + "@example.com";
         user.status = UserStatus.REGISTERED;
         user.persist();
      });

      String tokenId = given().header("Authorization", "Bearer " + ownerToken)
            .contentType(ContentType.JSON)
            .body("{\"name\":\"gw-token\",\"validityDays\":30}")
            .when().post("/api/v1/tokens/apiTokens")
            .then().statusCode(201)
            .extract().jsonPath().getString("id");

      given().header("Authorization", "Bearer " + intruderToken)
            .when().delete("/api/v1/tokens/apiTokens/{id}", tokenId)
            .then().statusCode(404);

      List<?> ownerTokens = given().header("Authorization", "Bearer " + ownerToken)
            .when().get("/api/v1/tokens/apiTokens")
            .then().statusCode(200).extract().jsonPath().getList("$");
      assertEquals(1, ownerTokens.size());

      given().header("Authorization", "Bearer " + ownerToken)
            .when().delete("/api/v1/tokens/apiTokens/{id}", tokenId)
            .then().statusCode(204);
   }
}
