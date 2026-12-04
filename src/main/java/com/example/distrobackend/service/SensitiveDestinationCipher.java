package com.example.distrobackend.service;

import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** Encrypts payout destinations at rest with a deployment-managed AES-256 key. */
@Component
public class SensitiveDestinationCipher {
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Value("${payments.destination-encryption-key:}")
    private String configuredKey;

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A payout destination is required");
        }
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return "v1:" + Base64.getEncoder().encodeToString(
                    ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException ex) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "Could not protect payout destination");
        }
    }

    public String decrypt(String value) {
        if (value == null || !value.startsWith("v1:")) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Encrypted payout destination is unavailable; re-register the beneficiary");
        }
        try {
            byte[] payload = Base64.getDecoder().decode(value.substring(3));
            if (payload.length <= NONCE_BYTES) throw new GeneralSecurityException("Invalid ciphertext");
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            byte[] nonce = new byte[NONCE_BYTES];
            buffer.get(nonce);
            byte[] ciphertext = new byte[buffer.remaining()];
            buffer.get(ciphertext);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(), "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "Payout destination cannot be decrypted; verify the configured encryption key");
        }
    }

    private byte[] key() {
        try {
            byte[] decoded = Base64.getDecoder().decode(configuredKey == null ? "" : configuredKey.trim());
            if (decoded.length != 32) throw new IllegalArgumentException();
            return decoded;
        } catch (IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_CONFIGURED,
                    "PAYMENT_DESTINATION_ENCRYPTION_KEY must be a Base64-encoded 32-byte key");
        }
    }
}
