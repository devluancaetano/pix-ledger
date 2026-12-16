package io.pixledger.api;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.databind.JsonNode;
import io.pixledger.support.InMemoryLedgerRepository;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiHandlerTest {

    private final ApiHandler handler = new ApiHandler(new InMemoryLedgerRepository());

    @Test
    void endToEndTransferFlow() throws Exception {
        String alice = id(call("alice", "POST", "/accounts", null, null, null), "accountId");
        String bob = id(call("bob", "POST", "/accounts", null, null, null), "accountId");
        call("alice", "POST", "/accounts/{accountId}/deposits", Map.of("accountId", alice), "{\"amount\":\"50.00\"}", null);

        String body = "{\"fromAccountId\":\"" + alice + "\",\"toAccountId\":\"" + bob + "\",\"amount\":\"20.00\"}";
        APIGatewayProxyResponseEvent created = call("alice", "POST", "/transfers", null, body, "abc-12345678");
        assertEquals(201, created.getStatusCode());
        assertEquals("false", created.getHeaders().get("Idempotent-Replayed"));

        APIGatewayProxyResponseEvent replay = call("alice", "POST", "/transfers", null, body, "abc-12345678");
        assertEquals(200, replay.getStatusCode());
        assertEquals("true", replay.getHeaders().get("Idempotent-Replayed"));

        APIGatewayProxyResponseEvent account = call("alice", "GET", "/accounts/{accountId}", Map.of("accountId", alice), null, null);
        assertEquals("30.00", ApiHandler.JSON.readTree(account.getBody()).get("balance").asText());
    }

    @Test
    void mapsErrorsToHttpStatuses() {
        String alice = id(call("alice", "POST", "/accounts", null, null, null), "accountId");
        assertEquals(400, call("alice", "POST", "/transfers", null,
                "{\"fromAccountId\":\"" + alice + "\",\"toAccountId\":\"x\",\"amount\":\"1.00\"}", null).getStatusCode());
        assertEquals(400, call("alice", "POST", "/transfers", null, "{not json", "abc-12345678").getStatusCode());
        assertEquals(404, call("mallory", "GET", "/accounts/{accountId}", Map.of("accountId", alice), null, null).getStatusCode());
        assertEquals(401, call(null, "POST", "/accounts", null, null, null).getStatusCode());
    }

    private APIGatewayProxyResponseEvent call(String sub, String method, String resource,
                                              Map<String, String> path, String body, String idempotencyKey) {
        var context = new APIGatewayProxyRequestEvent.ProxyRequestContext();
        if (sub != null) {
            Map<String, Object> authorizer = new HashMap<>();
            authorizer.put("claims", Map.of("sub", sub));
            context.setAuthorizer(authorizer);
        }
        Map<String, String> headers = new HashMap<>();
        if (idempotencyKey != null) {
            headers.put("idempotency-key", idempotencyKey);
        }
        var event = new APIGatewayProxyRequestEvent()
                .withHttpMethod(method)
                .withResource(resource)
                .withPathParameters(path)
                .withHeaders(headers)
                .withBody(body)
                .withRequestContext(context);
        return handler.handleRequest(event, null);
    }

    private static String id(APIGatewayProxyResponseEvent response, String field) {
        try {
            JsonNode node = ApiHandler.JSON.readTree(response.getBody());
            return node.get(field).asText();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
