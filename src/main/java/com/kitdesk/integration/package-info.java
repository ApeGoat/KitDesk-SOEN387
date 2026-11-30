/**
 * Integration layer: the code that talks to services Kit Desk doesn't own. Today that is Resend,
 * the email API ({@link com.kitdesk.integration.ResendEmailSender}). It implements an interface the
 * service layer defines ({@link com.kitdesk.service.EmailSender}), so the use cases never see HTTP
 * or Resend's JSON, and nothing here holds a business rule. It is only ever called by the outbox
 * worker in the background, never during a client's request.
 */
package com.kitdesk.integration;
