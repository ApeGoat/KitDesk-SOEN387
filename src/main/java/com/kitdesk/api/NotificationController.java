package com.kitdesk.api;

import com.kitdesk.domain.NotificationStatus;
import com.kitdesk.service.Caller;
import com.kitdesk.service.NotificationService;
import com.kitdesk.service.Views.NotificationView;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The staff list of outbox emails and the retry of a FAILED one. No rules here. */
@RestController
public class NotificationController {

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    /** {@code status} defaults to FAILED in the service. An unknown value is a 400. */
    @GetMapping("/notifications")
    public Map<String, Object> list(Caller caller, @RequestParam(required = false) NotificationStatus status) {
        return Map.of("notifications", notifications.list(caller, status));
    }

    /** 202: the email is back in the queue; the worker sends it shortly. */
    @PostMapping("/notifications/{notificationId}/retry")
    public ResponseEntity<NotificationView> retry(Caller caller, @PathVariable String notificationId) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(notifications.retry(caller, notificationId));
    }
}
