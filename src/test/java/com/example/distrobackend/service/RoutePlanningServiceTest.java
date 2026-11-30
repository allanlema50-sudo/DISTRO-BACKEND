package com.example.distrobackend.service;

import com.example.distrobackend.Exception.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RoutePlanningServiceTest {

    @Mock private RestTemplate http;
    private RoutePlanningService service;

    @BeforeEach
    void setUp() {
        service = new RoutePlanningService(http, new ObjectMapper(),
                "https://geocoder.example", "https://router.example");
    }

    @Test
    void geocodeReadsTheFirstNominatimResult() {
        when(http.getForEntity(contains("/search"), eq(String.class))).thenReturn(ResponseEntity.ok(
                "[{\"lat\":\"-1.2921\",\"lon\":\"36.8219\"}]"));

        RoutePlanningService.GeoPoint point = service.geocode("Ngong Road, Nairobi");

        assertThat(point.latitude()).isEqualTo(-1.2921);
        assertThat(point.longitude()).isEqualTo(36.8219);
    }

    @Test
    void geocodeRejectsAnUnknownAddress() {
        when(http.getForEntity(contains("/search"), eq(String.class))).thenReturn(ResponseEntity.ok("[]"));

        assertThatThrownBy(() -> service.geocode("nowhere"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("No coordinates");
    }

    @Test
    void routeStoresDistanceDurationAndGeometry() {
        when(http.getForEntity(contains("/route/v1/driving/"), eq(String.class))).thenReturn(ResponseEntity.ok(
                "{\"code\":\"Ok\",\"routes\":[{\"distance\":2500,\"duration\":420,"
                        + "\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[36.8,-1.2],[36.9,-1.3]]}}]}"));

        RoutePlanningService.PlannedRoute route = service.route(List.of(
                new RoutePlanningService.GeoPoint(-1.2, 36.8),
                new RoutePlanningService.GeoPoint(-1.3, 36.9)));

        assertThat(route.distanceKm()).isEqualTo(3);
        assertThat(route.durationSeconds()).isEqualTo(420);
        assertThat(route.geometry()).contains("LineString");
    }

    @Test
    void missingGeocoderDoesNotCallAPublicServer() {
        RoutePlanningService unconfigured = new RoutePlanningService(http, new ObjectMapper(), "", "");

        assertThatThrownBy(() -> unconfigured.geocode("Ngong Road"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ROUTING_GEOCODER_BASE_URL");
    }
}
