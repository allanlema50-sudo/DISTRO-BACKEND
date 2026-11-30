package com.example.distrobackend.service;

import com.example.distrobackend.Exception.ApiException;
import com.example.distrobackend.Exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;

/**
 * Turns a street address into a pin and a sequence of pins into a driving route.
 * Both providers are configured with environment variables. Public demonstration
 * servers are not called unless an operator sets those URLs.
 */
@Service
public class RoutePlanningService {

    private final RestTemplate http;
    private final ObjectMapper objectMapper;
    private final String geocoderBaseUrl;
    private final String osrmBaseUrl;

    public RoutePlanningService(@Qualifier("routingRestTemplate") RestTemplate http,
                                ObjectMapper objectMapper,
                                @Value("${routing.geocoder-base-url:}") String geocoderBaseUrl,
                                @Value("${routing.osrm-base-url:}") String osrmBaseUrl) {
        this.http = http;
        this.objectMapper = objectMapper;
        this.geocoderBaseUrl = geocoderBaseUrl == null ? "" : geocoderBaseUrl.trim();
        this.osrmBaseUrl = osrmBaseUrl == null ? "" : osrmBaseUrl.trim();
    }

    public GeoPoint geocode(String address) {
        if (geocoderBaseUrl.isBlank()) {
            throw new ApiException(ErrorCode.BAD_REQUEST,
                    "Address lookup is not configured. Set ROUTING_GEOCODER_BASE_URL.");
        }
        if (address == null || address.isBlank()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "A street address is required when coordinates are missing");
        }
        String url = UriComponentsBuilder.fromUriString(stripTrailingSlash(geocoderBaseUrl) + "/search")
                .queryParam("format", "json")
                .queryParam("limit", 1)
                .queryParam("q", address.trim())
                .build()
                .encode()
                .toUriString();
        JsonNode body = get(url, "Address lookup");
        if (body == null || !body.isArray() || body.isEmpty()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "No coordinates were found for \"" + address.trim() + "\"");
        }
        JsonNode first = body.get(0);
        Double latitude = readDouble(first, "lat");
        Double longitude = readDouble(first, "lon");
        if (latitude == null || longitude == null) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "Address lookup returned an incomplete location");
        }
        return new GeoPoint(latitude, longitude);
    }

    public PlannedRoute route(List<GeoPoint> points) {
        if (points == null || points.size() < 2) {
            return null;
        }
        if (osrmBaseUrl.isBlank()) {
            return null;
        }
        String coordinates = points.stream()
                .map(point -> point.longitude() + "," + point.latitude())
                .reduce((left, right) -> left + ";" + right)
                .orElse("");
        String url = UriComponentsBuilder
                .fromUriString(stripTrailingSlash(osrmBaseUrl) + "/route/v1/driving/" + coordinates)
                .queryParam("overview", "full")
                .queryParam("geometries", "geojson")
                .build(true)
                .toUriString();
        JsonNode body = get(url, "Route lookup");
        if (body == null || !"Ok".equals(body.path("code").asText())) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "The route provider could not build a driving route");
        }
        JsonNode route = body.path("routes").isArray() && !body.path("routes").isEmpty()
                ? body.path("routes").get(0) : null;
        JsonNode geometry = route == null ? null : route.get("geometry");
        if (route == null || geometry == null || geometry.isNull()) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "The route provider returned no route geometry");
        }
        int distanceKm = (int) Math.round(route.path("distance").asDouble(0) / 1000.0);
        int durationSeconds = (int) Math.round(route.path("duration").asDouble(0));
        try {
            return new PlannedRoute(objectMapper.writeValueAsString(geometry), Math.max(distanceKm, 0),
                    Math.max(durationSeconds, 0));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST, "The route geometry could not be stored");
        }
    }

    private JsonNode get(String url, String action) {
        try {
            ResponseEntity<String> response = http.getForEntity(url, String.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new ApiException(ErrorCode.BAD_REQUEST, action + " failed");
            }
            return objectMapper.readTree(response.getBody());
        } catch (ApiException ex) {
            throw ex;
        } catch (RestClientException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new ApiException(ErrorCode.BAD_REQUEST, action + " is unavailable");
        }
    }

    private static Double readDouble(JsonNode node, String field) {
        if (node == null || node.get(field) == null || node.get(field).isNull()) {
            return null;
        }
        try {
            return Double.valueOf(node.get(field).asText());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    public record GeoPoint(double latitude, double longitude) {}

    public record PlannedRoute(String geometry, int distanceKm, int durationSeconds) {}
}
