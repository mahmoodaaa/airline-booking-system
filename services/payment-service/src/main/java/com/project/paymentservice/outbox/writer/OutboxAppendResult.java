package com.project.paymentservice.outbox.writer;

/**
 * Result of an {@link OutboxWriter#append} call.
 *
 * <p>Because the insert uses {@code ON CONFLICT (deduplication_key) DO NOTHING},
 * no exception is thrown on a duplicate. The caller receives an explicit signal instead.
 *
 * <ul>
 *   <li>{@link #INSERTED}       — a new row was written.</li>
 *   <li>{@link #ALREADY_EXISTS} — {@code ON CONFLICT DO NOTHING} skipped the insert
 *       because {@code deduplication_key} already existed. The writer does not
 *       decide whether that is fatal; the calling domain transaction does.</li>
 * </ul>
 */
public enum OutboxAppendResult {
    INSERTED,
    ALREADY_EXISTS
}
