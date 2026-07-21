package com.textek.detector;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * SQLite cache for ALPR camera data fetched from Overpass API.
 */
final class CameraCache extends SQLiteOpenHelper {
    private static final String NAME = "cameras.db";
    private static final int VERSION = 1;

    CameraCache(Context context) {
        super(context, NAME, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE cameras (" +
                "osm_id INTEGER PRIMARY KEY," +
                "latitude REAL NOT NULL," +
                "longitude REAL NOT NULL," +
                "manufacturer TEXT," +
                "direction TEXT," +
                "fetched_at INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        db.execSQL("DROP TABLE IF EXISTS cameras");
        onCreate(db);
    }

    synchronized void upsertAll(List<Camera> cameras) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long now = System.currentTimeMillis();
            for (Camera camera : cameras) {
                ContentValues values = new ContentValues();
                values.put("osm_id", camera.osmId);
                values.put("latitude", camera.latitude);
                values.put("longitude", camera.longitude);
                values.put("manufacturer", camera.manufacturer);
                values.put("direction", camera.direction);
                values.put("fetched_at", now);
                db.insertWithOnConflict("cameras", null, values,
                        SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /**
     * Returns cameras within the given radius using bounding-box pre-filter
     * followed by haversine distance calculation.
     */
    synchronized List<Camera> getNearby(double lat, double lon, double radiusMeters) {
        // Bounding box pre-filter
        double latDelta = radiusMeters / 111_320.0;
        double lonDelta = radiusMeters / (111_320.0 * Math.cos(Math.toRadians(lat)));
        double minLat = lat - latDelta;
        double maxLat = lat + latDelta;
        double minLon = lon - lonDelta;
        double maxLon = lon + lonDelta;

        List<Camera> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.rawQuery(
                "SELECT osm_id, latitude, longitude, manufacturer, direction FROM cameras " +
                "WHERE latitude BETWEEN ? AND ? AND longitude BETWEEN ? AND ?",
                new String[]{
                        String.valueOf(minLat), String.valueOf(maxLat),
                        String.valueOf(minLon), String.valueOf(maxLon)
                })) {
            while (cursor.moveToNext()) {
                long osmId = cursor.getLong(0);
                double cLat = cursor.getDouble(1);
                double cLon = cursor.getDouble(2);
                String manufacturer = cursor.getString(3);
                String direction = cursor.getString(4);
                double distance = haversine(lat, lon, cLat, cLon);
                if (distance <= radiusMeters) {
                    result.add(new Camera(osmId, cLat, cLon, manufacturer, direction));
                }
            }
        }
        return result;
    }

    synchronized int getCount() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM cameras", null)) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    synchronized void clearOld(long maxAgeMs) {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        getWritableDatabase().delete("cameras", "fetched_at < ?",
                new String[]{String.valueOf(cutoff)});
    }

    synchronized boolean isEmpty() {
        return getCount() == 0;
    }

    synchronized List<Camera> getAll() {
        List<Camera> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT osm_id, latitude, longitude, manufacturer, direction FROM cameras", null)) {
            while (cursor.moveToNext()) {
                result.add(new Camera(
                        cursor.getLong(0), cursor.getDouble(1), cursor.getDouble(2),
                        cursor.getString(3), cursor.getString(4)));
            }
        }
        return result;
    }

    static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double R = 6_371_000.0; // Earth radius in meters
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }
}
