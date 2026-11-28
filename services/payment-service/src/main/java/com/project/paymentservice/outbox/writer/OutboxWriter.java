package com.project.paymentservice.outbox.writer;

/**
 * Appends a durable event intent to the {@code outbox_events} table.
 *
 * <h3>Contract</h3>
 * <ul>
 *   <li>Must be called within an existing transaction
 *       ({@code Propagation.MANDATORY} — throws if none is active).</li>
 *   <li>The append is atomic with the caller's business operation:
 *       if the surrounding transaction rolls back, the outbox row disappears too.</li>
 *   <li>Uses {@code ON CONFLICT (deduplication_key) DO NOTHING} — never throws
 *       on a duplicate key; returns {@link OutboxAppendResult#ALREADY_EXISTS} instead.</li>
 * </ul>
 *
 * <h3>What this interface does NOT do</h3>
 * <ul>
 *   <li>Does not publish to Kafka.</li>
 *   <li>Does not manage {@code status}, {@code lock_token}, or retry scheduling.</li>
 *   <li>Does not generate {@code occurredAt} — that must come from the domain layer.</li>
 * </ul>
 */
public interface OutboxWriter {

    /**
     * Appends one outbox row within the caller's active transaction.
     *
     * @param request all data for the outbox row; see {@link OutboxAppendRequest}
     * @return {@link OutboxAppendResult#INSERTED} on success,
     *         {@link OutboxAppendResult#ALREADY_EXISTS} if the deduplication key was already present
     * @throws org.springframework.transaction.IllegalTransactionStateException
     *         if called outside an active transaction
     */
    OutboxAppendResult append(OutboxAppendRequest request);
}
