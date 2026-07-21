package com.textek.detector;

import android.location.Location;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Calculates distances to cached ALPR cameras and fires tiered proximity alerts.
 * Tracks already-alerted cameras to avoid repeated notifications until the user
 * moves 2 km away from the camera.
 */
final class ProximityMonitor {
    static final double ALERT_FIRST = 1000.0;   // First notice at 1000m
    static final double ALERT_MEDIUM = 500.0;   // Medium alert at 500m
    static final double ALERT_IMMINENT = 200.0; // Imminent alert at 200m
    private static final double RESET_DISTANCE = 2000.0; // Reset alert after 2km

    enum AlertLevel {
        NONE, FIRST, MEDIUM, IMMINENT
    }

    static final class ProximityResult {
        final Camera nearestCamera;
        final double nearestDistance;
        final float nearestBearing;
        final AlertLevel alertLevel;
        final long alertedCameraId;

        ProximityResult(Camera nearestCamera, double nearestDistance, float nearestBearing,
                        AlertLevel alertLevel, long alertedCameraId) {
            this.nearestCamera = nearestCamera;
            this.nearestDistance = nearestDistance;
            this.nearestBearing = nearestBearing;
            this.alertLevel = alertLevel;
            this.alertedCameraId = alertedCameraId;
        }
    }

    // Map of camera osm_id -> highest alert level already fired
    private final Map<Long, AlertLevel> alertedCameras = new HashMap<>();
    // Map of camera osm_id -> location where alert was fired (for reset tracking)
    private final Map<Long, double[]> alertedPositions = new HashMap<>();

    /**
     * Evaluate proximity to all provided cameras from the current location.
     * Returns a result describing the nearest camera and any new alert to fire.
     */
    ProximityResult evaluate(Location current, List<Camera> cameras) {
        if (current == null || cameras == null || cameras.isEmpty()) {
            return new ProximityResult(null, Double.MAX_VALUE, 0f, AlertLevel.NONE, -1);
        }

        double userLat = current.getLatitude();
        double userLon = current.getLongitude();

        // Reset alerts for cameras the user has moved 2km away from
        resetDistantAlerts(userLat, userLon);

        Camera nearest = null;
        double nearestDist = Double.MAX_VALUE;
        float nearestBearing = 0f;
        AlertLevel highestNewAlert = AlertLevel.NONE;
        long alertedId = -1;

        for (Camera camera : cameras) {
            double distance = CameraCache.haversine(userLat, userLon, camera.latitude, camera.longitude);
            if (distance < nearestDist) {
                nearestDist = distance;
                nearest = camera;
                nearestBearing = bearingTo(userLat, userLon, camera.latitude, camera.longitude);
            }

            AlertLevel level = classifyDistance(distance);
            if (level == AlertLevel.NONE) continue;

            AlertLevel previousLevel = alertedCameras.get(camera.osmId);
            if (previousLevel == null || level.ordinal() > previousLevel.ordinal()) {
                // New alert or escalation
                alertedCameras.put(camera.osmId, level);
                alertedPositions.put(camera.osmId, new double[]{userLat, userLon});
                if (level.ordinal() > highestNewAlert.ordinal()) {
                    highestNewAlert = level;
                    alertedId = camera.osmId;
                }
            }
        }

        return new ProximityResult(nearest, nearestDist, nearestBearing, highestNewAlert, alertedId);
    }

    private void resetDistantAlerts(double lat, double lon) {
        List<Long> toRemove = new java.util.ArrayList<>();
        for (Map.Entry<Long, double[]> entry : alertedPositions.entrySet()) {
            double[] pos = entry.getValue();
            double dist = CameraCache.haversine(lat, lon, pos[0], pos[1]);
            if (dist > RESET_DISTANCE) {
                toRemove.add(entry.getKey());
            }
        }
        for (Long id : toRemove) {
            alertedCameras.remove(id);
            alertedPositions.remove(id);
        }
    }

    private AlertLevel classifyDistance(double distance) {
        if (distance <= ALERT_IMMINENT) return AlertLevel.IMMINENT;
        if (distance <= ALERT_MEDIUM) return AlertLevel.MEDIUM;
        if (distance <= ALERT_FIRST) return AlertLevel.FIRST;
        return AlertLevel.NONE;
    }

    private float bearingTo(double lat1, double lon1, double lat2, double lon2) {
        double dLon = Math.toRadians(lon2 - lon1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double x = Math.sin(dLon) * Math.cos(rLat2);
        double y = Math.cos(rLat1) * Math.sin(rLat2)
                - Math.sin(rLat1) * Math.cos(rLat2) * Math.cos(dLon);
        double bearing = Math.toDegrees(Math.atan2(x, y));
        return (float) ((bearing + 360) % 360);
    }

    void reset() {
        alertedCameras.clear();
        alertedPositions.clear();
    }
}
