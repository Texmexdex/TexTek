package com.textek.detector;

/**
 * Immutable representation of an ALPR surveillance camera from OpenStreetMap.
 */
final class Camera {
    final long osmId;
    final double latitude;
    final double longitude;
    final String manufacturer;
    final String direction;

    Camera(long osmId, double latitude, double longitude, String manufacturer, String direction) {
        this.osmId = osmId;
        this.latitude = latitude;
        this.longitude = longitude;
        this.manufacturer = manufacturer != null ? manufacturer : "";
        this.direction = direction != null ? direction : "";
    }
}
