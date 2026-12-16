package io.pixledger.infra;

import io.pixledger.domain.Account;
import io.pixledger.domain.Entry;
import io.pixledger.domain.EntryType;
import io.pixledger.domain.IdempotencyKey;
import io.pixledger.domain.LedgerException;
import io.pixledger.domain.LedgerRepository;
import io.pixledger.domain.Transfer;
import io.pixledger.domain.TransferResult;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Single-table design:
 * <pre>
 * PK                          SK                       entityType
 * ACCOUNT#{id}                META                     ACCOUNT      (balanceCents, ownerId, version)
 * ACCOUNT#{id}                ENTRY#{iso-time}#{ref}   ENTRY        (statement line)
 * TRANSFER#{id}               TRANSFER                 TRANSFER     (read by the risk Lambda via Streams)
 * IDEMPOTENCY#{owner}#{key}   IDEMPOTENCY              IDEMPOTENCY  (expires through TTL)
 * </pre>
 */
public final class DynamoDbLedgerRepository implements LedgerRepository {

    static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);

    // Positions inside the transfer transaction; cancellation reasons come back in the same order.
    private static final int IDEMPOTENCY_ITEM = 0;
    private static final int SOURCE_ITEM = 1;
    private static final int DESTINATION_ITEM = 2;

    private static final String CONDITIONAL_CHECK_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";

    private final DynamoDbClient ddb;
    private final String table;

    public DynamoDbLedgerRepository(DynamoDbClient ddb, String table) {
        this.ddb = ddb;
        this.table = table;
    }

    @Override
    public void createAccount(Account account) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("PK", s(accountPk(account.id())));
        item.put("SK", s("META"));
        item.put("entityType", s("ACCOUNT"));
        item.put("accountId", s(account.id()));
        item.put("ownerId", s(account.ownerId()));
        item.put("balanceCents", n(account.balanceCents()));
        item.put("version", n(0));
        item.put("createdAt", s(account.createdAt().toString()));
        try {
            ddb.putItem(r -> r.tableName(table).item(item).conditionExpression("attribute_not_exists(PK)"));
        } catch (ConditionalCheckFailedException e) {
            throw new IllegalStateException("account id collision: " + account.id(), e);
        }
    }

    @Override
    public Optional<Account> findAccount(String accountId) {
        GetItemResponse response = ddb.getItem(r -> r.tableName(table)
                .key(key(accountPk(accountId), "META"))
                .consistentRead(true));
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        Map<String, AttributeValue> item = response.item();
        return Optional.of(new Account(
                item.get("accountId").s(),
                item.get("ownerId").s(),
                Long.parseLong(item.get("balanceCents").n()),
                Instant.parse(item.get("createdAt").s())));
    }

    @Override
    public TransferResult transfer(Transfer transfer, IdempotencyKey idempotencyKey, String requestHash) {
        String idempotencyPk = "IDEMPOTENCY#" + idempotencyKey.ownerId() + "#" + idempotencyKey.value();
        long now = transfer.createdAt().getEpochSecond();
        AttributeValue amount = n(transfer.amountCents());
        String sortTime = transfer.createdAt().toString();

        Map<String, AttributeValue> idempotencyItem = new HashMap<>();
        idempotencyItem.put("PK", s(idempotencyPk));
        idempotencyItem.put("SK", s("IDEMPOTENCY"));
        idempotencyItem.put("entityType", s("IDEMPOTENCY"));
        idempotencyItem.put("transferId", s(transfer.id()));
        idempotencyItem.put("requestHash", s(requestHash));
        idempotencyItem.put("ttl", n(now + IDEMPOTENCY_TTL.toSeconds()));

        Map<String, AttributeValue> transferItem = new HashMap<>();
        transferItem.put("PK", s("TRANSFER#" + transfer.id()));
        transferItem.put("SK", s("TRANSFER"));
        transferItem.put("entityType", s("TRANSFER"));
        transferItem.put("transferId", s(transfer.id()));
        transferItem.put("fromAccountId", s(transfer.fromAccountId()));
        transferItem.put("toAccountId", s(transfer.toAccountId()));
        transferItem.put("amountCents", amount);
        transferItem.put("description", s(transfer.description()));
        transferItem.put("createdAt", s(sortTime));

        List<TransactWriteItem> items = List.of(
                // 0. Claim the idempotency key. TTL deletion can lag by hours, so an
                //    expired record that still exists counts as free.
                TransactWriteItem.builder().put(Put.builder()
                        .tableName(table)
                        .item(idempotencyItem)
                        .conditionExpression("attribute_not_exists(PK) OR #ttl < :now")
                        .expressionAttributeNames(Map.of("#ttl", "ttl"))
                        .expressionAttributeValues(Map.of(":now", n(now)))
                        .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                        .build()).build(),
                // 1. Debit the source only if the balance covers it (no negative balances, no read-then-write race).
                TransactWriteItem.builder().update(Update.builder()
                        .tableName(table)
                        .key(key(accountPk(transfer.fromAccountId()), "META"))
                        .updateExpression("SET balanceCents = balanceCents - :amt, #v = #v + :one")
                        .conditionExpression("attribute_exists(PK) AND balanceCents >= :amt")
                        .expressionAttributeNames(Map.of("#v", "version"))
                        .expressionAttributeValues(Map.of(":amt", amount, ":one", n(1)))
                        .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                        .build()).build(),
                // 2. Credit the destination, which must exist.
                TransactWriteItem.builder().update(Update.builder()
                        .tableName(table)
                        .key(key(accountPk(transfer.toAccountId()), "META"))
                        .updateExpression("SET balanceCents = balanceCents + :amt, #v = #v + :one")
                        .conditionExpression("attribute_exists(PK)")
                        .expressionAttributeNames(Map.of("#v", "version"))
                        .expressionAttributeValues(Map.of(":amt", amount, ":one", n(1)))
                        .build()).build(),
                // 3-5. The transfer itself and one statement line per side.
                TransactWriteItem.builder().put(Put.builder().tableName(table).item(transferItem).build()).build(),
                TransactWriteItem.builder().put(Put.builder().tableName(table).item(entryItem(new Entry(
                        transfer.fromAccountId(), transfer.id(), EntryType.DEBIT, transfer.amountCents(),
                        transfer.toAccountId(), transfer.createdAt()))).build()).build(),
                TransactWriteItem.builder().put(Put.builder().tableName(table).item(entryItem(new Entry(
                        transfer.toAccountId(), transfer.id(), EntryType.CREDIT, transfer.amountCents(),
                        transfer.fromAccountId(), transfer.createdAt()))).build()).build());

        try {
            ddb.transactWriteItems(r -> r.transactItems(items));
            return new TransferResult(transfer, false);
        } catch (TransactionCanceledException e) {
            return handleCancellation(e, idempotencyPk, requestHash, transfer);
        }
    }

    private TransferResult handleCancellation(TransactionCanceledException e, String idempotencyPk,
                                              String requestHash, Transfer attempted) {
        List<CancellationReason> reasons = e.hasCancellationReasons() ? e.cancellationReasons() : List.of();

        if (failedCondition(reasons, IDEMPOTENCY_ITEM)) {
            Map<String, AttributeValue> previous = reasons.get(IDEMPOTENCY_ITEM).item();
            if (previous == null || previous.isEmpty()) {
                previous = getItem(idempotencyPk, "IDEMPOTENCY")
                        .orElseThrow(() -> new IllegalStateException("idempotency record vanished", e));
            }
            if (!requestHash.equals(previous.get("requestHash").s())) {
                throw LedgerException.idempotencyConflict();
            }
            String transferId = previous.get("transferId").s();
            Transfer original = findTransfer(transferId)
                    .orElseThrow(() -> new IllegalStateException("transfer " + transferId + " missing", e));
            return new TransferResult(original, true);
        }
        if (failedCondition(reasons, SOURCE_ITEM)) {
            Map<String, AttributeValue> source = reasons.get(SOURCE_ITEM).item();
            if (source == null || source.isEmpty()) {
                throw LedgerException.accountNotFound(attempted.fromAccountId());
            }
            throw LedgerException.insufficientFunds();
        }
        if (failedCondition(reasons, DESTINATION_ITEM)) {
            throw LedgerException.accountNotFound(attempted.toAccountId());
        }
        if (reasons.stream().anyMatch(r -> TRANSACTION_CONFLICT.equals(r.code()))) {
            // Another transaction touched the same account at the same moment.
            // Nothing was written, so retrying with the same Idempotency-Key is safe.
            throw LedgerException.concurrentUpdate();
        }
        throw e;
    }

    @Override
    public void deposit(Entry deposit) {
        List<TransactWriteItem> items = List.of(
                TransactWriteItem.builder().update(Update.builder()
                        .tableName(table)
                        .key(key(accountPk(deposit.accountId()), "META"))
                        .updateExpression("SET balanceCents = balanceCents + :amt, #v = #v + :one")
                        .conditionExpression("attribute_exists(PK)")
                        .expressionAttributeNames(Map.of("#v", "version"))
                        .expressionAttributeValues(Map.of(":amt", n(deposit.amountCents()), ":one", n(1)))
                        .build()).build(),
                TransactWriteItem.builder().put(Put.builder().tableName(table).item(entryItem(deposit)).build()).build());
        try {
            ddb.transactWriteItems(r -> r.transactItems(items));
        } catch (TransactionCanceledException e) {
            List<CancellationReason> reasons = e.hasCancellationReasons() ? e.cancellationReasons() : List.of();
            if (failedCondition(reasons, 0)) {
                throw LedgerException.accountNotFound(deposit.accountId());
            }
            if (reasons.stream().anyMatch(r -> TRANSACTION_CONFLICT.equals(r.code()))) {
                throw LedgerException.concurrentUpdate();
            }
            throw e;
        }
    }

    @Override
    public List<Entry> statement(String accountId, int limit) {
        return ddb.query(r -> r.tableName(table)
                        .keyConditionExpression("PK = :pk AND begins_with(SK, :prefix)")
                        .expressionAttributeValues(Map.of(":pk", s(accountPk(accountId)), ":prefix", s("ENTRY#")))
                        .scanIndexForward(false)
                        .limit(limit))
                .items().stream()
                .map(DynamoDbLedgerRepository::toEntry)
                .toList();
    }

    Optional<Transfer> findTransfer(String transferId) {
        return getItem("TRANSFER#" + transferId, "TRANSFER").map(item -> new Transfer(
                item.get("transferId").s(),
                item.get("fromAccountId").s(),
                item.get("toAccountId").s(),
                Long.parseLong(item.get("amountCents").n()),
                item.get("description").s(),
                Instant.parse(item.get("createdAt").s())));
    }

    private Optional<Map<String, AttributeValue>> getItem(String pk, String sk) {
        GetItemResponse response = ddb.getItem(r -> r.tableName(table).key(key(pk, sk)).consistentRead(true));
        return response.hasItem() && !response.item().isEmpty() ? Optional.of(response.item()) : Optional.empty();
    }

    private static Map<String, AttributeValue> entryItem(Entry entry) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("PK", s(accountPk(entry.accountId())));
        item.put("SK", s("ENTRY#" + entry.createdAt() + "#" + entry.referenceId()));
        item.put("entityType", s("ENTRY"));
        item.put("accountId", s(entry.accountId()));
        item.put("referenceId", s(entry.referenceId()));
        item.put("entryType", s(entry.type().name()));
        item.put("amountCents", n(entry.amountCents()));
        item.put("createdAt", s(entry.createdAt().toString()));
        if (entry.counterpartyAccountId() != null) {
            item.put("counterpartyAccountId", s(entry.counterpartyAccountId()));
        }
        return item;
    }

    private static Entry toEntry(Map<String, AttributeValue> item) {
        AttributeValue counterparty = item.get("counterpartyAccountId");
        return new Entry(
                item.get("accountId").s(),
                item.get("referenceId").s(),
                EntryType.valueOf(item.get("entryType").s()),
                Long.parseLong(item.get("amountCents").n()),
                counterparty == null ? null : counterparty.s(),
                Instant.parse(item.get("createdAt").s()));
    }

    private static boolean failedCondition(List<CancellationReason> reasons, int index) {
        return reasons.size() > index && CONDITIONAL_CHECK_FAILED.equals(reasons.get(index).code());
    }

    private static String accountPk(String accountId) {
        return "ACCOUNT#" + accountId;
    }

    private static Map<String, AttributeValue> key(String pk, String sk) {
        return Map.of("PK", s(pk), "SK", s(sk));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }
}
