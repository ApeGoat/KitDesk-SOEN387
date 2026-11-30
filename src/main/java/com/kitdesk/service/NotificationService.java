package com.kitdesk.service;

import com.kitdesk.domain.DomainRuleViolation;
import com.kitdesk.domain.Notification;
import com.kitdesk.domain.NotificationStatus;
import com.kitdesk.domain.Role;
import com.kitdesk.repository.NotificationRepository;
import com.kitdesk.service.Views.NotificationView;
import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The staff side of the outbox: the list of emails (FAILED ones by default, the ones that need a
 * person) and the retry of a FAILED one. Both are staff-only, checked here, not just at the door.
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationRepository notifications;
    private final Clock clock;

    public NotificationService(NotificationRepository notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<NotificationView> list(Caller caller, NotificationStatus status) {
        Access.require(caller, Role.STAFF);
        NotificationStatus wanted = status == null ? NotificationStatus.FAILED : status;
        return notifications.findByStatusNewestFirst(wanted).stream().map(NotificationView::of).toList();
    }

    /**
     * Puts a FAILED email back in the queue. Locks the row first, so two retries at once can't
     * both pass the "is it FAILED?" check: the second waits, then sees PENDING and gets 409.
     * That is why this operation needs no idempotency key.
     */
    @Transactional
    public NotificationView retry(Caller caller, String notificationId) {
        Access.require(caller, Role.STAFF);
        Notification n = notifications.lockByPublicId(notificationId).orElseThrow(() ->
                new DomainRuleViolation(ErrorCatalog.NOT_FOUND, "No notification has the id " + notificationId + "."));
        n.retryByStaff(clock.instant());
        notifications.saveAndFlush(n);
        log.info("Staff user {} put email {} back in the queue", caller.userId(), n.getPublicId());
        return NotificationView.of(n);
    }
}
