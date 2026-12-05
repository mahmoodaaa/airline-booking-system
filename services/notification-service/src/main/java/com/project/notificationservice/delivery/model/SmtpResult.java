package com.project.notificationservice.delivery.model;

/** Only explicit non-acceptance permits RETRY/REJECTED; everything uncertain is UNKNOWN. */
public enum SmtpResult { ACCEPTED, RETRY, REJECTED, UNKNOWN }
