package com.kitdesk.service;

import com.kitdesk.config.CorrelationIdFilter;
import com.kitdesk.domain.Notification;
import com.kitdesk.domain.NotificationType;
import com.kitdesk.domain.Reservation;
import com.kitdesk.repository.NotificationRepository;
import java.time.Clock;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Puts an email in the outbox. Called by the booking use cases <b>inside their own
 * transaction</b> ({@link Propagation#MANDATORY} makes that a rule, not a habit): the email row
 * commits with the booking change, or neither does. Nothing is sent here; {@link OutboxWorker}
 * sends it later, so a slow or broken email provider never slows down or fails a booking.
 */
@Component
public class Outbox {

    private final NotificationRepository notifications;
    private final Clock clock;

    public Outbox(NotificationRepository notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Notification bookingConfirmed(Reservation r) {
        String subject = "Your Kit Desk booking is confirmed: " + r.getUnit().getAssetTag();
        String body = """
                Hi %s,

                You're booked for %s (unit %s) from %s to %s.
                Pick it up at the desk any day from %s to %s. A booking you don't pick up by %s expires.
                If you no longer need it, please cancel so another student can use it.

                Reservation: %s
                -- Kit Desk""".formatted(r.getStudent().getFullName(), r.getUnit().getModel().getDisplayName(),
                r.getUnit().getAssetTag(), r.getStartDate(), r.getEndDate(), r.getStartDate(), r.getEndDate(),
                r.getEndDate(), r.getPublicId());
        return queue(r, NotificationType.CONFIRMATION, subject, body);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Notification bookingCancelled(Reservation r, boolean byDesk) {
        String subject = "Your Kit Desk booking was cancelled: " + r.getUnit().getAssetTag();
        String who = byDesk
                ? "The equipment desk cancelled your booking"
                : "You cancelled your booking";
        String body = """
                Hi %s,

                %s of %s (unit %s) for %s to %s.%s

                Reservation: %s
                -- Kit Desk""".formatted(r.getStudent().getFullName(), who,
                r.getUnit().getModel().getDisplayName(), r.getUnit().getAssetTag(), r.getStartDate(),
                r.getEndDate(), byDesk ? " Please come by or reply to the desk if you still need gear." : "",
                r.getPublicId());
        return queue(r, NotificationType.CANCELLATION, subject, body);
    }

    private Notification queue(Reservation r, NotificationType type, String subject, String body) {
        Notification n = Notification.queue(r, type, r.getStudent().getEmail(), subject, body,
                MDC.get(CorrelationIdFilter.MDC_KEY), clock.instant());
        return notifications.saveAndFlush(n);
    }
}
