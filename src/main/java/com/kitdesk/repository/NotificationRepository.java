package com.kitdesk.repository;

import com.kitdesk.domain.Notification;
import com.kitdesk.domain.NotificationStatus;
import com.kitdesk.domain.Reservation;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface NotificationRepository extends JpaRepository<Notification, Long> {

    /**
     * The worker's pick: the oldest due PENDING email, locked until the transaction ends.
     * {@code SKIP LOCKED} makes a second worker (another instance of the app, or an overlapping
     * run) skip a row someone is already sending and take the next one, instead of waiting for it
     * and then sending it again. Emails already tried since {@code runStart} are left out, so one
     * run tries each email at most once, whatever the wait between attempts is. Must be called
     * inside a transaction.
     */
    @Query(value = """
            SELECT * FROM notifications
            WHERE status = 'PENDING' AND next_attempt_at <= :runStart
              AND (last_attempt_at IS NULL OR last_attempt_at < :runStart)
            ORDER BY next_attempt_at, id
            LIMIT 1
            FOR UPDATE SKIP LOCKED""", nativeQuery = true)
    Optional<Notification> lockNextDue(@Param("runStart") Instant runStart);

    /**
     * Loads one email and locks its row ({@code SELECT ... FOR UPDATE}), for the staff retry:
     * two retries of the same email at once run one after the other, so the second one sees it
     * is already PENDING and is refused.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from Notification n where n.publicId = :publicId")
    Optional<Notification> lockByPublicId(@Param("publicId") String publicId);

    /** The staff list for one status, newest first. */
    @Query("""
            select n from Notification n join fetch n.reservation
            where n.status = :status
            order by n.createdAt desc, n.id desc""")
    List<Notification> findByStatusNewestFirst(@Param("status") NotificationStatus status);

    List<Notification> findByReservationOrderByIdAsc(Reservation reservation);
}
