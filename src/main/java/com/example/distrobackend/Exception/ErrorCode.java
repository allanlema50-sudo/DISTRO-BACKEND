package com.example.distrobackend.Exception;



import org.springframework.http.HttpStatus;

/** Stable machine-readable codes the Angular/mobile clients can switch on. */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Validation failed"),
    BAD_REQUEST(HttpStatus.BAD_REQUEST, "Bad request"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported request content type"),

    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid email/phone or password"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication is required"),
    INVALID_TOKEN(HttpStatus.UNAUTHORIZED, "Invalid token"),
    TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "Token has expired"),

    ACCESS_DENIED(HttpStatus.FORBIDDEN, "You do not have permission to access this resource"),
    ROLE_NOT_ALLOWED(HttpStatus.FORBIDDEN, "This role is not allowed for this action"),
    ACCOUNT_NOT_VERIFIED(HttpStatus.FORBIDDEN, "Account is not verified. Enter the code sent to your phone"),
    ACCOUNT_SUSPENDED(HttpStatus.FORBIDDEN, "Account is suspended. Contact your administrator"),
    ACCOUNT_DEACTIVATED(HttpStatus.FORBIDDEN, "Account is deactivated"),
    ACCOUNT_INVITED(HttpStatus.FORBIDDEN, "Accept the invitation before signing in"),
    ACCOUNT_PENDING_APPROVAL(HttpStatus.FORBIDDEN, "A super admin has not approved this organization yet. You cannot upload or sell until then."),
    DRIVER_APPROVAL_REJECTED(HttpStatus.FORBIDDEN, "Driver approval was rejected"),

    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
    STOCK_ITEM_NOT_FOUND(HttpStatus.NOT_FOUND, "Stock item not found"),
    STOCK_NOT_FOUND(HttpStatus.NOT_FOUND, "Stock item not found"),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "Payment not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "HTTP method not supported for this endpoint"),
    PAYLOAD_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "Request payload is too large"),

    DUPLICATE_EMAIL(HttpStatus.CONFLICT, "An account with this email already exists"),
    DUPLICATE_PHONE(HttpStatus.CONFLICT, "An account with this phone number already exists"),
    CONFLICT(HttpStatus.CONFLICT, "The request conflicts with existing data"),
    DUPLICATE_SKU(HttpStatus.CONFLICT, "A stock item with this SKU already exists in the organization"),
    INSUFFICIENT_STOCK(HttpStatus.CONFLICT, "The requested stock movement exceeds available inventory"),
    INVALID_STOCK_ADJUSTMENT(HttpStatus.BAD_REQUEST, "The stock movement type and quantity delta are inconsistent"),
    INVALID_STATE_TRANSITION(HttpStatus.BAD_REQUEST, "The requested state transition is not allowed"),
    DATABASE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The data service is temporarily unavailable"),
    PAYMENT_NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "Payment service is not configured"),
    PAYMENT_STATE_CONFLICT(HttpStatus.CONFLICT, "Payment is already in a terminal state"),
    PAYMENT_AMOUNT_MISMATCH(HttpStatus.CONFLICT, "The amount does not match what is owed"),
    PAYMENT_REFERENCE_IN_USE(HttpStatus.CONFLICT, "This payment reference has already been used"),
    CREDIT_NOT_AVAILABLE(HttpStatus.CONFLICT, "Credit terms are not available for this distributor"),
    CREDIT_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "The credit limit would be exceeded"),
    CREDIT_OVERDUE(HttpStatus.CONFLICT, "Overdue credit must be paid before new credit orders"),

    ACCESS_REQUEST_NOT_FOUND(HttpStatus.NOT_FOUND, "Access request not found"),
    ACCESS_REQUEST_STATE_CONFLICT(HttpStatus.CONFLICT, "Access request is no longer in the requested state"),
    INVALID_ACTIVATION_TOKEN(HttpStatus.BAD_REQUEST, "The activation link is invalid or expired"),
    INVITATION_NOT_FOUND(HttpStatus.NOT_FOUND, "Invitation not found"),
    INVITATION_STATE_CONFLICT(HttpStatus.CONFLICT, "Invitation is no longer available"),
    INVITATION_EXPIRED(HttpStatus.BAD_REQUEST, "This invitation has expired"),
    ONBOARDING_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS,
            "Too many onboarding submissions. Please try again later"),
    ONBOARDING_STORAGE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE,
            "Onboarding submissions are temporarily unavailable"),

    INVALID_OTP(HttpStatus.BAD_REQUEST, "The verification code is incorrect"),
    OTP_EXPIRED(HttpStatus.BAD_REQUEST, "The verification code has expired. Request a new one"),
    OTP_ATTEMPTS_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "Too many incorrect attempts. Request a new code"),
    OTP_COOLDOWN(HttpStatus.TOO_MANY_REQUESTS, "Please wait a moment before requesting another code"),

    NOT_IMPLEMENTED(HttpStatus.NOT_IMPLEMENTED, "This feature is not yet implemented"),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong. Please try again later");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus status() { return status; }
    public String defaultMessage() { return defaultMessage; }
}
