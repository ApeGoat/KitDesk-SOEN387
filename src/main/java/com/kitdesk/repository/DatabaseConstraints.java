package com.kitdesk.repository;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/** Recognises which database rule refused a write, so the service can give the right error. */
public final class DatabaseConstraints {

    /** PostgreSQL's SQL state for "exclusion constraint violated". */
    static final String EXCLUSION_VIOLATION = "23P01";
    /** PostgreSQL's SQL state for "unique (or primary key) constraint violated". */
    static final String UNIQUE_VIOLATION = "23505";
    /** PostgreSQL's SQL state for "deadlock detected": it aborted this transaction to break a cycle. */
    static final String DEADLOCK_DETECTED = "40P01";
    /** PostgreSQL's SQL state for "could not serialize access due to concurrent update". */
    static final String SERIALIZATION_FAILURE = "40001";

    private DatabaseConstraints() {
    }

    /**
     * True if {@code e} (or one of its causes) is the exclusion constraint refusing an overlapping
     * active reservation for the same unit: the backstop behind the row locks.
     *
     * <p>Reads the structured error PostgreSQL sends back (SQL state 23P01 and the constraint's
     * name), not the wording of the message, which could change between versions or languages.
     */
    public static boolean isReservationOverlap(Throwable e) {
        return violates(e, EXCLUSION_VIOLATION, ReservationRepository.OVERLAP_CONSTRAINT);
    }

    /**
     * True if {@code e} (or one of its causes) is the idempotency table's primary key refusing a
     * second row for the same user and key: another request with this key committed first.
     */
    public static boolean isIdempotencyKeyClash(Throwable e) {
        return violates(e, UNIQUE_VIOLATION, IdempotencyRepository.KEY_CONSTRAINT);
    }

    /**
     * True if PostgreSQL aborted this transaction because it collided with another one running at
     * the same time (deadlock or serialization failure), rather than because a rule was broken.
     *
     * <p>Two bookings of the same unit that both reach the exclusion constraint check at once can
     * each end up waiting on the other's uncommitted row. PostgreSQL then aborts one of them as a
     * deadlock instead of reporting the overlap. The row locks prevent this; it only happens when
     * the locks are bypassed, as in the "without locks" race tests.
     */
    public static boolean isConcurrencyAbort(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql
                    && (DEADLOCK_DETECTED.equals(sql.getSQLState()) || SERIALIZATION_FAILURE.equals(sql.getSQLState()))) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static boolean violates(Throwable e, String sqlState, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException cve && constraint.equals(cve.getConstraintName())) {
                return true;
            }
            if (t instanceof PSQLException pg && sqlState.equals(pg.getSQLState())) {
                ServerErrorMessage details = pg.getServerErrorMessage();
                if (details != null && constraint.equals(details.getConstraint())) {
                    return true;
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
