package com.textek.detector;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.util.JsonWriter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class GeoJsonExporter {
    static final class Result {
        final File file;
        final Uri uri;
        final long sessionId;

        Result(File file, Uri uri, long sessionId) {
            this.file = file;
            this.uri = uri;
            this.sessionId = sessionId;
        }
    }

    private GeoJsonExporter() {}

    static Result export(Context context, long requestedSessionId) throws Exception {
        DetectorDatabase helper = new DetectorDatabase(context);
        SQLiteDatabase db = helper.getReadableDatabase();
        long sessionId = requestedSessionId > 0
                ? requestedSessionId : helper.latestSessionId();
        if (sessionId <= 0) {
            helper.close();
            throw new IllegalStateException("No drive session is available to export");
        }
        File directory = new File(context.getCacheDir(), "exports");
        if (!directory.exists() && !directory.mkdirs()) {
            helper.close();
            throw new IllegalStateException("Could not create export directory");
        }

        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File file = new File(directory, "textek-session-" + sessionId + "-" + stamp + ".geojson");
        try (JsonWriter writer = new JsonWriter(new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8))) {
            writer.setIndent("  ");
            writer.beginObject();
            writer.name("type").value("FeatureCollection");
            writer.name("features").beginArray();
            writeRoute(writer, db, sessionId);
            writeDetections(writer, db, sessionId);
            writer.endArray();
            writer.endObject();
        } finally {
            helper.close();
        }
        return new Result(file, ExportFileProvider.uriForFile(context, file), sessionId);
    }

    private static void writeRoute(JsonWriter writer, SQLiteDatabase db, long sessionId)
            throws Exception {
        writer.beginObject();
        writer.name("type").value("Feature");
        writer.name("properties").beginObject();
        writer.name("feature").value("route");
        writer.name("session_id").value(sessionId);
        writer.endObject();
        writer.name("geometry").beginObject();
        writer.name("type").value("LineString");
        writer.name("coordinates").beginArray();
        try (Cursor cursor = db.rawQuery(
                "SELECT longitude, latitude FROM track_points WHERE session_id=? ORDER BY recorded_at,id",
                new String[]{Long.toString(sessionId)})) {
            while (cursor.moveToNext()) {
                writer.beginArray().value(cursor.getDouble(0)).value(cursor.getDouble(1)).endArray();
            }
        }
        writer.endArray();
        writer.endObject();
        writer.endObject();
    }

    private static void writeDetections(JsonWriter writer, SQLiteDatabase db, long sessionId)
            throws Exception {
        String sql = "SELECT recorded_at,device,sequence,mac,oui,rssi,channel,frequency," +
                "method,observations,strongest_rssi,is_new,longitude,latitude," +
                "location_time,location_age_ms,accuracy,speed,bearing " +
                "FROM detections WHERE session_id=? AND latitude IS NOT NULL " +
                "AND longitude IS NOT NULL ORDER BY recorded_at,id";
        try (Cursor cursor = db.rawQuery(sql, new String[]{Long.toString(sessionId)})) {
            while (cursor.moveToNext()) {
                writer.beginObject();
                writer.name("type").value("Feature");
                writer.name("properties").beginObject();
                writer.name("feature").value("candidate");
                writer.name("session_id").value(sessionId);
                writer.name("recorded_at").value(cursor.getLong(0));
                writeString(writer, "device", cursor, 1);
                writer.name("sequence").value(cursor.getLong(2));
                writeString(writer, "mac", cursor, 3);
                writeString(writer, "oui", cursor, 4);
                writer.name("rssi").value(cursor.getInt(5));
                writer.name("channel").value(cursor.getInt(6));
                writer.name("frequency").value(cursor.getInt(7));
                writeString(writer, "method", cursor, 8);
                writer.name("observations").value(cursor.getInt(9));
                writer.name("strongest_rssi").value(cursor.getInt(10));
                writer.name("new").value(cursor.getInt(11) != 0);
                nullableLong(writer, "location_time", cursor, 14);
                nullableLong(writer, "location_age_ms", cursor, 15);
                nullableDouble(writer, "accuracy", cursor, 16);
                nullableDouble(writer, "speed", cursor, 17);
                nullableDouble(writer, "bearing", cursor, 18);
                writer.endObject();
                writer.name("geometry").beginObject();
                writer.name("type").value("Point");
                writer.name("coordinates").beginArray()
                        .value(cursor.getDouble(12)).value(cursor.getDouble(13)).endArray();
                writer.endObject();
                writer.endObject();
            }
        }
    }

    private static void writeString(JsonWriter writer, String name, Cursor cursor, int index)
            throws Exception {
        writer.name(name);
        if (cursor.isNull(index)) writer.nullValue(); else writer.value(cursor.getString(index));
    }

    private static void nullableLong(JsonWriter writer, String name, Cursor cursor, int index)
            throws Exception {
        writer.name(name);
        if (cursor.isNull(index)) writer.nullValue(); else writer.value(cursor.getLong(index));
    }

    private static void nullableDouble(JsonWriter writer, String name, Cursor cursor, int index)
            throws Exception {
        writer.name(name);
        if (cursor.isNull(index)) writer.nullValue(); else writer.value(cursor.getDouble(index));
    }
}
