package com.example.distrobackend.service;



import com.example.distrobackend.Domain.entity.OtpVerification;
import com.example.distrobackend.Domain.entity.User;
import com.example.distrobackend.Domain.entity.TripStop;
import com.example.distrobackend.Domain.enums.OtpPurpose;
import com.example.distrobackend.Domain.enums.OtpStatus;
import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.example.distrobackend.dto.DeliveryOtpResponse;
import com.example.distrobackend.integration.notification.EmailProviderClient;
import com.example.distrobackend.repository.OtpVerificationRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
@Slf4j
public class OtpService {

    private final EmailProviderClient emailProviderClient;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final OtpVerificationRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final OtpSender otpSender;

    @Autowired
    public OtpService(OtpVerificationRepository repository, PasswordEncoder passwordEncoder,
                       OtpSender otpSender, EmailProviderClient emailProviderClient) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.otpSender = otpSender;
        this.emailProviderClient = emailProviderClient;
    }

    /** Compatibility constructor for isolated OTP unit tests. */
    public OtpService(OtpVerificationRepository repository, PasswordEncoder passwordEncoder,
                      OtpSender otpSender) {
        this(repository, passwordEncoder, otpSender, null);
    }

    @Value("${app.otp.ttl-minutes:5}")
    private long ttlMinutes;

    @Value("${app.otp.max-attempts:5}")
    private int maxAttempts;

    @Value("${app.otp.resend-cooldown-seconds:60}")
    private long cooldownSeconds;

    @Value("${otp.provider:http}")
    private String otpProvider;

    /**
     * Kept so an older setting does not fail startup. Delivery codes are not
     * rejected when this window passes. Account verification and password
     * reset still use {@code app.otp.ttl-minutes}.
     */
    @Value("${app.otp.delivery-ttl-minutes:30}")
    private long deliveryTtlMinutes;

    /**
     * When set, a missing SMS provider does not roll back dispatch, and the
     * customer app can show the same code the driver must type.
     */
    @Value("${app.demo.customer-fulfillment.enabled:false}")
    private boolean demoCustomerFulfillment;

    private final ConcurrentHashMap<UUID, RememberedDeliveryCode> deliveryCodes = new ConcurrentHashMap<>();

    private record RememberedDeliveryCode(String code, OffsetDateTime expiresAt) {}

    /**
     * Generates a 6-digit code, stores only its hash, invalidates older pending codes, and sends it.
     * noRollbackFor: the cooldown check throws before any write, and forgotPassword deliberately catches it;
     * without this the caught exception would still mark the outer transaction rollback-only.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public void issue(User user, OtpPurpose purpose) {
        OffsetDateTime now = OffsetDateTime.now();

        repository.findFirstByUser_IdAndPurposeOrderByCreatedAtDesc(user.getId(), purpose)
                .filter(last -> last.getCreatedAt().isAfter(now.minusSeconds(cooldownSeconds)))
                .ifPresent(last -> { throw new ApiException(ErrorCode.OTP_COOLDOWN); });

        repository.findByUser_IdAndPurposeAndStatus(user.getId(), purpose, OtpStatus.PENDING)
                .forEach(old -> old.setStatus(OtpStatus.EXPIRED));

        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        boolean resetByEmail = purpose == OtpPurpose.PASSWORD_RESET && canEmail(user);

        OtpVerification otp = new OtpVerification();
        otp.setUser(user);
        boolean emailDelivery = resetByEmail
                || "resend".equalsIgnoreCase(otpProvider)
                || "mailgun".equalsIgnoreCase(otpProvider)
                || "brevo".equalsIgnoreCase(otpProvider);
        otp.setDestination(emailDelivery && user.getEmail() != null ? user.getEmail() : user.getPhoneNumber());
        otp.setCodeHash(passwordEncoder.encode(code));
        otp.setPurpose(purpose);
        otp.setStatus(OtpStatus.PENDING);
        otp.setMaxAttempts((short) maxAttempts);
        otp.setExpiresAt(now.plusMinutes(ttlMinutes));
        repository.save(otp);

        try {
            if (resetByEmail) {
                deliverPasswordReset(user, code, ttlMinutes);
            } else {
                otpSender.send(user, purpose, code, ttlMinutes);
            }
        } catch (ApiException ex) {
            // ApiException is generally excluded from rollback here so cooldown and failed-attempt
            // state can be returned to the caller. Delivery failures are different: a pending OTP
            // must not survive when the provider did not accept it.
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            throw ex;
        }
    }

    /**
     * Verifies and consumes the latest pending code. Wrong-attempt counters must survive the
     * exception, hence noRollbackFor here AND on every caller (the outermost transaction decides).
     */
    @Transactional(noRollbackFor = ApiException.class)
    public void verify(User user, OtpPurpose purpose, String code) {
        OffsetDateTime now = OffsetDateTime.now();

        OtpVerification otp = repository
                .findFirstByUser_IdAndPurposeOrderByCreatedAtDesc(user.getId(), purpose)
                .filter(o -> o.getStatus() == OtpStatus.PENDING)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OTP));

        if (otp.getExpiresAt().isBefore(now)) {
            otp.setStatus(OtpStatus.EXPIRED);
            throw new ApiException(ErrorCode.OTP_EXPIRED);
        }

        if (otp.getAttemptCount() >= otp.getMaxAttempts()) {
            otp.setStatus(OtpStatus.FAILED);
            throw new ApiException(ErrorCode.OTP_ATTEMPTS_EXCEEDED);
        }

        if (!passwordEncoder.matches(code, otp.getCodeHash())) {
            otp.setAttemptCount((short) (otp.getAttemptCount() + 1));
            if (otp.getAttemptCount() >= otp.getMaxAttempts()) {
                otp.setStatus(OtpStatus.FAILED);
                throw new ApiException(ErrorCode.OTP_ATTEMPTS_EXCEEDED);
            }
            throw new ApiException(ErrorCode.INVALID_OTP);
        }

        otp.setStatus(OtpStatus.VERIFIED);
        otp.setVerifiedAt(now);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public DeliveryOtpResponse issueDelivery(User recipient, TripStop stop) {
        return issueDelivery(recipient, stop, null);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public DeliveryOtpResponse issueDelivery(User recipient, TripStop stop, String reference) {
        return issueDelivery(recipient, stop, reference, null);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public DeliveryOtpResponse issueDelivery(User recipient, TripStop stop, String reference, String instruction) {
        OffsetDateTime now = OffsetDateTime.now();
        long minutes = deliveryTtlMinutes > 0 ? deliveryTtlMinutes : ttlMinutes;
        OffsetDateTime deliveryExpiresAt = now.plusYears(10);
        RememberedDeliveryCode remembered = deliveryCodes.get(stop.getId());
        boolean coolingDown = repository.findFirstByDeliveryStop_IdOrderByCreatedAtDesc(stop.getId())
                .filter(last -> last.getStatus() == OtpStatus.PENDING)
                .filter(last -> last.getExpiresAt() == null || last.getExpiresAt().isAfter(now))
                .filter(last -> last.getCreatedAt().isAfter(now.minusSeconds(cooldownSeconds)))
                .isPresent();
        if (coolingDown && remembered != null && remembered.expiresAt().isAfter(now)) {
            return new DeliveryOtpResponse(remembered.code(), remainingMinutes(remembered.expiresAt(), now));
        }
        if (coolingDown) {
            throw new ApiException(ErrorCode.OTP_COOLDOWN);
        }
        repository.findByDeliveryStop_IdAndStatus(stop.getId(), OtpStatus.PENDING)
                .forEach(old -> old.setStatus(OtpStatus.EXPIRED));
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        OtpVerification otp = new OtpVerification();
        otp.setUser(recipient);
        otp.setDeliveryStop(stop);
        boolean emailDelivery = instruction != null
                || "resend".equalsIgnoreCase(otpProvider)
                || "mailgun".equalsIgnoreCase(otpProvider)
                || "brevo".equalsIgnoreCase(otpProvider);
        otp.setDestination(emailDelivery && recipient.getEmail() != null && !recipient.getEmail().isBlank()
                ? recipient.getEmail() : recipient.getPhoneNumber());
        otp.setCodeHash(passwordEncoder.encode(code));
        otp.setPurpose(OtpPurpose.DELIVERY_CONFIRMATION);
        otp.setStatus(OtpStatus.PENDING);
        otp.setMaxAttempts((short) maxAttempts);
        otp.setExpiresAt(deliveryExpiresAt);
        repository.save(otp);
        try {
            otpSender.send(recipient, OtpPurpose.DELIVERY_CONFIRMATION, code, minutes, reference, instruction);
        } catch (ApiException ex) {
            if (!demoCustomerFulfillment) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                throw ex;
            }
            // The customer app shows the code. A missing SMS provider must not cancel dispatch.
        }
        deliveryCodes.put(stop.getId(), new RememberedDeliveryCode(code, deliveryExpiresAt));
        return new DeliveryOtpResponse(code, minutes);
    }

    /** Emails the same delivery code to another sign-in address. Does not issue a second code. */
    public void sendDeliveryCopy(User recipient, String code, long ttlMinutes, String reference, String instruction) {
        otpSender.send(recipient, OtpPurpose.DELIVERY_CONFIRMATION, code, ttlMinutes, reference, instruction);
    }

    /** The code issued for this stop during the current server run, if it has not expired. */
    public DeliveryOtpResponse currentDeliveryCode(UUID stopId) {
        RememberedDeliveryCode remembered = deliveryCodes.get(stopId);
        OffsetDateTime now = OffsetDateTime.now();
        if (remembered == null || !remembered.expiresAt().isAfter(now)) {
            throw new ApiException(ErrorCode.INVALID_OTP,
                    "Delivery code is not on this server. Open the order on the customer phone to issue a fresh one.");
        }
        return new DeliveryOtpResponse(remembered.code(), remainingMinutes(remembered.expiresAt(), now));
    }

    private static long remainingMinutes(OffsetDateTime expiresAt, OffsetDateTime now) {
        long minutes = Duration.between(now, expiresAt).toMinutes();
        return Math.max(1, minutes);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void verifyDelivery(TripStop stop, String code) {
        OffsetDateTime now = OffsetDateTime.now();
        OtpVerification otp = repository.findFirstByDeliveryStop_IdOrderByCreatedAtDesc(stop.getId())
                .filter(o -> o.getStatus() == OtpStatus.PENDING)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OTP));
        if (otp.getAttemptCount() >= otp.getMaxAttempts()) {
            otp.setStatus(OtpStatus.FAILED);
            throw new ApiException(ErrorCode.OTP_ATTEMPTS_EXCEEDED);
        }
        if (!passwordEncoder.matches(code, otp.getCodeHash())) {
            otp.setAttemptCount((short) (otp.getAttemptCount() + 1));
            if (otp.getAttemptCount() >= otp.getMaxAttempts()) {
                otp.setStatus(OtpStatus.FAILED);
                throw new ApiException(ErrorCode.OTP_ATTEMPTS_EXCEEDED);
            }
            throw new ApiException(ErrorCode.INVALID_OTP);
        }
        otp.setStatus(OtpStatus.VERIFIED);
        otp.setVerifiedAt(now);
    }

    private boolean canEmail(User user) {
        return emailProviderClient != null
                && emailProviderClient.isConfigured()
                && user.getEmail() != null
                && !user.getEmail().isBlank();
    }

    /**
     * A password reset goes to the email on the account. SMS is only the fallback when
     * that mailbox cannot be reached, so a customer who still has the address can finish.
     */
    private void deliverPasswordReset(User user, String code, long minutes) {
        try {
            emailProviderClient.send(user.getEmail().trim(), "Your MyDistro password reset code",
                    "Your password reset code is " + code + ". It expires in " + minutes + " minutes.");
        } catch (RuntimeException emailFailure) {
            log.warn("Password reset email was not accepted; trying the phone channel");
            try {
                otpSender.send(user, OtpPurpose.PASSWORD_RESET, code, minutes);
            } catch (RuntimeException phoneFailure) {
                throw emailFailure instanceof ApiException api ? api
                        : new ApiException(ErrorCode.INTERNAL_ERROR, "Email OTP provider unavailable");
            }
        }
    }
}
