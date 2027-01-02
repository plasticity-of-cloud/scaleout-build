/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane;

import static io.restassured.RestAssured.given;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/** Proves the HTTP surface fails closed before any AWS lifecycle call. */
@QuarkusTest
class DockerControlPlaneAuthenticationTest {
    @Test
    void rejectsRequestsWithoutLambdaVerifiedCallerContext() {
        given().when().post("/docker-leases").then().statusCode(401);
    }
}
