package io.pixledger.api;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.pixledger.application.AccountService;
import io.pixledger.application.TransferCommand;
import io.pixledger.application.TransferService;
import io.pixledger.domain.LedgerException;
import io.pixledger.domain.LedgerRepository;
import io.pixledger.domain.TransferResult;
import io.pixledger.infra.DynamoDbLedgerRepository;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * One Lambda behind every route ("lambdalith"): a single SnapStart snapshot,
 * a single warm pool, and routing that is plain, testable Java.
 */
public final class ApiHandler implements RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> {

    static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    private final AccountService accounts;
    private final TransferService transfers;

    /** Used by Lambda. Runs during init, so SnapStart captures everything done here in the snapshot. */
    public ApiHandler() {
        this(new DynamoDbLedgerRepository(
                DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                requireEnv("TABLE_NAME")));
        prime();
    }

    /**
     * SnapStart priming: run real but harmless requests during init, so the snapshot
     * already holds the loaded and initialized classes of the routing, Jackson, the
     * validation code and the DynamoDB SDK (request marshalling, signing, HTTP client).
     * Both requests target an account that does not exist, so they stop at a GetItem
     * that finds nothing: no writes, and no UUIDs are generated before the snapshot.
     */
    private void prime() {
        String nobody = "snapstart-priming";
        Map<String, Object> authorizer = new java.util.HashMap<>();
        authorizer.put("claims", Map.of("sub", nobody));
        APIGatewayProxyRequestEvent.ProxyRequestContext context = new APIGatewayProxyRequestEvent.ProxyRequestContext();
        context.setAuthorizer(authorizer);
        try {
            handleRequest(new APIGatewayProxyRequestEvent()
                    .withHttpMethod("GET")
                    .withResource("/accounts/{accountId}")
                    .withPathParameters(Map.of("accountId", nobody))
                    .withRequestContext(context), null);
            handleRequest(new APIGatewayProxyRequestEvent()
                    .withHttpMethod("POST")
                    .withResource("/transfers")
                    .withHeaders(Map.of("Idempotency-Key", "snapstart-priming-key"))
                    .withBody("{\"fromAccountId\":\"" + nobody + "\",\"toAccountId\":\"" + nobody
                            + "-2\",\"amount\":\"1.00\",\"description\":\"priming\"}")
                    .withRequestContext(context), null);
        } catch (RuntimeException e) {
            // Priming is an optimization only: never fail init because of it.
            System.err.println("SnapStart priming skipped: " + e);
        }
    }

    ApiHandler(LedgerRepository repository) {
        // UUIDs are generated per request (never during init), so SnapStart restores never share random state.
        Clock clock = Clock.systemUTC();
        this.accounts = new AccountService(repository, clock, () -> UUID.randomUUID().toString());
        this.transfers = new TransferService(repository, clock, () -> UUID.randomUUID().toString());
    }

    @Override
    public APIGatewayProxyResponseEvent handleRequest(APIGatewayProxyRequestEvent event, Context context) {
        try {
            String caller = callerId(event);
            String route = event.getHttpMethod() + " " + event.getResource();
            return switch (route) {
                case "POST /accounts" -> json(201, Views.AccountView.of(accounts.open(caller)));
                case "GET /accounts/{accountId}" ->
                        json(200, Views.AccountView.of(accounts.get(caller, pathParam(event, "accountId"))));
                case "POST /accounts/{accountId}/deposits" -> {
                    Views.DepositBody body = read(event, Views.DepositBody.class);
                    yield json(200, Views.AccountView.of(
                            accounts.deposit(caller, pathParam(event, "accountId"), body.amount())));
                }
                case "GET /accounts/{accountId}/statement" -> {
                    String accountId = pathParam(event, "accountId");
                    var entries = accounts.statement(caller, accountId, limit(event)).stream()
                            .map(Views.EntryView::of).toList();
                    yield json(200, new Views.StatementView(accountId, entries));
                }
                case "POST /transfers" -> {
                    Views.TransferBody body = read(event, Views.TransferBody.class);
                    TransferResult result = transfers.transfer(caller, header(event, "Idempotency-Key"),
                            new TransferCommand(body.fromAccountId(), body.toAccountId(), body.amount(), body.description()));
                    APIGatewayProxyResponseEvent response =
                            json(result.replayed() ? 200 : 201, Views.TransferView.of(result.transfer()));
                    response.getHeaders().put("Idempotent-Replayed", Boolean.toString(result.replayed()));
                    yield response;
                }
                default -> json(404, new Views.ErrorView("NOT_FOUND", "no route for " + route));
            };
        } catch (LedgerException e) {
            return json(e.code().httpStatus(), new Views.ErrorView(e.code().name(), e.getMessage()));
        } catch (UnauthenticatedException e) {
            return json(401, new Views.ErrorView("UNAUTHENTICATED", e.getMessage()));
        } catch (RuntimeException e) {
            log(context, "unhandled error: " + e);
            return json(500, new Views.ErrorView("INTERNAL_ERROR", "unexpected error"));
        }
    }

    /** The Cognito authorizer has already validated the token; its "sub" claim identifies the caller. */
    private static String callerId(APIGatewayProxyRequestEvent event) {
        return Optional.ofNullable(event.getRequestContext())
                .map(APIGatewayProxyRequestEvent.ProxyRequestContext::getAuthorizer)
                .map(authorizer -> authorizer.get("claims"))
                .filter(Map.class::isInstance)
                .map(claims -> ((Map<?, ?>) claims).get("sub"))
                .map(Object::toString)
                .filter(sub -> !sub.isBlank())
                .orElseThrow(() -> new UnauthenticatedException("missing caller identity"));
    }

    private static <T> T read(APIGatewayProxyRequestEvent event, Class<T> type) {
        if (event.getBody() == null || event.getBody().isBlank()) {
            throw LedgerException.invalid("request body is required");
        }
        try {
            return JSON.readValue(event.getBody(), type);
        } catch (JsonProcessingException e) {
            throw LedgerException.invalid("malformed JSON body: " + e.getOriginalMessage());
        }
    }

    private static String pathParam(APIGatewayProxyRequestEvent event, String name) {
        Map<String, String> params = event.getPathParameters();
        String value = params == null ? null : params.get(name);
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("missing path parameter " + name);
        }
        return value;
    }

    /** HTTP header names are case-insensitive. */
    private static String header(APIGatewayProxyRequestEvent event, String name) {
        Map<String, String> headers = event.getHeaders();
        if (headers == null) {
            return null;
        }
        return headers.entrySet().stream()
                .filter(h -> h.getKey() != null && h.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    private static int limit(APIGatewayProxyRequestEvent event) {
        Map<String, String> query = event.getQueryStringParameters();
        String raw = query == null ? null : query.get("limit");
        if (raw == null) {
            return 20;
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw LedgerException.invalid("limit must be an integer");
        }
    }

    private static APIGatewayProxyResponseEvent json(int status, Object body) {
        try {
            return new APIGatewayProxyResponseEvent()
                    .withStatusCode(status)
                    .withHeaders(new java.util.HashMap<>(Map.of("Content-Type", "application/json")))
                    .withBody(JSON.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void log(Context context, String message) {
        if (context != null && context.getLogger() != null) {
            context.getLogger().log(message);
        } else {
            System.err.println(message);
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("environment variable " + name + " is not set");
        }
        return value;
    }

    static final class UnauthenticatedException extends RuntimeException {
        UnauthenticatedException(String message) {
            super(message);
        }
    }
}
