package com.example.distrobackend.service;

import com.example.distrobackend.Exception.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SensitiveDestinationCipherTest {
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void encryptsAndDecryptsDestinationWithoutStoringPlaintext() {
        SensitiveDestinationCipher cipher = cipher(KEY);

        String encrypted = cipher.encrypt("254700000001");

        assertThat(encrypted).startsWith("v1:").doesNotContain("254700000001");
        assertThat(cipher.decrypt(encrypted)).isEqualTo("254700000001");
        assertThat(cipher.encrypt("254700000001")).isNotEqualTo(encrypted);
    }

    @Test
    void rejectsCiphertextWhenDeploymentKeyChanges() {
        String encrypted = cipher(KEY).encrypt("254700000001");
        byte[] differentBytes = new byte[32];
        differentBytes[0] = 1;
        String otherKey = Base64.getEncoder().encodeToString(differentBytes);

        assertThatThrownBy(() -> cipher(otherKey).decrypt(encrypted))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("cannot be decrypted");
    }

    private static SensitiveDestinationCipher cipher(String key) {
        SensitiveDestinationCipher cipher = new SensitiveDestinationCipher();
        ReflectionTestUtils.setField(cipher, "configuredKey", key);
        return cipher;
    }
}
