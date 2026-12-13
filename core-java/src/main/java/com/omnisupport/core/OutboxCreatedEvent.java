package com.omnisupport.core;

import java.util.UUID;

public record OutboxCreatedEvent(UUID outboxId, String status, String createdAt) {
}
