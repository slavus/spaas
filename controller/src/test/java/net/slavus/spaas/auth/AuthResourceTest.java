package net.slavus.spaas.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;

@QuarkusTest
class AuthResourceTest {

    private static final String LOGIN = "{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}";

    @Test
    void loginSetsCookieAndMeWorks() {
        String setCookie = given().contentType(ContentType.JSON).body(LOGIN)
                .when().post("/api/auth/login")
                .then().statusCode(204)
                .extract().header("Set-Cookie");
        org.junit.jupiter.api.Assertions.assertTrue(setCookie.startsWith("spaas_session="), setCookie);
        for (String attr : new String[] {"HttpOnly", "Secure", "SameSite=Strict", "Max-Age=43200"}) {
            org.junit.jupiter.api.Assertions.assertTrue(setCookie.contains(attr), attr + " u " + setCookie);
        }
        String token = setCookie.substring("spaas_session=".length(), setCookie.indexOf(';'));

        given().cookie("spaas_session", token)
                .when().get("/api/auth/me")
                .then().statusCode(200).body("username", equalTo("admin"));

        given().cookie("spaas_session", token)
                .when().post("/api/auth/logout")
                .then().statusCode(204);

        given().cookie("spaas_session", token)
                .when().get("/api/auth/me")
                .then().statusCode(401);
    }

    @Test
    void wrongPasswordIs401WithGenericMessage() {
        given().contentType(ContentType.JSON).body("{\"username\":\"admin\",\"password\":\"kriva\"}")
                .when().post("/api/auth/login")
                .then().statusCode(401).body(containsString("Neispravno korisničko ime ili lozinka"));
        given().contentType(ContentType.JSON).body("{\"username\":\"nepoznat\",\"password\":\"x\"}")
                .when().post("/api/auth/login")
                .then().statusCode(401).body(containsString("Neispravno korisničko ime ili lozinka"));
    }

    @Test
    void apiWithoutSessionIs401() {
        given().when().get("/api/auth/me").then().statusCode(401);
        given().when().get("/api/nesto").then().statusCode(401);
    }

    @Test
    void healthAndNonApiPathsArePublic() {
        given().when().get("/q/health").then().statusCode(200);
        given().when().get("/nesto-spa").then().statusCode(404);
    }
}
