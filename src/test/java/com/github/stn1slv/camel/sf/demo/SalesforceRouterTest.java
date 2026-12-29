package com.github.stn1slv.camel.sf.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.apache.camel.test.spring.junit6.UseAdviceWith;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Runs the routes against a small HTTP server that answers like the Salesforce REST API.
 * The CDC listener needs the streaming API, so its input is replaced here.
 */
@CamelSpringBootTest
@UseAdviceWith
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SalesforceRouterTest {

    private static final String CONTACT_ID = "003000000000001AAA";

    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer SALESFORCE = startSalesforce();

    @LocalServerPort
    private int port;

    @Autowired
    private CamelContext context;

    @Autowired
    private ProducerTemplate template;

    @DynamicPropertySource
    static void salesforceProperties(DynamicPropertyRegistry registry) {
        String url = "http://localhost:" + SALESFORCE.getAddress().getPort();
        registry.add("camel.component.salesforce.config.raw-payload", () -> "true");
        registry.add("camel.component.salesforce.authentication-type", () -> "CLIENT_CREDENTIALS");
        registry.add("camel.component.salesforce.client-id", () -> "test-id");
        registry.add("camel.component.salesforce.client-secret", () -> "test-secret");
        registry.add("camel.component.salesforce.instance-url", () -> url);
        registry.add("camel.component.salesforce.login-url", () -> url);
    }

    @BeforeEach
    void startRoutes() throws Exception {
        if (!context.getStatus().isStarted()) {
            AdviceWith.adviceWith(context, "Listener Salesforce CDC events", route -> {
                route.replaceFromWith("direct:cdc");
                route.weaveAddLast().to("mock:cdc");
            });
            AdviceWith.adviceWith(context, "Scheduler-based route: all contacts", route -> {
                route.replaceFromWith("direct:timer");
                route.weaveAddLast().to("mock:timer");
            });
            context.start();
        }
        MockEndpoint.resetMocks(context);
        REQUESTS.clear();
    }

    @AfterAll
    static void stopSalesforce() {
        SALESFORCE.stop(0);
    }

    @Test
    void returnsAllContacts() throws Exception {
        HttpResponse<String> response = call("GET", "/camel/contacts", null);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"Name\":\"John Smith\""), response.body());
        assertEquals(1, REQUESTS.size(), REQUESTS.toString());
        assertTrue(REQUESTS.get(0).matches("GET /services/data/v[0-9.]+/queryAll/\\?q=SELECT Id, Name, Email FROM Contact "), REQUESTS.toString());
    }

    @Test
    void returnsOneContact() throws Exception {
        HttpResponse<String> response = call("GET", "/camel/contacts/" + CONTACT_ID, null);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"Id\":\"" + CONTACT_ID + "\""), response.body());
        assertEquals(1, REQUESTS.size(), REQUESTS.toString());
        assertTrue(REQUESTS.get(0).matches("GET /services/data/v[0-9.]+/sobjects/Contact/" + CONTACT_ID + " "), REQUESTS.toString());
    }

    @Test
    void updatesOneContact() throws Exception {
        HttpResponse<String> response = call("PUT", "/camel/contacts/" + CONTACT_ID, "{\"LastName\":\"Smith\"}");

        assertTrue(response.statusCode() == 200 || response.statusCode() == 204, "status " + response.statusCode());
        assertEquals(1, REQUESTS.size(), REQUESTS.toString());
        assertTrue(REQUESTS.get(0).matches("PATCH /services/data/v[0-9.]+/sobjects/Contact/" + CONTACT_ID + " \\{\"LastName\":\"Smith\"}"),
                REQUESTS.toString());
    }

    @Test
    void timerReadsAllContacts() throws Exception {
        MockEndpoint timer = context.getEndpoint("mock:timer", MockEndpoint.class);
        timer.expectedMessageCount(1);

        template.sendBody("direct:timer", null);

        timer.assertIsSatisfied();
        assertEquals(1, REQUESTS.size(), REQUESTS.toString());
    }

    @Test
    void readsChangeEvent() throws Exception {
        MockEndpoint cdc = context.getEndpoint("mock:cdc", MockEndpoint.class);
        cdc.expectedMessageCount(1);
        cdc.message(0).body().convertToString().contains("LastName=Smith");

        template.sendBody("direct:cdc", "{\"LastName\":\"Smith\"}");

        cdc.assertIsSatisfied();
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Starts the server. Requests are kept as "METHOD path body", without the login. */
    private static HttpServer startSalesforce() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", exchange -> {
                String uri = URLDecoder.decode(exchange.getRequestURI().toString(), StandardCharsets.UTF_8);
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status = 200;
                String answer = "{\"Id\":\"" + CONTACT_ID + "\",\"Name\":\"John Smith\"}";
                if (uri.startsWith("/services/oauth2/token")) {
                    answer = "{\"access_token\":\"token\",\"token_type\":\"Bearer\",\"instance_url\":\"http://localhost:"
                            + exchange.getLocalAddress().getPort() + "\",\"id\":\"http://localhost/id/00D000000000001AAA/005000000000001AAA\"}";
                } else {
                    REQUESTS.add(exchange.getRequestMethod() + " " + uri + " " + body);
                    if (uri.contains("/queryAll/")) {
                        answer = "{\"totalSize\":1,\"done\":true,\"records\":[" + answer + "]}";
                    } else if ("PATCH".equals(exchange.getRequestMethod())) {
                        status = 204;
                    }
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
                if (status != 204) {
                    exchange.getResponseBody().write(bytes);
                }
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
