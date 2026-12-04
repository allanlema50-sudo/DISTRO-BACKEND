package com.example.distrobackend.controller;

import com.example.distrobackend.service.MpesaCallbackGuard;
import com.example.distrobackend.service.PaystackSettlementService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/finance/settlements/daraja/b2c")
@RequiredArgsConstructor
public class DarajaB2cCallbackController {
    private final MpesaCallbackGuard callbackGuard;
    private final PaystackSettlementService settlementService;

    @PostMapping("/result")
    @PreAuthorize("permitAll()")
    public ResponseEntity<String> result(@RequestParam(value = "token", required = false) String token,
                                         HttpServletRequest request, @RequestBody JsonNode payload) {
        callbackGuard.verifyCustomerCallback(null, token, callbackGuard.clientAddress(request));
        settlementService.processDarajaB2cCallback(payload, false);
        return ResponseEntity.ok("{\"ResultCode\":0,\"ResultDesc\":\"Accepted\"}");
    }

    @PostMapping("/timeout")
    @PreAuthorize("permitAll()")
    public ResponseEntity<String> timeout(@RequestParam(value = "token", required = false) String token,
                                          HttpServletRequest request, @RequestBody JsonNode payload) {
        callbackGuard.verifyCustomerCallback(null, token, callbackGuard.clientAddress(request));
        settlementService.processDarajaB2cCallback(payload, true);
        return ResponseEntity.ok("{\"ResultCode\":0,\"ResultDesc\":\"Accepted\"}");
    }
}
