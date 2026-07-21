package com.textek.detector;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * Full-screen map activity showing ALPR cameras on a Leaflet.js dark map.
 * Triggers OverpassClient refresh on first load and when user moves 60km from last fetch center.
 */
public final class MapActivity extends Activity {
    private static final int BG = Color.rgb(9, 14, 20);
    private static final int ACCENT = Color.rgb(56, 230, 176);
    private static final double REFRESH_DISTANCE_KM = 60.0;
    private static final int LOCATION_PERMISSION_CODE = 90;

    private WebView webView;
    private TextView banner;
    private CameraCache cameraCache;
    private OverpassClient overpassClient;
    private LocationManager locationManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Location lastFetchCenter;
    private Location lastLocation;
    private boolean mapReady;

    private final LocationListener locationListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) {
            onNewLocation(location);
        }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        cameraCache = new CameraCache(this);
        overpassClient = new OverpassClient();
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        // WebView
        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                mapReady = true;
                if (lastLocation != null) {
                    sendLocationToMap(lastLocation);
                    sendCamerasToMap();
                }
            }
        });
        webView.addJavascriptInterface(new MapBridge(), "Android");
        webView.loadUrl("file:///android_asset/map.html");
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Translucent top banner
        banner = new TextView(this);
        banner.setTextSize(13);
        banner.setTextColor(Color.WHITE);
        banner.setTypeface(Typeface.DEFAULT_BOLD);
        banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(12), dp(8), dp(12), dp(8));
        banner.setBackgroundColor(Color.argb(180, 9, 14, 20));
        banner.setText("Loading cameras…");
        FrameLayout.LayoutParams bannerParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bannerParams.gravity = Gravity.TOP;
        root.addView(banner, bannerParams);

        // FAB to re-center on user
        TextView fab = new TextView(this);
        fab.setText("⊕");
        fab.setTextSize(24);
        fab.setTextColor(Color.WHITE);
        fab.setGravity(Gravity.CENTER);
        GradientDrawable fabBg = new GradientDrawable();
        fabBg.setShape(GradientDrawable.OVAL);
        fabBg.setColor(Color.argb(200, 56, 230, 176));
        fab.setBackground(fabBg);
        fab.setOnClickListener(v -> {
            if (lastLocation != null) {
                webView.evaluateJavascript(
                        String.format(Locale.US, "recenterMap(%f, %f);",
                                lastLocation.getLatitude(), lastLocation.getLongitude()), null);
            }
        });
        FrameLayout.LayoutParams fabParams = new FrameLayout.LayoutParams(dp(56), dp(56));
        fabParams.gravity = Gravity.BOTTOM | Gravity.END;
        fabParams.setMargins(0, 0, dp(20), dp(20));
        root.addView(fab, fabParams);

        setContentView(root);
        requestLocationUpdates();
    }

    private void requestLocationUpdates() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, LOCATION_PERMISSION_CODE);
            return;
        }
        startListening();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == LOCATION_PERMISSION_CODE) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED) {
                startListening();
            }
        }
    }

    private void startListening() {
        try {
            if (locationManager.getAllProviders().contains(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        2000L, 5f, locationListener, Looper.getMainLooper());
            }
            if (locationManager.getAllProviders().contains(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER,
                        5000L, 10f, locationListener, Looper.getMainLooper());
            }
            // Try to get initial location
            Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null) onNewLocation(last);
        } catch (SecurityException ignored) { }
    }

    private void onNewLocation(Location location) {
        if (location == null) return;
        lastLocation = location;

        if (mapReady) {
            sendLocationToMap(location);
        }

        // Check if we need to refresh cameras from Overpass
        boolean shouldFetch = lastFetchCenter == null
                || CameraCache.haversine(location.getLatitude(), location.getLongitude(),
                lastFetchCenter.getLatitude(), lastFetchCenter.getLongitude()) > REFRESH_DISTANCE_KM * 1000;

        if (shouldFetch) {
            lastFetchCenter = new Location(location);
            fetchCameras(location.getLatitude(), location.getLongitude());
        }
    }

    private void fetchCameras(double lat, double lon) {
        overpassClient.fetch(lat, lon, new OverpassClient.Callback() {
            @Override
            public void onResult(List<Camera> cameras) {
                cameraCache.upsertAll(cameras);
                mainHandler.post(() -> {
                    sendCamerasToMap();
                    updateBanner();
                });
            }

            @Override
            public void onError(String message) {
                mainHandler.post(() -> {
                    // Still show cached cameras
                    sendCamerasToMap();
                    updateBanner();
                });
            }
        });
    }

    private void sendLocationToMap(Location location) {
        float bearing = location.hasBearing() ? location.getBearing() : 0f;
        webView.evaluateJavascript(
                String.format(Locale.US, "updateUserLocation(%f, %f, %f);",
                        location.getLatitude(), location.getLongitude(), bearing), null);
    }

    private void sendCamerasToMap() {
        List<Camera> cameras = cameraCache.getAll();
        StringBuilder js = new StringBuilder("updateCameras([");
        for (int i = 0; i < cameras.size(); i++) {
            Camera c = cameras.get(i);
            if (i > 0) js.append(",");
            js.append(String.format(Locale.US,
                    "{id:%d,lat:%f,lon:%f,mfr:\"%s\",dir:\"%s\"}",
                    c.osmId, c.latitude, c.longitude,
                    escapeJs(c.manufacturer), escapeJs(c.direction)));
        }
        js.append("]);");
        webView.evaluateJavascript(js.toString(), null);
        updateBanner();
    }

    private void updateBanner() {
        int count = cameraCache.getCount();
        String text;
        if (lastLocation != null && count > 0) {
            List<Camera> nearby = cameraCache.getNearby(
                    lastLocation.getLatitude(), lastLocation.getLongitude(), 100_000);
            double nearestDist = Double.MAX_VALUE;
            for (Camera c : nearby) {
                double d = CameraCache.haversine(lastLocation.getLatitude(), lastLocation.getLongitude(),
                        c.latitude, c.longitude);
                if (d < nearestDist) nearestDist = d;
            }
            if (nearestDist < Double.MAX_VALUE) {
                text = String.format(Locale.US, "%d cameras loaded · nearest: %.0f m", count, nearestDist);
            } else {
                text = count + " cameras loaded";
            }
        } else {
            text = count > 0 ? count + " cameras loaded" : "Loading cameras…";
        }
        banner.setText(text);
    }

    private String escapeJs(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    @Override
    protected void onDestroy() {
        try { locationManager.removeUpdates(locationListener); } catch (SecurityException ignored) { }
        overpassClient.shutdown();
        cameraCache.close();
        if (webView != null) {
            webView.removeJavascriptInterface("Android");
            webView.destroy();
        }
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** JavaScript interface for the map WebView. */
    private final class MapBridge {
        @JavascriptInterface
        public void onMapReady() {
            mainHandler.post(() -> {
                mapReady = true;
                if (lastLocation != null) {
                    sendLocationToMap(lastLocation);
                    sendCamerasToMap();
                }
            });
        }
    }
}
