package com.textek.detector;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Fetches ALPR camera nodes from the public Overpass API.
 * All network calls run on a background thread.
 */
final class OverpassClient {
    private static final String OVERPASS_URL = "https://overpass-api.de/api/interpreter";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    interface Callback {
        void onResult(List<Camera> cameras);
        void onError(String message);
    }

    /**
     * Fetches ALPR cameras within 80 km of the given coordinates.
     * Results are delivered on the background thread; caller must post to main if needed.
     */
    void fetch(double lat, double lon, Callback callback) {
        executor.execute(() -> {
            try {
                List<Camera> cameras = fetchSync(lat, lon);
                callback.onResult(cameras);
            } catch (Exception e) {
                callback.onError(e.getMessage() != null ? e.getMessage() : "Unknown error");
            }
        });
    }

    List<Camera> fetchSync(double lat, double lon) throws IOException, JSONException {
        String query = String.format(Locale.US,
                "[out:json][timeout:25];node[\"man_made\"=\"surveillance\"]" +
                "[\"surveillance:type\"=\"ALPR\"](around:80000,%f,%f);out body;", lat, lon);

        HttpURLConnection connection = (HttpURLConnection) new URL(OVERPASS_URL).openConnection();
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            connection.setRequestProperty("User-Agent", "TexTekDetector/0.2.0");

            byte[] body = ("data=" + java.net.URLEncoder.encode(query, "UTF-8"))
                    .getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }

            int code = connection.getResponseCode();
            if (code != 200) {
                throw new IOException("Overpass API returned HTTP " + code);
            }

            String json = readFully(connection.getInputStream());
            return parse(json);
        } finally {
            connection.disconnect();
        }
    }

    private List<Camera> parse(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONArray elements = root.getJSONArray("elements");
        List<Camera> cameras = new ArrayList<>(elements.length());
        for (int i = 0; i < elements.length(); i++) {
            JSONObject element = elements.getJSONObject(i);
            long osmId = element.getLong("id");
            double lat = element.getDouble("lat");
            double lon = element.getDouble("lon");
            JSONObject tags = element.optJSONObject("tags");
            String manufacturer = tags != null ? tags.optString("manufacturer", "") : "";
            String direction = tags != null ? tags.optString("direction", "") : "";
            cameras.add(new Camera(osmId, lat, lon, manufacturer, direction));
        }
        return cameras;
    }

    private String readFully(InputStream input) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder(8192);
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                sb.append(buffer, 0, read);
            }
            return sb.toString();
        }
    }

    void shutdown() {
        executor.shutdownNow();
    }
}
