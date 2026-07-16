package com.textek.detector;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.location.Location;

final class DetectorDatabase extends SQLiteOpenHelper {
    private static final String NAME = "detector.db";
    private static final int VERSION = 1;

    DetectorDatabase(Context context) {
        super(context, NAME, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sessions (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "started_at INTEGER NOT NULL, ended_at INTEGER)");
        db.execSQL("CREATE TABLE track_points (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, session_id INTEGER NOT NULL," +
                "recorded_at INTEGER NOT NULL, provider TEXT," +
                "latitude REAL NOT NULL, longitude REAL NOT NULL," +
                "accuracy REAL, speed REAL, bearing REAL)");
        db.execSQL("CREATE TABLE detections (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, session_id INTEGER NOT NULL," +
                "recorded_at INTEGER NOT NULL, device TEXT, sequence INTEGER," +
                "mac TEXT NOT NULL, oui TEXT, rssi INTEGER, channel INTEGER," +
                "frequency INTEGER, method TEXT, observations INTEGER," +
                "strongest_rssi INTEGER, is_new INTEGER, raw_json TEXT," +
                "latitude REAL, longitude REAL, location_time INTEGER," +
                "location_age_ms INTEGER, accuracy REAL, speed REAL, bearing REAL)");
        db.execSQL("CREATE INDEX idx_track_session ON track_points(session_id, recorded_at)");
        db.execSQL("CREATE INDEX idx_detection_session ON detections(session_id, recorded_at)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported detector database upgrade");
    }

    synchronized long startSession() {
        ContentValues values = new ContentValues();
        values.put("started_at", System.currentTimeMillis());
        return getWritableDatabase().insertOrThrow("sessions", null, values);
    }

    synchronized void endSession(long sessionId) {
        if (sessionId <= 0) return;
        ContentValues values = new ContentValues();
        values.put("ended_at", System.currentTimeMillis());
        getWritableDatabase().update("sessions", values, "id=?",
                new String[]{Long.toString(sessionId)});
    }

    synchronized void insertTrackPoint(long sessionId, Location location) {
        if (sessionId <= 0 || location == null) return;
        ContentValues values = new ContentValues();
        values.put("session_id", sessionId);
        values.put("recorded_at", System.currentTimeMillis());
        values.put("provider", location.getProvider());
        values.put("latitude", location.getLatitude());
        values.put("longitude", location.getLongitude());
        if (location.hasAccuracy()) values.put("accuracy", location.getAccuracy());
        if (location.hasSpeed()) values.put("speed", location.getSpeed());
        if (location.hasBearing()) values.put("bearing", location.getBearing());
        getWritableDatabase().insertOrThrow("track_points", null, values);
    }

    synchronized void insertDetection(long sessionId, org.json.JSONObject event,
                                      Location location, long locationAgeMs) {
        if (sessionId <= 0) return;
        ContentValues values = new ContentValues();
        values.put("session_id", sessionId);
        values.put("recorded_at", System.currentTimeMillis());
        values.put("device", event.optString("device", ""));
        values.put("sequence", event.optLong("sequence", 0));
        values.put("mac", event.optString("mac", "unknown"));
        values.put("oui", event.optString("oui", ""));
        values.put("rssi", event.optInt("rssi", 0));
        values.put("channel", event.optInt("channel", 0));
        values.put("frequency", event.optInt("frequency", 0));
        values.put("method", event.optString("method", ""));
        values.put("observations", event.optInt("observations", 0));
        values.put("strongest_rssi", event.optInt("strongest_rssi", 0));
        values.put("is_new", event.optBoolean("new", false) ? 1 : 0);
        values.put("raw_json", event.toString());
        if (location != null) {
            values.put("latitude", location.getLatitude());
            values.put("longitude", location.getLongitude());
            values.put("location_time", location.getTime());
            values.put("location_age_ms", locationAgeMs);
            if (location.hasAccuracy()) values.put("accuracy", location.getAccuracy());
            if (location.hasSpeed()) values.put("speed", location.getSpeed());
            if (location.hasBearing()) values.put("bearing", location.getBearing());
        }
        getWritableDatabase().insertOrThrow("detections", null, values);
    }

    synchronized long latestSessionId() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT id FROM sessions ORDER BY id DESC LIMIT 1", null)) {
            return cursor.moveToFirst() ? cursor.getLong(0) : -1;
        }
    }
}
