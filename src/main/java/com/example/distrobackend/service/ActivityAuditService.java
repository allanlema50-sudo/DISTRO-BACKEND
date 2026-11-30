package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.AuditLog;
import com.example.distrobackend.repository.AuditLogRepository;
import com.example.distrobackend.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * Writes one audit_log row for a completed platform action.
 * The super-admin audit screen reads these rows.
 */
@Service
@RequiredArgsConstructor
public class ActivityAuditService {

    private final AuditLogRepository auditLogRepository;
    private final UserRepository userRepository;

    public void record(UUID actorId, String action, String entityType, UUID entityId,
                       String description, boolean succeeded) {
        if (entityId == null || action == null || action.isBlank()
                || entityType == null || entityType.isBlank()) {
            return;
        }
        AuditLog log = new AuditLog();
        if (actorId != null) {
            log.setActor(userRepository.getReferenceById(actorId));
        }
        log.setAction(limit(action, 100));
        log.setEntityType(limit(entityType, 50));
        log.setEntityId(entityId);
        String text = description == null || description.isBlank() ? action : description.trim();
        log.setMetadata(Map.of(
                "description", limit(text, 500),
                "status", succeeded ? "SUCCESS" : "FAILED"));
        auditLogRepository.save(log);
    }

    private static String limit(String value, int max) {
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
