package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.AuditLog;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.repository.AuditLogRepository;
import com.example.distrobackend.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActivityAuditServiceTest {

    @Mock private AuditLogRepository auditLogRepository;
    @Mock private UserRepository userRepository;
    @InjectMocks private ActivityAuditService service;

    @Test
    void recordStoresTheActionTheScreenDisplays() {
        UUID actorId = UUID.randomUUID();
        User actor = new User();
        actor.setId(actorId);
        when(userRepository.getReferenceById(actorId)).thenReturn(actor);

        service.record(actorId, "USER_SIGNED_IN", "AUTHENTICATION", actorId, "Ada signed in", true);

        ArgumentCaptor<AuditLog> saved = ArgumentCaptor.forClass(AuditLog.class);
        verify(auditLogRepository).save(saved.capture());
        assertThat(saved.getValue().getActor()).isSameAs(actor);
        assertThat(saved.getValue().getAction()).isEqualTo("USER_SIGNED_IN");
        assertThat(saved.getValue().getEntityType()).isEqualTo("AUTHENTICATION");
        assertThat(saved.getValue().getEntityId()).isEqualTo(actorId);
        assertThat(saved.getValue().getMetadata())
                .containsEntry("description", "Ada signed in")
                .containsEntry("status", "SUCCESS");
    }

    @Test
    void recordSkipsARowWhenTheSubjectIsMissing() {
        service.record(UUID.randomUUID(), "PAYMENT_CAPTURED", "PAYMENT", null, "Payment captured", true);

        verifyNoInteractions(auditLogRepository);
    }
}
