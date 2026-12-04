package com.example.distrobackend.service;

import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.enums.OtpPurpose;

public interface OtpSender {
    void send(User user, OtpPurpose purpose, String code, long ttlMinutes);

    default void send(User user, OtpPurpose purpose, String code, long ttlMinutes, String reference) {
        send(user, purpose, code, ttlMinutes);
    }

    default void send(User user, OtpPurpose purpose, String code, long ttlMinutes, String reference,
                      String instruction) {
        send(user, purpose, code, ttlMinutes, reference);
    }
}
